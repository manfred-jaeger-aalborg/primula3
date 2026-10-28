package RBNinference;

import java.io.*;
import java.util.*;

import PyManager.GnnPy;
import PyManager.JepManager;
import RBNExceptions.RBNNaNException;
import RBNLearning.*;
import RBNgui.*;
import RBNpackage.*;
import jep.SharedInterpreter;

public class MapThread extends GGThread {
	
	Primula myprimula;
	InferenceModule myinfmodule;
	LearnModule myLearnModule;
	GradientGraphO gg;
	MapVals mapprobs;
	boolean running;
    private GnnPy gnnPy;
//    private final boolean gnnIntegration;
	private HashMap<Rel,int[]> bestMapVals;
	private double[] bestLikelihood;
	// number of finished restarts, for progress displays
	private volatile int completedRestarts;

    public boolean isSampling;
	public MapThread(InferenceModule infmodule,
			Primula mypr,
			GradientGraphO ggarg){
		myinfmodule = infmodule;
		myprimula = mypr;
		gg = ggarg;
		mapprobs = new MapVals(infmodule.getQueryatoms());
		if (infmodule.getInferenceModuleGUI() != null)
			mapprobs.addObserver(infmodule.getInferenceModuleGUI());
		this.isSampling = false;
	}

	public void run(){
        this.isSampling = true;
		running = true;
		
		/* Open a LearnModule to monitor parameter values, if
		 * there are any free parameters in the model
		 */
		if (gg.parameters().size() > 0){
			myLearnModule = myprimula.openLearnModuleForMap();
			myLearnModule.setParameters(gg.parameters());
			gg.setLearnModule(myLearnModule);
		}

		HashMap<Rel,int[]> newmapvals = new HashMap<>();
		
		int maxrestarts = myinfmodule.getMAPRestarts();
		int currentRestarts = 1;
		double oldll=Double.NEGATIVE_INFINITY;
		double newll=0;
		OneStrucData onsd = new OneStrucData(myprimula.getInstantiation());

		double averageTimeRestarts = 0;
		double bestTimeRestarts = Double.POSITIVE_INFINITY;
		long startMap = System.currentTimeMillis();
		while (running && ((maxrestarts == -1) || (currentRestarts <= maxrestarts))) {
			long startrestart = System.currentTimeMillis();
			try {
				newll = gg.mapInference(this);
				if (!Double.isNaN(newll)) {
					if (newll > oldll) {
						oldll = newll;
						newmapvals = gg.getMapVals();
						bestMapVals = newmapvals;
						bestLikelihood = new double[]{newll};
						mapprobs.setMVs(newmapvals);
						mapprobs.setLL(String.valueOf(oldll));
						if (gg.parameters().size() > 0)
							myLearnModule.setParameterValues(gg.getParameters(), newll);

						OneStrucData result = new OneStrucData();
						result.setParentRelStruc(myprimula.getRels());

						for (Rel key : bestMapVals.keySet()) {
							GroundAtomList gal = gg.mapatoms(key);
							for (int i = 0; i < gal.size(); i++) {
								result.add(gal.atomAt(i), bestMapVals.get(key)[i], "?");
							}
						}
						onsd.add(result);
					}
					mapprobs.setRestarts(currentRestarts);
					completedRestarts = currentRestarts;
					mapprobs.notifyObservers();

					currentRestarts++;
					long endrestart = System.currentTimeMillis();
					long time = endrestart - startrestart;
					if (time < bestTimeRestarts)
						bestTimeRestarts = time;
					averageTimeRestarts += time;
				} else
					System.out.println("MAP search aborted");
			} catch (RBNNaNException e) {
				throw new RuntimeException(e);
			}
		}
		long endMap = System.currentTimeMillis();
		System.out.println("MAP search finished in " + (endMap - startMap) / 1000.0 + " s");
		System.out.println("Average time for " + (currentRestarts-1) + " restarts: " + (averageTimeRestarts / (currentRestarts-1) / 1000.0) + " s");
		System.out.println("Best log-likelihood found: " + oldll);
		gg.bestll = oldll;

		// save res as pickle
//		String path = "/Users/lz50rg/Dev/dinga/fairmofsyncondition/res.pkl";
//		String path = "/Users/lz50rg/Dev/RSE/res.pkl";
//		createInputs(onsd, path);

        this.isSampling = false;
	}

	public int getCompletedRestarts() {
		return completedRestarts;
	}

	public GradientGraphO getGG() {
		return gg;
	}

