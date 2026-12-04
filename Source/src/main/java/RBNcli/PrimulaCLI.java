package RBNcli;

import PyManager.JepManager;
import RBNcli.PrimulaSession.MapResult;
import RBNcli.PrimulaSession.LearnResult;
import RBNcli.PrimulaSession.McmcResult;
import RBNLearning.RelData;
import RBNgui.InferenceModule;
import RBNgui.LearnModule;
import RBNgui.PrimulaGUI;
import RBNpackage.ProbForm;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.io.File;
import java.util.*;
import java.util.concurrent.Callable;

/**
 * Command line interface to PRIMULA. Without arguments the GUI is opened.
 *
 *   primula mcmc --rbn m.rbn --rdef d.rdef -e "R(c)=false" -q "Q(*)" --samples 1000 --out mcmc.csv
 *   primula map  --rbn m.rbn --rdef d.rdef -q "LandUse(*)" --restarts 3 --chains 20 --out map.csv
 *   primula sample --rbn m.rbn --rdef structure.rdef -n 100 --missing 20 -o data.rdef
 *   primula learn --rbn m.rbn --rdef data.rdef -o params.txt
 *   primula mcmc --rbn m.rbn --rdef d.rdef --params params.txt -q "Q(*)"
 *   primula config python ~/miniconda3/envs/torch
 *   primula version
 *   primula gui
 *
 * See PrimulaSession for the query syntax.
 */
@Command(name = "primula", mixinStandardHelpOptions = true, versionProvider = PrimulaCLI.Version.class,
		description = "PRIMULA: inference in Relational Bayesian Networks.",
		subcommands = {PrimulaCLI.Mcmc.class, PrimulaCLI.MapCmd.class, PrimulaCLI.Learn.class,  PrimulaCLI.Sample.class,
				PrimulaCLI.Bn.class, PrimulaCLI.Config.class, PrimulaCLI.Version.class, PrimulaCLI.Gui.class})
public class PrimulaCLI {

	/** Handled by main before picocli (HeapSetting), declared here for --help */
	@Option(names = "--heap", paramLabel = "SIZE",
			description = "Maximum Java heap for this run in GB, e.g. 8, or with unit: 8GB, 4096MB (overrides PRIMULA_HEAP and config heap)")
	String heap;

	public static void main(String[] args) throws Exception {
		String[][] remaining = new String[1][];
		try {
			Integer code = HeapSetting.relaunchIfNeeded(args, remaining);
			if (code != null)
				System.exit(code);
		} catch (IllegalArgumentException e) {
			System.err.println("Error: " + e.getMessage());
			System.exit(1);
		}
		args = remaining[0];
		if (args.length == 0 || args[0].equals("gui")) {
			PrimulaGUI.main(new String[0]);
			return;
		}
		int code = new CommandLine(new PrimulaCLI())
				.setCaseInsensitiveEnumValuesAllowed(true)
				.setExecutionExceptionHandler((ex, cmd, parseResult) -> {
					// wrong files or queries: a message is enough, other errors keep their stack trace
					if (!(ex instanceof IllegalArgumentException || ex instanceof IllegalStateException))
						throw ex;
					cmd.getErr().println("Error: " + ex.getMessage());
					return 1;
				})
				.execute(args);
		// inference threads (and Python for GNN models) may keep the JVM alive
		System.exit(code);
	}

	/** Model and data: options shared by all commands that load an .rbn and an .rdef */
	static class ModelOptions {
		@Option(names = "--rbn", required = true, description = "RBN model file (.rbn)")
		File rbn;

		@Option(names = "--rdef", required = true, description = "Data file (.rdef)")
		File rdef;

		@Option(names = "--params", paramLabel = "FILE",
				description = "Set RBN parameters / numeric relation atoms from a parameter file (as written by learn -o)")
		File params;

		@Option(names = "--set", paramLabel = "NAME=VALUE",
				description = "Set an RBN parameter or numeric relation atom, after --params. Repeatable.")
		LinkedHashMap<String, Double> parameters = new LinkedHashMap<>();

