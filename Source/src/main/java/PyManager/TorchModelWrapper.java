package PyManager;

import RBNpackage.ProbForm;
import jep.*;
import java.io.StringWriter;
import java.util.*;

public class TorchModelWrapper {
    private final String modelName;
    private final SharedInterpreter modelInterpreter;
    private final String modelClassName;

    private Object modelRef;

    /* A copy of the inputs of the last forward pass that succeeded (null: none): its flattened inputs and
     * its result are reused only for exactly the same inputs. Comparing hashes alone is not enough: the
     * hashes of the 0/1 input matrices often collide. */
    private Map<String, double[][]> lastXDict = null;
    private Map<String, ArrayList<ArrayList<Integer>>> lastEdgeDict = null;
    private Map<String, double[][]> lastEdgeAttr = null;
    private Integer lastTargetRow = null;
    private Map<String, float[]> cachedFlatXDict = null;
    private Map<String, int[]> cachedXShapeDict = null;
    private Map<String, int[]> cachedFlatEdgeDict = null;
    private Map<String, Integer> cachedEdgeCounts = null;
    private Map<String, String[]> cachedEdgeRels = null;

    private Object[] cachedHomoResult = new Object[2];
    private Object[] cachedHeteroResult = new Object[2];

    public TorchModelWrapper(String modelName, String modelClassName, SharedInterpreter interpreter) {
        this.modelName = modelName;
        this.modelInterpreter = interpreter;
        this.modelClassName = modelClassName;

        initializePythonEnvironment();
        cachePythonReferences();
    }

