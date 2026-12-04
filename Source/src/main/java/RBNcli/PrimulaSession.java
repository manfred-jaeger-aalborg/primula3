package RBNcli;

import PyManager.JepManager;
import RBNExceptions.RBNIllegalArgumentException;
import RBNLearning.GradientGraph;
import RBNLearning.RelData;
import RBNLearning.RelDataForOneInput;
import RBNLearning.Sampler;
import RBNgui.InferenceModule;
import RBNgui.LearnModule;
import RBNgui.ParameterTableModel;
import RBNgui.Primula;
import RBNLearning.GradientGraphO;
import RBNinference.BayesConstructor;
import RBNinference.GGThread;
import RBNinference.MapThread;
import RBNinference.SampleProbs;
import RBNinference.SampleThread;
import RBNpackage.*;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.UncheckedIOException;
import java.util.*;

/**
 * Headless entry point to PRIMULA: load an .rbn/.rdef pair, add query atoms
 * from strings, run MCMC or MAP inference and get the results back per
 * ground atom. Used by PrimulaCLI, and meant to replace the load/query/run
 * boilerplate of the classes in Experiments.
 *
 * Atom syntax (queries and evidence): Rel(arg,...,arg), where each arg is
 *   - an element name, or an integer for Integer-typed arguments
 *   - * for all elements of the argument's type
 *   - [R] for the elements of the argument's type for which the unary
 *     relation R of the data is true, e.g. Q([source])
 * A 0-ary relation is written Rel or Rel(). Evidence adds =value:
 * R(c)=false, LandUse(F1)=PAST, Pollution(*)=LOW.
 *
 * Example:
 *   PrimulaSession s = PrimulaSession.load(new File("m.rbn"), new File("d.rdef"));
 *   s.addEvidence("Pollution(*)=LOW");
 *   s.addQuery("LandUse(*)");
 *   s.inference().setNumChains(20);
 *   List<MapResult> res = s.runMAP();
 *   PrimulaSession.writeMapCSV(res, new File("map.csv"));
 */
public class PrimulaSession {

	/**
	 * Marginal distribution of one query atom estimated by MCMC; tuple holds the element indices of args.
	 * samples and weight describe the whole run: the number of samples drawn and their average weight.
	 */
	/**
	 * One query atom of an MCMC run. networkSeconds / samplingSeconds: the time of the run's inference, the same on every
	 * result of a run: building the ground Bayesian network (and preparing it for sampling), then sampling. Neither
	 * includes the JVM start, parsing the model or loading Python (Jep) and a torch model, which happen before.
	 */
	public record McmcResult(Rel rel, int[] tuple, String[] args, String[] values, double[] probs, double[] variances,
							 int samples, double weight, double networkSeconds, double samplingSeconds) {
		public String atom() { return atomString(rel, args); }
	}

	/** Most probable value of one query atom found by MAP inference; tuple holds the element indices of args */
	public record MapResult(Rel rel, int[] tuple, String[] args, String value) {
		public String atom() { return atomString(rel, args); }
	}

	private final Primula primula;
	private final InferenceModule im;
	/* query atoms collected by addQuery, handed to the InferenceModule before a run */
	private final LinkedHashMap<Rel, GroundAtomList> pending = new LinkedHashMap<>();
	private double mapLogLikelihood = Double.NaN;
	private LearnModule lm;
	private boolean verbose = false;

	private PrimulaSession(Primula primula) {
		this.primula = primula;
		this.im = primula.createInferenceModule();
	}