		@Option(names = {"-v", "--verbose"}, description = "Print PRIMULA's messages during inference and learning (default: only the results)")
		boolean verbose;

		@Option(names = "--python", paramLabel = "ENV",
				description = "Python environment with jep and torch, for GNN models (its folder or bin/python). "
						+ "Default: the PYTHON_PRIMULA environment variable, then the one saved in the GUI (Options > GNN settings)")
		String python;

		PrimulaSession open() throws java.io.IOException {
			if (python != null) {
				if (!new File(python).exists())
					throw new IllegalArgumentException("No such Python environment: " + python);
				JepManager.setPythonHome(python);
			}
			if (params != null && !params.isFile())
				throw new IllegalArgumentException("No such parameter file: " + params);
			PrimulaSession s = PrimulaSession.load(rbn, rdef);
			if (params != null)
				s.setParameters(PrimulaSession.readParameters(params));
			if (!parameters.isEmpty())
				s.setParameters(parameters);
			s.setVerbose(verbose);
			return s;
		}
	}

	/** Queries, evidence and result file: options shared by the inference commands */
	static class QueryOptions {
		@Option(names = {"-q", "--query"}, required = true, paramLabel = "ATOMS",
				description = {"Query atoms, e.g. \"Q(*)\", \"edge(n1,*)\", \"hasinfo(3,2)\", \"Q([source])\". Repeatable.",
						"An argument is an element name, an integer, * (all elements of the argument's type) "
								+ "or [R] (the elements for which the unary relation R is true)."})
		List<String> queries;

		@Option(names = {"-e", "--evidence"}, paramLabel = "ATOMS=VALUE",
				description = {"Evidence, added to (and replacing) the evidence in the .rdef, "
						+ "e.g. \"R(c)=false\", \"LandUse(F1)=PAST\", \"Pollution(*)=LOW\". Repeatable."})
		List<String> evidence = new ArrayList<>();

		@Option(names = {"-o", "--out"}, description = "Write the results to this CSV file instead of the console")
		File out;

		void addTo(PrimulaSession s) {
			for (String e : evidence)
				s.addEvidence(e);
			for (String q : queries)
				s.addQuery(q);
		}
	}

	@Command(name = "mcmc", mixinStandardHelpOptions = true,
			description = "Estimate the marginal probabilities of the query atoms by MCMC sampling.")
	static class Mcmc implements Callable<Integer> {
		@Mixin
		ModelOptions model;

		@Mixin
		QueryOptions query;


		@Option(names = {"-n", "--samples"}, defaultValue = "1000", description = "Number of samples (default: ${DEFAULT-VALUE})")
		int samples;

		@Option(names = "--max-seconds", defaultValue = "0",
				description = "Stop after this many seconds even if fewer samples were drawn (0: no limit)")
		double maxSeconds;

		enum Order { forward, ripple }

		@Option(names = "--order", description = "Sampling order: ${COMPLETION-CANDIDATES} (default: forward)")
		Order order;

		@Option(names = "--adaptive", description = "Adaptive sampling (forward order only)")
		boolean adaptive;

		@Option(names = "--cpt-parents", description = "Max CPT parents")
		Integer cptParents;

		@Option(names = "--subsamples", description = "Subsamples (min, max)")
		Integer subsamples;

		@Option(names = "--adapt-subsamples", description = "Subsamples (adaptation)")
		Integer adaptSubsamples;

		enum Log {
			order(0), evidence(1), trace(2), trace_long(3), stats(4);
			final int index;
			Log(int index) { this.index = index; }
		}

		@Option(names = "--log", split = ",", paramLabel = "WHAT",
				description = "What to log while sampling, comma separated: ${COMPLETION-CANDIDATES} "
						+ "(order: sampling order, evidence, trace / trace_long: compact or long trace, stats: network statistics)")
		List<Log> log = new ArrayList<>();

		@Option(names = "--log-file", description = "Write the log to this file (default: the console)")
		File logFile;

		@Option(names = "--bn-dot", paramLabel = "FILE",
				description = "Write the ground Bayesian network sampled by MCMC (query-specific: the query atoms, "
						+ "the evidence and their ancestors) in the Graphviz DOT format")
		File bnDot;