    private void initializePythonEnvironment() {
        try {
            modelInterpreter.exec("import torch");
            modelInterpreter.exec("from torch_geometric.data import HeteroData");
            modelInterpreter.exec("import sys");

            modelInterpreter.exec("""
                def _get_device(model):
                    param = next(model.parameters(), None)
                    return param.device if param is not None else torch.device("cpu")
                
                def forward_single_fast_(model, flat_x, x_shape, flat_edge, num_edges, with_gradients, flat_ea, ea_shape, target_row=None):
                    device = _get_device(model)
                    model.eval()
                    xi = torch.as_tensor(flat_x, dtype=torch.float32, device=device).view(x_shape[0], x_shape[1])
                    if num_edges > 0:
                        ei = torch.as_tensor(flat_edge, dtype=torch.long, device=device).view(2, num_edges)
                    else:
                        ei = torch.empty((2, 0), dtype=torch.long, device=device)
                    
                    ea = None
                    if flat_ea is not None:
                        ea = torch.as_tensor(flat_ea, dtype=torch.float32, device=device).view(ea_shape[0], ea_shape[1])

                    if with_gradients:
                        # gradients of the target node's output only: x_grads[c, k, f] = d out[target_row, c] / d x[k, f]
                        # (and the same for edge attributes). One backward pass per class.
                        if target_row is None or target_row < 0:
                            raise ValueError("forward_single_fast_: gradients need the target row")
                        with torch.enable_grad():
                            xg = xi.detach().clone().requires_grad_(True)
                            eag = ea.detach().clone().requires_grad_(True) if ea is not None else None
                            out = model(xg, ei, eag) if eag is not None else model(xg, ei)
                            row = out[target_row] if out.dim() == 2 else out[target_row:target_row + 1]
                            inputs = [xg] if eag is None else [xg, eag]
                            x_grads, ea_grads = [], []
                            for c in range(row.shape[0]):
                                g = torch.autograd.grad(row[c], inputs, retain_graph=True, allow_unused=True)
                                x_grads.append(g[0] if g[0] is not None else torch.zeros_like(xg))
                                if eag is not None:
                                    ea_grads.append(g[1] if g[1] is not None else torch.zeros_like(eag))
                        x_grads = torch.stack(x_grads).cpu().numpy()
                        ea_grads = torch.stack(ea_grads).cpu().numpy() if eag is not None else None
                        return out.detach().cpu().numpy(), x_grads, ea_grads
                    else:
                        with torch.no_grad():
                            out = model(xi, ei, ea) if ea is not None else model(xi, ei)
                        return out.cpu().numpy(), None, None

                _hetero_device = None
                _hetero_x_tensors = {}
                _hetero_ei_tensors = {}

                def _init_hetero_device(model):
                    global _hetero_device
                    if _hetero_device is None:
                        _hetero_device = _get_device(model)
                        model.eval()

                def forward_hetero_fast_(model, flat_x_dict, x_shapes_dict, flat_edge_dict, edge_cols_dict, edge_rels,
                                         flat_ea_dict, ea_shapes_dict, with_gradients, target_row=None):
                    global _hetero_device, _hetero_x_tensors, _hetero_ei_tensors

                    _init_hetero_device(model)
                    device = _hetero_device

                    x_dict = {}
                    for key, flat_x in flat_x_dict.items():
                        rows, cols = x_shapes_dict[key]
                        cached = _hetero_x_tensors.get(key)
                        if cached is not None and cached.shape == (rows, cols):
                            cached.copy_(torch.as_tensor(flat_x, dtype=torch.float32).view(rows, cols))
                            x_dict[key] = cached
                        else:
                            t = torch.as_tensor(flat_x, dtype=torch.float32, device=device).view(rows, cols)
                            _hetero_x_tensors[key] = t
                            x_dict[key] = t
                 
                    edge_index_dict = {}
                    for key, flat_edge in flat_edge_dict.items():
                        num_edges = edge_cols_dict[key]
                        src_type, dst_type = edge_rels[key]
                        edge_type = (src_type, key, dst_type)

                        if num_edges > 0:
                            cached = _hetero_ei_tensors.get(key)
                            if cached is not None and cached.shape == (2, num_edges):
                                cached.copy_(torch.as_tensor(flat_edge, dtype=torch.long).view(2, num_edges))
                                edge_index_dict[edge_type] = cached
                            else:
                                t = torch.as_tensor(flat_edge, dtype=torch.long, device=device).view(2, num_edges)
                                _hetero_ei_tensors[key] = t
                                edge_index_dict[edge_type] = t
                        else:
                            edge_index_dict[edge_type] = torch.empty((2, 0), dtype=torch.long, device=device)

                    # edge attributes: keyed by edge relation name, same edge types as edge_index_dict
                    edge_attr_dict = {}
                    for key, flat_ea in flat_ea_dict.items():
                        rows, cols = ea_shapes_dict[key]
                        src_type, dst_type = edge_rels[key]
                        edge_attr_dict[(src_type, key, dst_type)] = torch.as_tensor(flat_ea, dtype=torch.float32, device=device).view(rows, cols)

                    def run(xd, ead):
                        return model(xd, edge_index_dict, ead) if ead else model(xd, edge_index_dict)

                    if not with_gradients:
                        with torch.no_grad():
                            out = run(x_dict, edge_attr_dict)
                        return out.cpu().numpy(), None, None

                    # gradients of the target node's output only, as in forward_single_fast_:
                    # x_grads[type][c, k, f] = d out[target_row, c] / d x_dict[type][k, f] (same for edge attributes)
                    if target_row is None or target_row < 0:
                        raise ValueError("forward_hetero_fast_: gradients need the target row")
                    with torch.enable_grad():
                        xg = {k: t.detach().clone().requires_grad_(True) for k, t in x_dict.items()}
                        eag = {k: t.detach().clone().requires_grad_(True) for k, t in edge_attr_dict.items()}
                        out = run(xg, eag)
                        row = out[target_row]
                        inputs = list(xg.values()) + list(eag.values())
                        grads = [[] for _ in inputs]
                        for c in range(row.shape[0]):
                            g = torch.autograd.grad(row[c], inputs, retain_graph=True, allow_unused=True)
                            for i, t in enumerate(inputs):
                                grads[i].append(g[i] if g[i] is not None else torch.zeros_like(t))
                    grads = [torch.stack(g).cpu().numpy() for g in grads]
                    nx = len(xg)
                    x_grads = dict(zip(xg.keys(), grads[:nx]))
                    ea_grads = {k[1]: g for k, g in zip(eag.keys(), grads[nx:])}   # keyed by edge relation name
                    return out.detach().cpu().numpy(), x_grads, ea_grads
                """);
        } catch (JepException e) {
            throw new RuntimeException("Failed to initialize Python environment", e);
        }
    }

    private void cachePythonReferences() {
        try {
            modelRef = modelInterpreter.getValue(modelName);
        } catch (JepException e) {
            throw new RuntimeException("Failed to cache Python references", e);
        }
    }

    private boolean sameAsLast(Map<String, double[][]> xDict, Map<String, ArrayList<ArrayList<Integer>>> edgeDict,
                               Map<String, double[][]> edgeAttr, Integer targetRow) {
        return lastXDict != null && Objects.equals(targetRow, lastTargetRow) && edgeDict.equals(lastEdgeDict)
                && matricesEqual(xDict, lastXDict) && matricesEqual(edgeAttr, lastEdgeAttr);
    }