	/**
	 * Loads the data and the model; the .rdef has to be loaded first. An RBN
	 * with a GNN (COMPUTEWITHTORCH) needs a Python environment, set with
	 * JepManager.setPythonHome or the PYTHON_PRIMULA environment variable.
	 */
	public static PrimulaSession load(File rbnFile, File rdefFile) {
		if (!rdefFile.isFile())
			throw new IllegalArgumentException("No such .rdef file: " + rdefFile);
		if (!rbnFile.isFile())
			throw new IllegalArgumentException("No such .rbn file: " + rbnFile);
		if (usesTorch(rbnFile) && JepManager.getPythonHome() == null)
			throw new IllegalArgumentException(rbnFile.getName() + " contains a GNN (COMPUTEWITHTORCH): "
					+ "set the Python environment with --python <env>, the PYTHON_PRIMULA environment variable, "
					+ "or Options > GNN settings in the GUI");
		Primula primula = new Primula();
		primula.loadSparseRelFile(rdefFile);
		if (primula.getRels() == null)
			throw new IllegalArgumentException("Could not read " + rdefFile);
		primula.loadRBNFunction(rbnFile);
		if (primula.getRBN() == null)
			throw new IllegalArgumentException("Could not read " + rbnFile);
		return new PrimulaSession(primula);
	}

	private static boolean usesTorch(File rbnFile) {
		try {
			return JepManager.usesTorch(rbnFile);
		} catch (IOException e) {
			throw new IllegalArgumentException("Could not read " + rbnFile, e);
		}
	}

	public Primula primula() { return primula; }

	/** The InferenceModule, for settings without a dedicated method here */
	public InferenceModule inference() { return im; }

	public RelStruc structure() { return primula.getRels(); }

	/** The probabilistic relations of the RBN, i.e. the ones that can be queried */
	public Rel[] queryableRels() { return primula.getRBN().Rels(); }

	public Rel findRel(String name) {
		for (Rel r : queryableRels())
			if (r.name().equals(name))
				return r;
		StringJoiner known = new StringJoiner(", ");
		for (Rel r : queryableRels())
			known.add(r.name() + "/" + r.getArity());
		throw new IllegalArgumentException("Unknown probabilistic relation '" + name + "'; the RBN defines: " + known);
	}

	/** Sets RBN parameters or numeric relation atoms, e.g. "alpha" -> 0.3 */
	public void setParameters(Map<String, Double> values) {
		String[] names = values.keySet().toArray(new String[0]);
		double[] vals = new double[names.length];
		for (int i = 0; i < names.length; i++)
			vals[i] = values.get(names[i]);
		primula.setParameters(names, vals);
	}

	/* a relation and the argument tuples matched by an atom pattern */
	private record Atoms(Rel rel, int[][] tuples) {}

	/**
	 * The ground atoms matched by Rel(arg,...,arg), see the class comment for
	 * the syntax; context names the pattern in error messages.
	 */
	private Atoms matchAtoms(String pattern, String context) {
		String q = pattern.trim();
		int open = q.indexOf('(');
		String relname;
		String[] argstrings;
		if (open == -1) {
			relname = q;
			argstrings = new String[0];
		} else {
			if (!q.endsWith(")"))
				throw new IllegalArgumentException(context + ": expected Rel(arg,...)");
			relname = q.substring(0, open).trim();
			String inner = q.substring(open + 1, q.length() - 1).trim();
			argstrings = inner.isEmpty() ? new String[0] : inner.split(",");
		}
		Rel rel = findRel(relname);
		if (argstrings.length != rel.getArity())
			throw new IllegalArgumentException(context + ": " + relname + " has arity " + rel.getArity()
					+ " but " + argstrings.length + " arguments were given");
		if (argstrings.length == 0)
			return new Atoms(rel, new int[][]{new int[0]});

		Type[] types = rel.getTypes();
		Vector<int[]> domains = new Vector<>();
		try {
			for (int i = 0; i < argstrings.length; i++) {
				String a = argstrings[i].trim();
				int[] typed = structure().allElements(types[i]);
				if (a.equals("*"))
					domains.add(typed);
				else if (a.startsWith("[") && a.endsWith("]"))
					domains.add(elementsWith(a.substring(1, a.length() - 1).trim(), typed, context));
				else
					domains.add(new int[]{elementIndex(a, types[i], typed, context)});
			}
		} catch (RBNIllegalArgumentException e) {
			throw new IllegalArgumentException(context + ": " + e.getMessage(), e);
		}
		return new Atoms(rel, RBNutilities.rbnutilities.cartesProd(domains));
	}