		@Override
		public Integer call() throws Exception {
			PrimulaSession s = model.open();
			query.addTo(s);
			if (bnDot != null) s.setBayesNetDot(bnDot);
			var im = s.inference();
			if (order == Order.ripple && adaptive)
				throw new IllegalArgumentException("--adaptive works with the forward order only");
			if (order == Order.ripple) im.setSampleOrdMode(InferenceModule.OPTION_SAMPLEORD_RIPPLE);
			if (adaptive) im.setAdaptiveMode(InferenceModule.OPTION_SAMPLE_ADAPTIVE);
			if (cptParents != null) im.setCPTParents(cptParents);
			if (subsamples != null) im.setNumSubsamples_minmax(subsamples);
			if (adaptSubsamples != null) im.setNumSubsamples_adapt(adaptSubsamples);
			if (log.contains(Log.trace) && log.contains(Log.trace_long))
				throw new IllegalArgumentException("--log: choose either trace or trace_long");
			for (Log l : log)
				im.setSampleLogMode(l.index, true);
			if (logFile != null) {
				if (log.isEmpty())
					throw new IllegalArgumentException("--log-file needs --log");
				im.setLogfilename(logFile.getPath());
			}

			// a sampling log without --log-file is written to the console: keep it visible
			if (!log.isEmpty() && logFile == null)
				s.setVerbose(true);
			List<McmcResult> results = s.runMCMC(samples, maxSeconds);
			if (query.out != null) {
				PrimulaSession.writeMcmcCSV(results, query.out);
				System.out.println("Wrote " + results.size() + " atoms to " + query.out);
			} else {
				for (McmcResult r : results) {
					StringJoiner probs = new StringJoiner("  ");
					for (int v = 0; v < r.values().length; v++)
						probs.add(String.format("%s=%.4f (var %.2g)", r.values()[v], r.probs()[v], r.variances()[v]));
					System.out.println(r.atom() + "  " + probs);
				}
			}
			return 0;
		}
	}

	@Command(name = "map", mixinStandardHelpOptions = true,
			description = "Find the most probable joint assignment of the query atoms.")
	static class MapCmd implements Callable<Integer> {
		@Mixin
		ModelOptions model;

		@Mixin
		QueryOptions query;


		@Option(names = "--restarts", defaultValue = "1",
				description = "Number of restarts, -1 = until --max-seconds (default: ${DEFAULT-VALUE})")
		int restarts;

		@Option(names = "--max-seconds", defaultValue = "0",
				description = "Begin no new restart after this many seconds (0: no limit)")
		double maxSeconds;

		@Option(names = "--chains", description = "Number of Gibbs chains for the likelihood estimate")
		Integer chains;

		@Option(names = "--window", description = "Gibbs window size for the likelihood estimate (>= 2)")
		Integer window;

		@Option(names = "--max-fails", description = "Max. fails when sampling missing values")
		Integer maxFails;

		enum Search {
			lookahead(2), sampling(3), annealing(4), greedy(1);
			final int code;
			Search(int code) { this.code = code; }
		}

		@Option(names = "--search", description = {"MAP search algorithm: ${COMPLETION-CANDIDATES} (default: lookahead).",
				"lookahead, sampling and annealing are Algorithm 1, Algorithm 2 and Simulated Annealing in the GUI"})
		Search search;

		@Option(names = "--batch-size", description = "First batch size: atoms changed per search step")
		Integer batchSize;

		@Option(names = "--lookahead", description = "Lookahead depth of the lookahead search")
		Integer lookahead;

		@Option(names = "--greedy-iters", description = "Iterations of the greedy search (default: domain size)")
		Integer greedyIters;

		@Option(names = "--sa-iters", description = "Iterations of simulated annealing")
		Integer saIters;

		@Option(names = "--scoring-samples", description = "Sample size used to score candidate flips")
		Integer scoringSamples;

		@Option(names = "--patience", description = "Consecutive non-improving steps before the lookahead search stops (default: 1)")
		Integer patience;