    private static boolean matricesEqual(Map<String, double[][]> a, Map<String, double[][]> b) {
        if (!a.keySet().equals(b.keySet()))
            return false;
        for (Map.Entry<String, double[][]> e : a.entrySet())
            if (!Arrays.deepEquals(e.getValue(), b.get(e.getKey())))
                return false;
        return true;
    }

    /** copies, since a caller may change its matrices in place before the next call */
    private void rememberInput(Map<String, double[][]> xDict, Map<String, ArrayList<ArrayList<Integer>>> edgeDict,
                               Map<String, double[][]> edgeAttr, Integer targetRow) {
        lastXDict = copyMatrices(xDict);
        lastEdgeDict = new HashMap<>();
        for (Map.Entry<String, ArrayList<ArrayList<Integer>>> e : edgeDict.entrySet()) {
            ArrayList<ArrayList<Integer>> edges = null;
            if (e.getValue() != null) {
                edges = new ArrayList<>();
                for (ArrayList<Integer> l : e.getValue())
                    edges.add(new ArrayList<>(l));
            }
            lastEdgeDict.put(e.getKey(), edges);
        }
        lastEdgeAttr = copyMatrices(edgeAttr);
        lastTargetRow = targetRow;
    }

    private static Map<String, double[][]> copyMatrices(Map<String, double[][]> src) {
        Map<String, double[][]> copy = new HashMap<>();
        for (Map.Entry<String, double[][]> e : src.entrySet()) {
            double[][] m = e.getValue();
            double[][] c = m == null ? null : new double[m.length][];
            for (int i = 0; c != null && i < m.length; i++)
                c[i] = m[i] == null ? null : m[i].clone();
            copy.put(e.getKey(), c);
        }
        return copy;
    }