	public void setRunning(boolean r){
		this.running = r;
	}

	public void createInputs(OneStrucData a, String path) {
		OneStrucData data = new OneStrucData(myprimula.getRels().getmydata().copy()); // only one copy per time
		SparseRelStruc sampledRel = new SparseRelStruc(myprimula.getRels().getNames(), data, myprimula.getRels().getCoords(), myprimula.getRels().signature());
		sampledRel.getmydata().add(a.copy());

		for(int i=0; i<myprimula.getRBN().prelements().length; i++) {
			if (myprimula.getRBN().cpmod_prelements_At(i) instanceof CatGnn) {
				CatGnn cpm = (CatGnn) myprimula.getRBN().cpmod_prelements_At(i);
				Map<Rel, int[][]> nodesDict = GnnPy.constructNodesDict(cpm, myprimula.getRels());
				Map<Integer, Integer> nodeMap = GnnPy.constructNodesDictMap(cpm, myprimula.getRels());

				Vector<BoolRel> boolRels = sampledRel.getBoolBinaryRelations();
				Map<String, double[][]> x_dict = GnnPy.inputAttrToDict(cpm, nodeMap, nodesDict, sampledRel);
				Map<String, ArrayList<ArrayList<Integer>>> edge_dict = GnnPy.edgesToDict(boolRels, sampledRel, nodeMap);

				savePickleGraph(x_dict, edge_dict, path);
			}
		}

	}
	public void savePickleHetero(Map<String, double[][]> xDict, Map<String, ArrayList<ArrayList<Integer>>> edgeDict, String path) {
		SharedInterpreter interpreter = JepManager.getInterpreter(true);
		interpreter.set("java_map_x", xDict);
		interpreter.set("java_map_edge", edgeDict);

		interpreter.exec(
				"import pickle\n" +
						"data_h = HeteroData()\n" +

						"for key, value in java_map_x.items():\n" +
						"    data_h[key].x = torch.as_tensor(value, dtype=torch.float32)\n" +

						"for key, value in java_map_edge.items():\n" +
						"    n_key = key.split('_to_')\n" + // here the key must have the form type_to_type
						"    if len(value) > 0:\n" +
						"        data_h[n_key[0], 'to', n_key[1]].edge_index = torch.as_tensor(value, dtype=torch.long)\n" +
						"    else:\n" +
						"        data_h[n_key[0], 'to', n_key[1]].edge_index = torch.empty((2, 0), dtype=torch.long)\n" +

						"with open('" + path + "', 'wb') as f:\n" +
						"    pickle.dump(data_h, f)\n"
		);
		System.out.println("Pickle written in: " + path);
	}

	public void savePickleGraph(Map<String, double[][]> xDict, Map<String, ArrayList<ArrayList<Integer>>> edgeDict, String path) {
		SharedInterpreter interpreter = JepManager.getInterpreter(true);
		interpreter.set("java_map_x", xDict);
		interpreter.set("java_map_edge", edgeDict);

		interpreter.exec(
				"import pickle\n" +
					"import torch\n" +
					"from torch_geometric.data import Data\n" +
					"data = Data()\n" +
					"if len(java_map_x) > 0:\n" +
					"    key = list(java_map_x.keys())[0]\n" +
					"    data.x = torch.as_tensor(java_map_x[key], dtype=torch.float32)\n" +

					"if len(java_map_edge) > 0:\n" +
					"    key = list(java_map_edge.keys())[0]\n" +
					"    value = java_map_edge[key]\n" +
					"    if value and len(value) > 0 and len(value[0]) > 0:\n" +
					"        data.edge_index = torch.as_tensor(value, dtype=torch.long)\n" +
					"    else:\n" +
					"        data.edge_index = torch.empty((2, 0), dtype=torch.long)\n" +
					"\n" +
					"with open('" + path + "', 'wb') as f:\n" +
					"    pickle.dump(data, f)\n"
		);
		System.out.println("Pickle written in: " + path);
	}

	public void setGg(GradientGraphO gg) {
		this.gg = gg;
	}

	public GnnPy getGnnPy() {
		return gnnPy;
	}

	public MapVals getMapprobs() {
		return mapprobs;
	}

	public boolean getRunning() {
		return this.running;
	}

	public HashMap<Rel, int[]> getBestMapVals() {
		return bestMapVals;
	}

	public ParameterTableModel getParameterTable() { return myLearnModule.getParammodel(); }

	public double[] getBestLikelihood() {
		return bestLikelihood;
	}
}