		@Option(names = "--gg-dot", paramLabel = "FILE",
				description = "Write the gradient graph in the Graphviz DOT format (view: dot -Tpdf FILE -o gg.pdf)")
		File ggDot;

		@Option(names = "--gg-grounding",
				description = "With --gg-dot: label the inner nodes with their ground formula, or the atoms they depend on")
		boolean ggGrounding;

		@Override
		public Integer call() throws Exception {
			PrimulaSession s = model.open();
			query.addTo(s);
			var im = s.inference();
			if (restarts == 0 || restarts < -1)
				throw new IllegalArgumentException("--restarts must be >= 1, or -1 (until --max-seconds)");
			if (window != null && window < 2)
				throw new IllegalArgumentException("--window must be >= 2");
			im.setNumRestarts(restarts);
			if (chains != null) im.setNumChains(chains);
			if (window != null) im.setWindowSize(window);
			if (maxFails != null) im.setMaxFails(maxFails);
			if (search != null) im.setMapSearchAlg(search.code);
			if (batchSize != null) im.setBatchSearchSize(batchSize);
			if (lookahead != null) im.setLookaheadSearch(lookahead);
			if (greedyIters != null) im.setNumIterGreedyMap(greedyIters);
			if (saIters != null) im.setMaxIterSA(saIters);
			if (scoringSamples != null) im.setSampleSizeScoring(scoringSamples);
			if (patience != null) im.setMapPatience(patience);

			s.setGradientGraphDot(ggDot, ggGrounding);
			List<MapResult> results = s.runMAP(maxSeconds);
			System.out.println("MAP log-likelihood: " + s.mapLogLikelihood());
			if (query.out != null) {
				PrimulaSession.writeMapCSV(results, query.out);
				System.out.println("Wrote " + results.size() + " atoms to " + query.out);
			} else {
				for (MapResult r : results)
					System.out.println(r.atom() + " = " + r.value());
			}
			return 0;
		}
	}

	@Command(name = "learn", mixinStandardHelpOptions = true,
			description = {"Learn the RBN parameters (#name, $name) and, with --learn-rels, numeric relations "
					+ "from the data in --rdef (\"Learn\" in the Learn Module).",
					"Settings as in the Learn Module's Settings window."})
	static class Learn implements Callable<Integer> {
		@Mixin
		ModelOptions model;


		// split at the commas outside parentheses: w(a,b) is one atom
		@Option(names = "--learn-rels", split = ",(?![^(]*\\))", splitSynopsisLabel = ",", paramLabel = "REL",
				description = "Numeric relations of the data to learn, comma separated: a relation name (all its atoms) or a ground atom like w(a,b)")
		List<String> learnRels = new ArrayList<>();

		@Option(names = {"-o", "--out"}, description = "Write the learned parameters to this file (readable with --params)")
		File out;

		@Option(names = "--restarts", description = "Restarts, -1 = until --max-seconds (default: 1)")
		Integer restarts;

		@Option(names = "--max-seconds", defaultValue = "0", description = "Stop learning after this many seconds (0: no limit)")
		double maxSeconds;

		enum Strategy {
			batch(LearnModule.AscentBatch), adam(LearnModule.AscentAdam);
			final int code;
			Strategy(int code) { this.code = code; }
		}

		@Option(names = "--strategy", description = "Ascent strategy: ${COMPLETION-CANDIDATES} (default: adam)")
		Strategy strategy;

		enum Method {
			lbfgs(LearnModule.AscentLBFGS), adagrad(LearnModule.AscentAdagrad),
			fletcher_reeves(LearnModule.AscentFletcherReeves), greedy(LearnModule.AscentDirectGradient);
			final int code;
			Method(int code) { this.code = code; }
		}

		@Option(names = "--method", description = "Gradient method of a parameter update: ${COMPLETION-CANDIDATES} (default: lbfgs)")
		Method method;

		@Option(names = "--chains", description = "Gibbs chains, for incomplete data (default: 20)")
		Integer chains;

		@Option(names = "--window", description = "Gibbs window size (default: 20)")
		Integer window;

		@Option(names = "--max-fails", description = "Max. fails when sampling missing values (default: 5)")
		Integer maxFails;