    public synchronized Object[] forward(Map<String, double[][]> xDict,
                                         Map<String, ArrayList<ArrayList<Integer>>> edgeDict,
                                         Map<String, double[][]> edge_attr,
                                         List<TorchInputSpecs> gnnInputs,
                                         boolean withgradients, Integer targetRow) {

        // targetRow: row of x whose output the gradients are taken of (only used when withgradients)
        boolean reuseFlat = sameAsLast(xDict, edgeDict, edge_attr, targetRow);
        lastXDict = null;  // remembered again only if this forward pass succeeds

        try {
            if (xDict.size() == 1) {
                String nodeType = xDict.keySet().iterator().next();
                double[][] xData = xDict.get(nodeType);
                float[] flatX;
                int[] xShape;
                int[] flatEdge;
                int numEdges;
                float[] flatEA = null;
                int[] eaShape = null;

                // reuse only if the cached result has what this call needs
                if (reuseFlat && cachedHomoResult[0] != null && (!withgradients || cachedHomoResult[1] != null)) {
                    rememberInput(xDict, edgeDict, edge_attr, targetRow);
                    return cachedHomoResult;
                }

                flatX = flattenMatrix(xData);
                xShape = new int[]{xData.length, xData.length > 0 ? xData[0].length : 0};

                String edgeType = edgeDict.isEmpty() ? null : edgeDict.keySet().iterator().next();
                ArrayList<ArrayList<Integer>> edges = edgeType != null ? edgeDict.get(edgeType) : null;
                numEdges = (edges != null && !edges.isEmpty()) ? edges.get(0).size() : 0;
                flatEdge = flattenEdges(edges);

                if (!edge_attr.isEmpty()) {
                    String eaKey = edge_attr.keySet().iterator().next();
                    double[][] eaData = edge_attr.get(eaKey);
                    flatEA = flattenMatrix(eaData);
                    eaShape = new int[]{eaData.length, eaData.length > 0 ? eaData[0].length : 0};
                }

                Object pythonResult = modelInterpreter.invoke(
                        "forward_single_fast_",
                        modelRef, flatX, xShape, flatEdge, numEdges, withgradients, flatEA, eaShape, targetRow
                );

                List<Object> pyTuple = (List<Object>) pythonResult;
                NDArray outArray = (NDArray) pyTuple.get(0);
                cachedHomoResult[0] = convertNDArrayTo2D(outArray);
                correctBinaryOutput(cachedHomoResult[0], outArray.getDimensions());

                // gradients: [class][row][col], see forward_single_fast_
                // keys "x/<node type>" and "ea/<edge relation>", as in the hetero case
                cachedHomoResult[1] = null;  // never keep gradients of an older input
                if (withgradients) {
                    Map<String, double[][][]> gradsDict = new HashMap<>();
                    if (pyTuple.get(1) != null) gradsDict.put("x/" + nodeType, convertNDArrayTo3D((NDArray) pyTuple.get(1)));
                    if (pyTuple.get(2) != null) gradsDict.put("ea/" + edgeType, convertNDArrayTo3D((NDArray) pyTuple.get(2)));
                    cachedHomoResult[1] = gradsDict;
                }

                rememberInput(xDict, edgeDict, edge_attr, targetRow);
                return cachedHomoResult;

            } else {
                // reuse only if the cached result has what this call needs
                if (reuseFlat && cachedHeteroResult[0] != null && (!withgradients || cachedHeteroResult[1] != null)) {
                    rememberInput(xDict, edgeDict, edge_attr, targetRow);
                    return cachedHeteroResult;
                }

                // Build / reuse flattened arrays
                Object[] flatXData;
                Object[] flatEdgeData;
                if (reuseFlat && cachedFlatXDict != null) {
                    flatXData  = new Object[]{cachedFlatXDict, cachedXShapeDict};
                    flatEdgeData = new Object[]{cachedFlatEdgeDict, cachedEdgeCounts};
                } else {
                    flatXData    = flattenXDict(xDict);
                    flatEdgeData = flattenEdgeDict(edgeDict);
                    cachedFlatXDict   = (Map<String, float[]>)   flatXData[0];
                    cachedXShapeDict  = (Map<String, int[]>)      flatXData[1];
                    cachedFlatEdgeDict= (Map<String, int[]>)      flatEdgeData[0];
                    cachedEdgeCounts  = (Map<String, Integer>)    flatEdgeData[1];
                }

                // Edge relations never change: build once and reuse
                if (cachedEdgeRels == null) {
                    cachedEdgeRels = buildEdgeRelations(gnnInputs);
                }

                // edge attributes come keyed by node type: python wants them by edge relation
                Map<String, double[][]> eaByEdgeRel = new HashMap<>();
                for (TorchInputSpecs spec : gnnInputs)
                    if (edge_attr.containsKey(spec.getType()))
                        eaByEdgeRel.put(spec.getEdgeRelation().name(), edge_attr.get(spec.getType()));
                Object[] flatEAData = flattenXDict(eaByEdgeRel);

                Object pythonResult = modelInterpreter.invoke(
                        "forward_hetero_fast_",
                        modelRef,
                        flatXData[0], flatXData[1],
                        flatEdgeData[0], flatEdgeData[1],
                        cachedEdgeRels,
                        flatEAData[0], flatEAData[1],
                        withgradients, targetRow
                );

                List<Object> pyTuple = (List<Object>) pythonResult;
                cachedHeteroResult[0] = convertNDArrayTo2D((NDArray) pyTuple.get(0));

                // gradients: [class][row][col] per node type and per edge relation
                cachedHeteroResult[1] = null;
                if (withgradients) {
                    Map<String, double[][][]> gradsDict = new HashMap<>();
                    for (Map.Entry<String, Object> e : ((Map<String, Object>) pyTuple.get(1)).entrySet())
                        gradsDict.put("x/" + e.getKey(), convertNDArrayTo3D((NDArray) e.getValue()));
                    for (Map.Entry<String, Object> e : ((Map<String, Object>) pyTuple.get(2)).entrySet())
                        gradsDict.put("ea/" + e.getKey(), convertNDArrayTo3D((NDArray) e.getValue()));
                    cachedHeteroResult[1] = gradsDict;
                }

                rememberInput(xDict, edgeDict, edge_attr, targetRow);
                return cachedHeteroResult;
            }

        } catch (JepException e) {
            System.err.println("Failed forward pass: " + e);
            return null;
        }
    }

    private static float[] flattenMatrix(double[][] matrix) {
        final int rows = matrix.length;
        if (rows == 0) return new float[0];
        final int cols = matrix[0].length;
        final float[] flat = new float[rows * cols];
        int idx = 0;
        for (int r = 0; r < rows; r++) {
            final double[] row = matrix[r];
            for (int c = 0; c < cols; c++) flat[idx++] = (float) row[c];
        }
        return flat;
    }