	/* the elements of typed for which the unary relation filter of the data is true, for [filter] arguments */
	private int[] elementsWith(String filter, int[] typed, String context) throws RBNIllegalArgumentException {
		Signature sig = structure().signature();
		Rel r = sig != null ? sig.getRelByName(filter) : null;
		if (sig != null && (r == null || r.getArity() != 1))
			throw new IllegalArgumentException(context + ": [" + filter + "] needs a unary relation of the data");
		Set<Integer> with = new HashSet<>();
		for (int e : structure().allElements(new TypeRel(filter)))
			with.add(e);
		return Arrays.stream(typed).filter(with::contains).toArray();
	}

	/** Adds all ground atoms matching the query pattern, see the class comment for the syntax */
	public void addQuery(String query) {
		Atoms atoms = matchAtoms(query, "Query '" + query + "'");
		GroundAtomList gal = pending.computeIfAbsent(atoms.rel(), r -> new GroundAtomList());
		for (int[] tuple : atoms.tuples())
			gal.add(atoms.rel(), tuple);
	}

	/**
	 * Adds evidence Rel(arg,...)=value for all matching ground atoms, on top of
	 * (and replacing) the evidence in the .rdef. value is true/false for
	 * Boolean relations and one of the values of a categorical relation.
	 */
	public void addEvidence(String evidence) {
		String context = "Evidence '" + evidence + "'";
		int eq = evidence.lastIndexOf('=');
		if (eq == -1)
			throw new IllegalArgumentException(context + ": expected Rel(arg,...)=value");
		Atoms atoms = matchAtoms(evidence.substring(0, eq), context);
		Rel rel = atoms.rel();
		String value = evidence.substring(eq + 1).trim();
		int v;
		if (rel instanceof BoolRel) {
			if (value.equalsIgnoreCase("true") || value.equals("1"))
				v = 1;
			else if (value.equalsIgnoreCase("false") || value.equals("0"))
				v = 0;
			else
				throw new IllegalArgumentException(context + ": " + rel.name() + " is Boolean, the value must be true or false");
		} else if (rel instanceof CatRel) {
			Integer idx = rel.get_Int_val(value);
			if (idx == null)
				throw new IllegalArgumentException(context + ": " + rel.name() + " has the values "
						+ String.join(",", valueNames(rel)) + ", not '" + value + "'");
			v = idx;
		} else
			throw new IllegalArgumentException(context + ": evidence on numeric relations is not supported");

		OneStrucData inst = primula.getInstantiation();
		for (int[] tuple : atoms.tuples()) {
			if (tuple.length > 0)
				inst.delete(rel, tuple); // replace instead of adding a contradicting value
			inst.add(rel, tuple, v);
		}
	}

	private int elementIndex(String a, Type type, int[] typed, String context) {
		int idx;
		if (type instanceof TypeInteger) {
			try {
				idx = Integer.parseInt(a);
			} catch (NumberFormatException e) {
				throw new IllegalArgumentException(context + ": '" + a + "' is not an integer");
			}
		} else {
			idx = structure().getNames().indexOf(a);
			if (idx == -1)
				throw new IllegalArgumentException(context + ": no element named '" + a + "'");
		}
		for (int t : typed)
			if (t == idx)
				return idx;
		throw new IllegalArgumentException(context + ": '" + a + "' is not of type " + type.getName());
	}

	private void flushQueries() {
		for (Map.Entry<Rel, GroundAtomList> e : pending.entrySet())
			im.addQueryAtoms(e.getKey(), e.getValue());
		pending.clear();
		if (im.getQueryatoms().isEmpty())
			throw new IllegalStateException("No query atoms: call addQuery first");
	}