		@Option(names = "--max-iterations", description = "Max. iterations of the gradient search (default: 200)")
		Integer maxIterations;

		@Option(names = "--dist-thresh", description = "Distance threshold (default: 1e-4)")
		Double distThresh;

		@Option(names = "--grad-dist-thresh", description = "Distance threshold of the gradient search (default: 1e-3)")
		Double gradDistThresh;

		@Option(names = "--llik-thresh", description = "Log-likelihood threshold (default: 1e-6)")
		Double llikThresh;

		@Option(names = "--likelihood-window", description = "Likelihood window (default: 300)")
		Integer likelihoodWindow;

		@Option(names = "--subsample-false", description = "Percentage of 'false' atoms used, sub-sampling the data (default: 100)")
		Integer subsampleFalse;

		@Option(names = "--batches", description = "Number of mini batches, adam strategy (default: 50)")
		Integer batches;

		@Option(names = "--blocks", description = "Number of parameter blocks (default: 1)")
		Integer blocks;

		enum Split { across_domains, by_domains }

		@Option(names = "--split", description = "How to split the data into mini batches: ${COMPLETION-CANDIDATES} (default: across_domains)")
		Split split;

		@Option(names = "--damping", description = "Damping factor (default: 0.99)")
		Double damping;

		@Option(names = "--adam-alpha", description = "Adam step size alpha (default: 0.01)")
		Double adamAlpha;

		@Option(names = "--adam-beta1", description = "Adam beta1 (default: 0.9)")
		Double adamBeta1;

		@Option(names = "--adam-beta2", description = "Adam beta2 (default: 0.999)")
		Double adamBeta2;

		@Option(names = "--adam-epsilon", description = "Adam epsilon (default: 1e-8)")
		Double adamEpsilon;

		enum Gradient { dense, sparse }

		@Option(names = "--gradient", description = "Gradient representation: ${COMPLETION-CANDIDATES} (default: sparse)")
		Gradient gradient;

		@Option(names = "--use-ggs", description = "Use gradient graphs")
		boolean useGGs;

		@Option(names = "--memoize", description = "With memoization")
		boolean memoize;

		@Option(names = "--no-random-init", description = "Do not initialize the numeric relations randomly")
		boolean noRandomInit;

		@Option(names = "--aca", description = "ACA")
		boolean aca;

		@Override
		public Integer call() throws Exception {
			PrimulaSession s = model.open();
			LearnModule lm = s.learning();
			lm.setVerbose(model.verbose);
			if (restarts != null) {
				if (restarts == 0 || restarts < -1)
					throw new IllegalArgumentException("--restarts must be >= 1, or -1 (until --max-seconds)");
				lm.setRestarts(restarts);
			}
			if (strategy != null) lm.setThreadStrategy(strategy.code);
			if (method != null) lm.setGGStrategy(method.code);
			if (chains != null) lm.setLearnSampleSize(chains);
			if (window != null) lm.setWindowSize(window);
			if (maxFails != null) lm.setMaxFails(maxFails);
			if (maxIterations != null) lm.setMaxIterations(maxIterations);
			if (distThresh != null) lm.setLineDistThresh(distThresh);
			if (gradDistThresh != null) lm.setGradDistThresh(gradDistThresh);
			if (llikThresh != null) lm.setLLikThresh(llikThresh);
			if (likelihoodWindow != null) lm.setLikelihoodWindow(likelihoodWindow);
			if (subsampleFalse != null) {
				if (subsampleFalse < 1 || subsampleFalse > 100)
					throw new IllegalArgumentException("--subsample-false must be between 1 and 100");
				lm.setSubsamples(subsampleFalse);
			}
			if (batches != null) lm.setNumbatches(batches);
			if (blocks != null) lm.setNumblocks(blocks);
			if (split != null) lm.setSplitmode(split == Split.by_domains ? RelData.SPLIT_BY_DOMAIN : RelData.SPLIT_ACROSS_DOMAINS);
			if (damping != null) lm.setDampingFac(damping);
			if (adamAlpha != null) lm.setAdamAlpha(adamAlpha);
			if (adamBeta1 != null) lm.setAdamBeta1(adamBeta1);
			if (adamBeta2 != null) lm.setAdamBeta2(adamBeta2);
			if (adamEpsilon != null) lm.setAdamEpsilon(adamEpsilon);
			if (gradient != null) lm.setType_of_gradient(gradient == Gradient.dense ? ProbForm.RETURN_ARRAY : ProbForm.RETURN_SPARSE);
			if (useGGs) lm.setUseGGs(true);
			if (memoize) lm.setUseMemoize(true);
			if (noRandomInit) lm.setRandomInit(false);
			if (aca) lm.setAca(true);

			LearnResult result = s.learn(learnRels, maxSeconds);
			System.out.println("Log-likelihood of the data: " + result.logLikelihood());
			if (out != null) {
				PrimulaSession.writeParameters(result, out);
				System.out.println("Wrote " + result.names().length + " parameters to " + out);
			} else {
				for (int i = 0; i < result.names().length; i++)
					System.out.println(result.names()[i] + " = " + result.values()[i]);
			}
			return 0;
		}
	}