    private static int[] flattenEdges(ArrayList<ArrayList<Integer>> edges) {
        if (edges == null || edges.isEmpty()) return new int[0];
        final ArrayList<Integer> src = edges.get(0);
        final int numEdges = src.size();
        if (numEdges == 0) return new int[0];
        final ArrayList<Integer> dst = edges.get(1);
        final int[] flat = new int[2 * numEdges];
        for (int i = 0; i < numEdges; i++) {
            flat[i] = src.get(i);
            flat[numEdges + i] = dst.get(i);
        }
        return flat;
    }

    private static Object[] flattenXDict(Map<String, double[][]> xDict) {
        final Map<String, float[]> flatX  = new HashMap<>(xDict.size());
        final Map<String, int[]>   shapes = new HashMap<>(xDict.size());
        for (Map.Entry<String, double[][]> e : xDict.entrySet()) {
            final double[][] m = e.getValue();
            final int rows = m.length, cols = rows == 0 ? 0 : m[0].length;
            flatX.put(e.getKey(), flattenMatrix(m));
            shapes.put(e.getKey(), new int[]{rows, cols});
        }
        return new Object[]{flatX, shapes};
    }

    private static Object[] flattenEdgeDict(Map<String, ArrayList<ArrayList<Integer>>> edgeDict) {
        final Map<String, int[]>    flatEdges = new HashMap<>(edgeDict.size());
        final Map<String, Integer>  counts    = new HashMap<>(edgeDict.size());
        for (Map.Entry<String, ArrayList<ArrayList<Integer>>> e : edgeDict.entrySet()) {
            final ArrayList<ArrayList<Integer>> edges = e.getValue();
            int num = 0;
            int[] flat = new int[0];
            if (edges != null && !edges.isEmpty()) {
                final ArrayList<Integer> src = edges.get(0);
                num = src.size();
                if (num > 0) {
                    final ArrayList<Integer> dst = edges.get(1);
                    flat = new int[2 * num];
                    for (int i = 0; i < num; i++) {
                        flat[i] = src.get(i);
                        flat[num + i] = dst.get(i);
                    }
                }
            }
            flatEdges.put(e.getKey(), flat);
            counts.put(e.getKey(), num);
        }
        return new Object[]{flatEdges, counts};
    }

    private double[][] convertNDArrayTo2D(NDArray array) {
        Object raw = array.getData();
        double[] flatData = PyUtils.toDoubleArray(raw);
        int[] dims = array.getDimensions();
        if (dims.length == 2) return PyUtils.convertTo2D(flatData, dims[0], dims[1]);
        if (dims.length == 1) return new double[][]{flatData};
        throw new RuntimeException("Invalid output shape: " + Arrays.toString(dims));
    }

    private double[][][] convertNDArrayTo3D(NDArray array) {
        double[] flat = PyUtils.toDoubleArray(array.getData());
        int[] dims = array.getDimensions();
        if (dims.length != 3) throw new RuntimeException("Expected 3-D gradients, got shape " + Arrays.toString(dims));
        double[][][] out = new double[dims[0]][][];
        int block = dims[1] * dims[2];
        for (int c = 0; c < dims[0]; c++)
            out[c] = PyUtils.convertTo2D(Arrays.copyOfRange(flat, c * block, (c + 1) * block), dims[1], dims[2]);
        return out;
    }

    private void correctBinaryOutput(Object outputObj, int[] dims) {
        if (dims.length == 2 && dims[0] == 1 && dims[1] == 2) {
            double[][] output = (double[][]) outputObj;
            if (output[0][0] == 1.0 || output[0][0] == 0.0) output[0][0] = 1.0 - output[0][1];
            if (output[0][1] == 1.0 || output[0][1] == 0.0) output[0][1] = 1.0 - output[0][0];
        }
    }

    private Map<String, String[]> buildEdgeRelations(List<TorchInputSpecs> gnnInputs) {
        Map<String, String[]> edgeRels = new HashMap<>();
        for (TorchInputSpecs input : gnnInputs) {
            edgeRels.put(input.getEdgeRelation().name(),
                    new String[]{input.getEdgeRelation().getTypes()[0].getName(), input.getEdgeRelation().getTypes()[1].getName()});
        }
        return edgeRels;
    }

    public SharedInterpreter getModelInterpreter() { return modelInterpreter; }

    @Override
    public String toString() {
        return "TorchModelWrapper{" +
                "pyModel=" + modelName +
                ", class=" + modelClassName +
                ", interpreter=" + modelInterpreter +
                '}';
    }
}