	/**
	 * Runs MCMC until at least numSamples samples are drawn, or until
	 * maxSeconds have passed if maxSeconds > 0.
	 */
	public List<McmcResult> runMCMC(int numSamples, double maxSeconds) throws InterruptedException {
		flushQueries();
		Messages messages = new Messages();
		SampleThread st;
		long start = System.nanoTime(), built, done;
		try {
			st = im.startSampleThread();   // builds the network, then starts sampling
			built = System.nanoTime();
			long deadline = deadline(maxSeconds);
			long next = System.currentTimeMillis() + 1000;
			while (st.isAlive() && st.getNumsamp() < numSamples && System.currentTimeMillis() < deadline) {
				Thread.sleep(20);
				if (System.currentTimeMillis() >= next) {
					messages.status(String.format(Locale.ROOT, "Samples: %,d / %,d", st.getNumsamp(), numSamples));
					next += 1000;
				}
			}
			// let the thread write its final update before stopSampleThread closes the log file
			st.setRunning(false);
			st.join();
			done = System.nanoTime();
			im.stopSampleThread();
		} catch (RuntimeException | InterruptedException e) {
			messages.fail();
			throw e;
		} finally {
			messages.close();
		}

		SampleProbs sp = st.getSprobs();
		if (sp.getSize() > 0 && sp.getWeight() == 0)
			System.err.println("Warning: all samples have weight 0 (the evidence was never matched), "
					+ "the probabilities are undefined (NaN). Try another sampling order.");
		List<McmcResult> results = new ArrayList<>();
		for (Map.Entry<Rel, GroundAtomList> e : im.getQueryatoms().entrySet()) {
			Rel rel = e.getKey();
			GroundAtomList gal = e.getValue();
			double[][] probs = sp.getProbs(rel);
			double[][] vars = sp.getVariance(rel);
			String[] values = valueNames(rel);
			for (int i = 0; i < gal.size(); i++) {
				int[] tuple = gal.atomAt(i).args();
				results.add(new McmcResult(rel, tuple, argNames(rel, tuple), values, probs[i], vars[i],
						sp.getSize(), sp.getWeight(), (built - start) / 1e9, (done - built) / 1e9));
			}
		}
		System.out.println("MCMC samples drawn: " + sp.getSize() + ", average sample weight: " + sp.getWeight());
		System.out.println(String.format(Locale.ROOT, "MCMC time: network %.3f s, sampling %.3f s "
				+ "(without start-up, model parsing and Python / torch model loading)", (built - start) / 1e9, (done - built) / 1e9));
		if (bayesNetDot != null && im.getPFNetwork() != null) {
			try {
				im.getPFNetwork().writeDot(bayesNetDot, structure(), im.getQueryatoms());
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
		}
		return results;
	}

	private File bayesNetDot;

	/** If dot is set, runMCMC writes the ground Bayesian network it sampled to this file in the Graphviz DOT format */
	public void setBayesNetDot(File dot) {
		bayesNetDot = dot;
	}

	private File gradientGraphDot;
	private boolean gradientGraphGrounding;

	/**
	 * If dot is set, runMAP writes its gradient graph to this file in the Graphviz DOT format;
	 * with grounding, the inner nodes also show their ground formula or the atoms they depend on
	 */
	public void setGradientGraphDot(File dot, boolean grounding) {
		gradientGraphDot = dot;
		gradientGraphGrounding = grounding;
	}

	/** Runs MAP inference with the restarts and search settings of inference() */
	public List<MapResult> runMAP() throws InterruptedException {
		return runMAP(0);
	}

	/**
	 * Runs MAP inference with the restarts and search settings of inference().
	 * If maxSeconds > 0, no new restart is begun after maxSeconds (the running
	 * one is finished); needed for restarts -1 (until stopped).
	 */
	public List<MapResult> runMAP(double maxSeconds) throws InterruptedException {
		if (im.getMAPRestarts() == -1 && maxSeconds <= 0)
			throw new IllegalArgumentException("MAP restarts -1 (until stopped) needs a time limit");
		flushQueries();
		Messages messages = new Messages();
		GradientGraph gg;
		try {
			gg = im.startMapThread();
			if (gg == null)
				throw new IllegalStateException("MAP inference could not be started (see messages above)");
			MapThread mt = im.getMapthr();
			mt.join(millis(maxSeconds));
			if (maxSeconds > 0)
				im.stopMapThread();
			mt.join();
			if (mt.getBestMapVals() == null)
				throw new IllegalStateException("MAP inference found no solution (see the errors above)");
		} catch (RuntimeException | InterruptedException e) {
			messages.fail();
			throw e;
		} finally {
			messages.close();
		}

		if (gradientGraphDot != null && gg instanceof GradientGraphO ggo) {
			try {
				ggo.writeDot(gradientGraphDot, structure(), gradientGraphGrounding);
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
		}

		HashMap<Rel, int[]> best = im.getMapthr().getBestMapVals();
		double[] ll = im.getMapthr().getBestLikelihood();
		mapLogLikelihood = ll != null ? ll[0] : Double.NaN;

		List<MapResult> results = new ArrayList<>();
		for (Rel rel : best.keySet()) {
			GroundAtomList gal = gg.mapatoms(rel);
			int[] vals = best.get(rel);
			for (int i = 0; i < gal.size(); i++) {
				int[] tuple = gal.atomAt(i).args();
				results.add(new MapResult(rel, tuple, argNames(rel, tuple), rel.get_String_val(vals[i])));
			}
		}
		return results;
	}

	/** Log-likelihood of the best MAP assignment of the last runMAP */
	public double mapLogLikelihood() { return mapLogLikelihood; }

	/* ---------------------------------------------------------------- */
	/* Messages during MCMC, MAP and learning */

	/**
	 * verbose: PRIMULA prints its progress messages during MCMC, MAP and learning.
	 * Otherwise they are held back, and shown only if the run fails.
	 */
	public void setVerbose(boolean verbose) {
		this.verbose = verbose;
		im.setVerbose(verbose);
	}

	private static long deadline(double maxSeconds) {
		return maxSeconds > 0 ? System.currentTimeMillis() + millis(maxSeconds) : Long.MAX_VALUE;
	}

	/* for Thread.join: 0 waits without limit */
	private static long millis(double seconds) {
		return seconds > 0 ? Math.max(1, (long) (seconds * 1000)) : 0;
	}

	/* PRIMULA's messages on stdout during one run: held back unless verbose */
	private final class Messages {
		private final PrintStream stdout = System.out;
		private final java.io.ByteArrayOutputStream held = new java.io.ByteArrayOutputStream();
		// on a terminal the status line is overwritten, otherwise one line per update
		private final boolean overwrite = System.console() != null && !verbose;
		private boolean statusShown;

		Messages() {
			if (!verbose)
				System.setOut(new PrintStream(held, true));
		}

		void status(String line) {
			if (verbose && !statusShown) {
				// PRIMULA's messages may end without a new line
				System.out.flush();
				System.err.println();
			}
			System.err.print(overwrite ? "\r" + line + "   " : line + "\n");
			System.err.flush();
			statusShown = true;
		}

		/* the run failed: show the held back messages, which may contain the error */
		void fail() {
			close();
			if (held.size() > 0)
				System.err.print("PRIMULA messages:\n" + held + "\n");
		}

		void close() {
			if (statusShown && overwrite)
				System.err.println();
			statusShown = false;
			System.setOut(stdout);
		}
	}

	/* ---------------------------------------------------------------- */
	/* Bayesian network ("Construct Bayesian Network" in the GUI) */

	/**
	 * The "Construction Mode" options of the GUI. The network is not decomposed: the decomposition
	 * code of BayesConstructor still uses an older CPT layout (see marginalizeOut).
	 */
	public record BnOptions(boolean querySpecific, boolean evidenceConditioned,
							boolean eliminateIsolatedZeroNodes, boolean layout) {
		/** The defaults of the GUI */
		public static BnOptions defaults() {
			return new BnOptions(false, true, true, true);
		}
	}

	/**
	 * Constructs the Bayesian network of the RBN, the data and its evidence (with the
	 * query atoms of addQuery for a query specific network) and writes it to out, in the
	 * Hugin .net format (also read by SamIam). The JavaBayes and Netica exports of
	 * Primula are disabled at the moment.
	 */
	public void writeBayesNet(File out, BnOptions o) throws Exception {
		GroundAtomList queries = new GroundAtomList();
		for (GroundAtomList gal : pending.values())
			for (int i = 0; i < gal.size(); i++)
				queries.add(gal.atomAt(i));
		if (o.querySpecific() && queries.size() == 0)
			throw new IllegalArgumentException("A query specific network needs query atoms (-q)");
		BayesConstructor constructor = new BayesConstructor(primula.getRBN(), primula.getRels(),
				primula.getInstantiation(), queries, out, primula);
		boolean done = constructor.constructCPTNetwork(
				o.evidenceConditioned() ? Primula.OPTION_EVIDENCE_CONDITIONED : Primula.OPTION_NOT_EVIDENCE_CONDITIONED,
				o.querySpecific() ? Primula.OPTION_QUERY_SPECIFIC : Primula.OPTION_NOT_QUERY_SPECIFIC,
				Primula.OPTION_NOT_DECOMPOSE,
				o.eliminateIsolatedZeroNodes() ? Primula.OPTION_ELIMINATE_ISOLATED_ZERO_NODES : Primula.OPTION_NOT_ELIMINATE_ISOLATED_ZERO_NODES,
				o.layout() ? Primula.OPTION_LAYOUT : Primula.OPTION_NO_LAYOUT,
				Primula.OPTION_HUGIN);
		if (!done || !out.isFile())
			throw new IllegalStateException("The Bayesian network could not be constructed (see the messages above)");
	}

	/* ---------------------------------------------------------------- */
	/* Learning */

	/** Parameter estimates of a learning run; logLikelihood is the one of the data under them */
	public record LearnResult(String[] names, double[] values, double logLikelihood) {}

	/**
	 * Samples numCases data cases from the model over the input structure of
	 * the .rdef (its evidence is ignored), leaving each value out with
	 * probability percMissing/100. As "Sample" in the GUI's Learn Module.
	 */
	public RelData sampleData(int numCases, double percMissing) {
		Sampler sampler = new Sampler();
		sampler.makeSampleStruc(primula);
		RelDataForOneInput cases = new RelDataForOneInput(structure());
		for (int i = 0; i < numCases; i++)
			cases.addCase(sampler.sampleOneStrucData(percMissing));
		RelData data = new RelData();
		data.add(cases);
		return data;
	}

	/** The LearnModule, for learning settings; the data are the cases of the .rdef */
	public LearnModule learning() {
		if (lm == null)
			lm = primula.createLearnModule();
		return lm;
	}

	/**
	 * Learns the RBN parameters (#name, $name) and the given numeric
	 * relations from the data of the .rdef, with the settings of learning().
	 * numRels holds relation names (all their atoms are learned) or ground
	 * atoms like w(a,b). If maxSeconds > 0, learning is stopped after
	 * maxSeconds; needed for restarts -1 (until stopped).
	 */
	public LearnResult learn(List<String> numRels, double maxSeconds) throws InterruptedException {
		LearnModule lm = learning();
		if (lm.getRestarts() == -1 && maxSeconds <= 0)
			throw new IllegalArgumentException("Learning restarts -1 (until stopped) needs a time limit");
		primula.setParamNumRels(numRels.isEmpty() ? new String[0][0] : new String[][]{numRels.toArray(new String[0])});
		if (primula.makeParameterIndex().isEmpty())
			throw new IllegalArgumentException("Nothing to learn: the RBN has no parameters (#name or $name) "
					+ "and no numeric relations to learn were given");

		Messages messages = new Messages();
		String[] names;
		double[] estimates;
		int n;
		try {
			lm.startLearning();
			GGThread thread = lm.getLearnThread();
			thread.join(millis(maxSeconds));
			if (maxSeconds > 0)
				thread.setStopped();
			thread.join();

			ParameterTableModel table = lm.getParammodel();
			names = table.getParameters();
			estimates = table.getEstimates();
			n = names.length - 1; // the last row is the log-likelihood
			if (estimates[n] == 0 && Arrays.stream(estimates).allMatch(v -> v == 0))
				throw new IllegalStateException("Learning produced no estimates: no restart completed (see the errors above)");
		} catch (RuntimeException | InterruptedException e) {
			messages.fail();
			throw e;
		} finally {
			messages.close();
		}
		return new LearnResult(Arrays.copyOf(names, n), Arrays.copyOf(estimates, n), estimates[n]);
	}

	/** Writes parameters as "name value" lines, readable with readParameters (e.g. --params) */
	public static void writeParameters(LearnResult result, File out) throws IOException {
		try (PrintWriter w = new PrintWriter(new FileWriter(out))) {
			w.println("# PRIMULA parameters, log-likelihood of the data: " + result.logLikelihood());
			for (int i = 0; i < result.names().length; i++)
				w.println(result.names()[i] + "\t" + result.values()[i]);
		}
	}

	/** Reads a parameter file written by writeParameters: "name value" per line, # comments */
	public static LinkedHashMap<String, Double> readParameters(File in) throws IOException {
		LinkedHashMap<String, Double> params = new LinkedHashMap<>();
		int lineno = 0;
		for (String line : java.nio.file.Files.readAllLines(in.toPath())) {
			lineno++;
			line = line.trim();
			if (line.isEmpty() || line.startsWith("# ") || line.equals("#"))
				continue;
			// names can contain spaces only inside the argument list, e.g. w(a, b): the value is the last field
			int sep = Math.max(line.lastIndexOf(' '), line.lastIndexOf('\t'));
			try {
				if (sep == -1)
					throw new NumberFormatException();
				params.put(line.substring(0, sep).trim(), Double.parseDouble(line.substring(sep + 1)));
			} catch (NumberFormatException e) {
				throw new IllegalArgumentException(in + " line " + lineno + ": expected \"name value\", got \"" + line + "\"");
			}
		}
		return params;
	}

	private String[] argNames(Rel rel, int[] args) {
		Type[] types = rel.getTypes();
		String[] names = new String[args.length];
		for (int i = 0; i < args.length; i++)
			names[i] = types[i] instanceof TypeInteger ? String.valueOf(args[i]) : structure().nameAt(args[i]);
		return names;
	}

	private static String[] valueNames(Rel rel) {
		String[] names = new String[(int) rel.numvals()];
		for (int i = 0; i < names.length; i++)
			names[i] = rel.get_String_val(i);
		return names;
	}

	private static String atomString(Rel rel, String[] args) {
		return rel.name() + "(" + String.join(",", args) + ")";
	}

	/* CSV output: one row per atom and value for MCMC, one row per atom for MAP */

	public static void writeMcmcCSV(List<McmcResult> results, File out) throws IOException {
		try (PrintWriter w = new PrintWriter(new FileWriter(out))) {
			// samples / weight: number of MCMC samples drawn and their average weight; network_seconds / sampling_seconds:
			// the time of the inference (McmcResult); all four are the same for every row of a run
			w.println("relation,args,value,probability,variance,samples,weight,network_seconds,sampling_seconds");
			for (McmcResult r : results)
				for (int v = 0; v < r.values().length; v++)
					w.println(r.rel().name() + "," + csvQuote(String.join(",", r.args())) + "," + csvQuote(r.values()[v])
							+ "," + r.probs()[v] + "," + r.variances()[v] + "," + r.samples() + "," + r.weight()
							+ "," + r.networkSeconds() + "," + r.samplingSeconds());
		}
	}

	public static void writeMapCSV(List<MapResult> results, File out) throws IOException {
		try (PrintWriter w = new PrintWriter(new FileWriter(out))) {
			w.println("relation,args,value");
			for (MapResult r : results)
				w.println(r.rel().name() + "," + csvQuote(String.join(",", r.args())) + "," + csvQuote(r.value()));
		}
	}

	private static String csvQuote(String s) {
		if (s.contains(",") || s.contains("\"") || s.contains("\n"))
			return "\"" + s.replace("\"", "\"\"") + "\"";
		return s;
	}
}