	@Command(name = "sample", mixinStandardHelpOptions = true,
			description = {"Sample data cases from the model and save them as .rdef (\"Sample\" in the Learn Module).",
					"The cases are over the input structure of --rdef; its evidence is ignored."})
	static class Sample implements Callable<Integer> {
		@Mixin
		ModelOptions model;

		@Option(names = {"-n", "--cases"}, required = true, description = "Number of data cases")
		int cases;

		@Option(names = "--missing", defaultValue = "0",
				description = "Percentage of values left out, completely at random (default: ${DEFAULT-VALUE})")
		double missing;

		@Option(names = {"-o", "--out"}, required = true, description = "Output data file (.rdef)")
		File out;

		@Override
		public Integer call() throws Exception {
			if (cases < 1)
				throw new IllegalArgumentException("--cases must be >= 1");
			if (missing < 0 || missing > 100)
				throw new IllegalArgumentException("--missing must be between 0 and 100");
			PrimulaSession s = model.open();
			s.sampleData(cases, missing).saveToRDEF(out);
			System.out.println("Wrote " + cases + " sampled cases to " + out);
			return 0;
		}
	}

	@Command(name = "bn", mixinStandardHelpOptions = true,
			description = {"Construct the Bayesian network of the model and the data "
					+ "(\"Construct Bayesian Network\" in the GUI): save it (-o), open it in SamIam (--samiam), or both.",
					"Settings as in the GUI's Construction Mode menu. The network is not decomposed."})
	static class Bn implements Callable<Integer> {
		@Mixin
		ModelOptions model;

		@Option(names = {"-q", "--query"}, paramLabel = "ATOMS",
				description = "Query atoms, as for mcmc; needed with --query-specific. Repeatable.")
		List<String> queries = new ArrayList<>();

		@Option(names = {"-e", "--evidence"}, paramLabel = "ATOMS=VALUE",
				description = "Evidence, added to (and replacing) the evidence in the .rdef. Repeatable.")
		List<String> evidence = new ArrayList<>();

		@Option(names = {"-o", "--out"}, description = "Save the network to this file, in the Hugin .net format")
		File out;

		@Option(names = "--samiam", description = "Open the network in SamIam (see config samiam); returns when SamIam is closed")
		boolean samiam;

		@Option(names = "--query-specific", description = "Only the part of the network needed for the query atoms")
		boolean querySpecific;

		@Option(names = "--no-evidence", description = "Do not condition the network on the evidence")
		boolean noEvidence;

		@Option(names = "--show-isolated-zero", description = "Keep the isolated nodes with probability 0")
		boolean showIsolatedZero;

		@Option(names = "--no-layout", description = "Skip the layout of the nodes")
		boolean noLayout;

		@Override
		public Integer call() throws Exception {
			if (out == null && !samiam)
				throw new IllegalArgumentException("Give -o FILE, --samiam, or both");
			if (samiam)
				SamiamLauncher.checkHome();   // before the construction, which can take long
			PrimulaSession s = model.open();
			for (String e : evidence)
				s.addEvidence(e);
			for (String q : queries)
				s.addQuery(q);

			// for SamIam only: a temporary Hugin file, named after the model (SamIam shows the name)
			File file = out;
			if (file == null) {
				File dir = java.nio.file.Files.createTempDirectory("primula_bn").toFile();
				file = new File(dir, model.rbn.getName().replaceFirst("\\.rbn$", "") + ".net");
				dir.deleteOnExit();    // deleted in reverse order: the file first, then the folder
				file.deleteOnExit();
			}
			s.writeBayesNet(file, new PrimulaSession.BnOptions(querySpecific, !noEvidence,
					!showIsolatedZero, !noLayout));
			System.out.println();
			if (out != null)
				System.out.println("Wrote the Bayesian network to " + out);
			if (samiam) {
				System.out.println("Opening it in SamIam; close SamIam to end.");
				SamiamLauncher.open(file);
			}
			return 0;
		}
	}

	@Command(name = "config", mixinStandardHelpOptions = true,
			description = "Show or change the saved settings, shared with the GUI.",
			subcommands = {ConfigPython.class, ConfigHeap.class, ConfigSamiam.class})
	static class Config implements Callable<Integer> {
		@Override
		public Integer call() {
			ConfigPython.show();
			ConfigHeap.show();
			ConfigSamiam.show();
			return 0;
		}
	}

	@Command(name = "python", mixinStandardHelpOptions = true,
			description = {"Python environment with jep and torch, for GNN models (same setting as Options > GNN settings in the GUI).",
					"Without arguments: show the environment in use and where it comes from."})
	static class ConfigPython implements Callable<Integer> {
		@Parameters(arity = "0..1", paramLabel = "ENV", description = "Environment folder or its bin/python, to check and save")
		String env;

		@Option(names = "--unset", description = "Remove the saved environment")
		boolean unset;

		@Override
		public Integer call() {
			if (unset && env != null)
				throw new IllegalArgumentException("Give either an environment or --unset");
			if (unset) {
				JepManager.savePythonHome(null);
				System.out.println("Removed the saved Python environment.");
			}
			else if (env != null) {
				File home = JepManager.normalizePythonHome(env);
				if (!home.isDirectory())
					throw new IllegalArgumentException("No such Python environment: " + env);
				File lib = JepManager.findJepLibrary(home);
				if (lib == null)
					throw new IllegalArgumentException("No jep found in " + home + " (install it there with: pip install jep)");
				JepManager.savePythonHome(home.getPath());
				System.out.println("Saved Python environment: " + home);
				System.out.println("jep: " + lib);
			}
			show();
			return 0;
		}

		static void show() {
			String home = JepManager.getPythonHome();
			if (home == null) {
				System.out.println("Python environment in use: none (GNN models need one)");
				return;
			}
			System.out.println("Python environment in use: " + home + " (" + JepManager.getPythonHomeSource() + ")");
			String saved = JepManager.getSavedPythonHome();
			if (saved != null && !saved.equals(home))
				System.out.println("Saved setting " + saved + " is overridden by PYTHON_PRIMULA");
			if (JepManager.findJepLibrary(new File(home)) == null)
				System.out.println("Warning: no jep found in " + home);
		}
	}

	@Command(name = "heap", mixinStandardHelpOptions = true,
			description = {"Maximum Java heap (-Xmx) for the CLI and the GUI (same setting as Options > Memory settings in the GUI).",
					"Without arguments: show the heap in use and where it comes from."})
	static class ConfigHeap implements Callable<Integer> {
		@Parameters(arity = "0..1", paramLabel = "SIZE", description = "Size to save in GB, e.g. 8, or with unit: 8GB, 4096MB; used from the next run")
		String size;

		@Option(names = "--unset", description = "Remove the saved size (back to the Java default)")
		boolean unset;

		@Override
		public Integer call() {
			if (unset && size != null)
				throw new IllegalArgumentException("Give either a size or --unset");
			if (unset) {
				HeapSetting.save(null);
				System.out.println("Removed the saved heap size; used from the next run.");
			}
			else if (size != null) {
				HeapSetting.save(HeapSetting.normalize(size));
				System.out.println("Saved maximum heap: " + HeapSetting.display(HeapSetting.getSaved()) + "; used from the next run.");
				return 0;
			}
			show();
			return 0;
		}

		static void show() {
			System.out.println("Maximum heap in use: " + HeapSetting.currentMax() + " (" + heapSource() + ")");
			String saved = HeapSetting.getSaved();
			String configured = HeapSetting.getConfigured();
			if (saved != null && !saved.equals(configured))
				System.out.println("Saved setting " + saved + " is overridden by PRIMULA_HEAP");
			else if (configured != null && HeapSetting.jvmXmx() != null && HeapSetting.applied() == null)
				System.out.println("Configured " + configured + " (" + HeapSetting.getConfiguredSource() + ") is overridden by -Xmx");
		}

		static String heapSource() {
			if (HeapSetting.applied() != null)
				return "-Xmx" + HeapSetting.applied() + ", " + HeapSetting.appliedFrom();
			if (HeapSetting.jvmXmx() != null)
				return "-Xmx" + HeapSetting.jvmXmx() + " given to java";
			return "Java default";
		}
	}

	/** primula version, also printed by primula --version */
	@Command(name = "samiam", mixinStandardHelpOptions = true,
			description = {"SamIam folder (with samiam.jar and inflib.jar), for bn --samiam.",
					"Without arguments: show the folder in use and where it comes from."})
	static class ConfigSamiam implements Callable<Integer> {
		@Parameters(arity = "0..1", paramLabel = "FOLDER", description = "SamIam folder or its samiam.jar, to check and save")
		String folder;

		@Option(names = "--unset", description = "Remove the saved folder")
		boolean unset;

		@Override
		public Integer call() {
			if (unset && folder != null)
				throw new IllegalArgumentException("Give either a folder or --unset");
			if (unset) {
				SamiamLauncher.save(null);
				System.out.println("Removed the saved SamIam folder.");
			}
			else if (folder != null) {
				String problem = SamiamLauncher.problem(SamiamLauncher.normalize(folder));
				if (problem != null)
					throw new IllegalArgumentException(problem);
				SamiamLauncher.save(folder);
				System.out.println("Saved SamIam folder: " + SamiamLauncher.getSaved());
			}
			show();
			return 0;
		}

		static void show() {
			String[] home = SamiamLauncher.getHome();
			if (home == null) {
				System.out.println("SamIam folder in use: none (bn --samiam needs one)");
				return;
			}
			System.out.println("SamIam folder in use: " + home[0] + " (" + home[1] + ")");
			String problem = SamiamLauncher.problem(new File(home[0]));
			if (problem != null)
				System.out.println("Warning: " + problem);
		}
	}

	@Command(name = "version", description = "Show the PRIMULA, jep and Java versions.")
	static class Version implements Callable<Integer>, CommandLine.IVersionProvider {
		@Override
		public String[] getVersion() {
			List<String> lines = new ArrayList<>();
			lines.add("Primula-3");
			String home = JepManager.getPythonHome();
			if (home != null) {
				String jep = JepManager.getJepVersion(new File(home));
				lines.add("jep: " + (jep == null ? "not installed" : jep) + " (Python environment " + home + ")");
			}
			lines.add("Java: " + System.getProperty("java.version") + " (" + System.getProperty("java.vendor") + ")");
			lines.add("Max heap: " + HeapSetting.currentMax() + " (" + ConfigHeap.heapSource() + ")");
			return lines.toArray(new String[0]);
		}

		@Override
		public Integer call() {
			for (String line : getVersion())
				System.out.println(line);
			return 0;
		}
	}

	/** Listed for --help only: main opens the GUI itself, so that the JVM is not exited */
	@Command(name = "gui", description = "Open the PRIMULA GUI (also the default without arguments).")
	static class Gui implements Callable<Integer> {
		@Override
		public Integer call() throws Exception {
			PrimulaGUI.main(new String[0]);
			return 0;
		}
	}
}
