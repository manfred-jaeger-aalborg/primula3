package PyManager;

import RBNpackage.CatGnn;
import jep.MainInterpreter;
import jep.SharedInterpreter;
import java.io.*;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

public class JepManager {
    // Thread-local to ensure each thread gets its own interpreter
    private static final ThreadLocal<SharedInterpreter> threadLocalInterpreter = new ThreadLocal<>();
    private static final AtomicBoolean shutdownHookAdded = new AtomicBoolean(false);

    /* Python environment set for this run (the folder containing bin/python), see getPythonHome */
    private static volatile String pythonHome = null;
    private static final AtomicBoolean jepInitialized = new AtomicBoolean(false);
    /* the environment jep was initialized with, null if it used java.library.path */
    private static volatile String initializedHome = null;

    /* Python environment saved by the GUI's GNN settings, per user and across runs */
    private static final String SAVED_HOME_KEY = "pythonHome";
    private static java.util.prefs.Preferences savedSettings() {
        return java.util.prefs.Preferences.userNodeForPackage(JepManager.class);
    }

    /**
     * The environment folder for a folder or a python executable, e.g.
     * ~/miniconda3/envs/torch/bin/python -> ~/miniconda3/envs/torch
     */
    public static File normalizePythonHome(String home) {
        File f = new File(home).getAbsoluteFile();
        if (f.isFile()) {
            f = f.getParentFile();
            if (f.getName().equals("bin") || f.getName().equals("Scripts"))
                f = f.getParentFile();
        }
        return f;
    }

    /**
     * Sets the Python environment used for GNN models in this run. Accepts the
     * environment folder (e.g. ~/miniconda3/envs/torch) or its python executable
     * (e.g. ~/miniconda3/envs/torch/bin/python). Has to be called before the
     * first interpreter is created, i.e. before an RBN with a GNN is loaded.
     */
    public static void setPythonHome(String home) {
        pythonHome = home == null || home.isEmpty() ? null : normalizePythonHome(home).getPath();
    }

    /**
     * The Python environment to use, from the first of: setPythonHome
     * (--python on the command line), the PYTHON_PRIMULA environment variable,
     * the setting saved in the GUI. Null if none is set.
     */
    public static String getPythonHome() {
        if (pythonHome != null)
            return pythonHome;
        String env = System.getenv("PYTHON_PRIMULA");
        if (env != null && !env.isEmpty())
            return env;
        return getSavedPythonHome();
    }

    /** Where getPythonHome comes from, for messages */
    public static String getPythonHomeSource() {
        if (pythonHome != null)
            return "set for this run";
        String env = System.getenv("PYTHON_PRIMULA");
        if (env != null && !env.isEmpty())
            return "PYTHON_PRIMULA environment variable";
        return getSavedPythonHome() != null ? "saved setting" : "not set";
    }

    public static String getSavedPythonHome() {
        try {
            return savedSettings().get(SAVED_HOME_KEY, null);
        } catch (SecurityException | IllegalStateException e) {
            return null;
        }
    }

    /** Saves the environment for later runs (CLI and GUI); null removes the saved setting */
    public static void savePythonHome(String home) {
        try {
            if (home == null || home.isEmpty())
                savedSettings().remove(SAVED_HOME_KEY);
            else
                savedSettings().put(SAVED_HOME_KEY, normalizePythonHome(home).getPath());
            savedSettings().flush();
        } catch (java.util.prefs.BackingStoreException | SecurityException e) {
            System.err.println("Could not save the Python environment setting: " + e.getMessage());
        }
    }

    /** Whether jep is already loaded: the environment cannot change anymore in this run */
    public static boolean isJepInitialized() {
        return jepInitialized.get();
    }

    /** The environment jep was loaded from, or null (not loaded yet, or loaded from java.library.path) */
    public static String getInitializedPythonHome() {
        return initializedHome;
    }

    /** The version of jep installed in a Python environment (from jep/version.py), or null if jep is not there */
    public static String getJepVersion(File env) {
        File lib = findJepLibrary(env);
        if (lib == null)
            return null;
        try {
            for (String line : java.nio.file.Files.readAllLines(new File(lib.getParentFile(), "version.py").toPath()))
                if (line.startsWith("__VERSION__"))
                    return line.substring(line.indexOf('=') + 1).trim().replaceAll("['\"]", "");
        } catch (IOException e) {
            // jep without version.py: version unknown
        }
        return "unknown";
    }

    /** Whether an RBN file calls PyTorch (COMPUTEWITHTORCH), ignoring % comments */
    public static boolean usesTorch(File rbnFile) throws IOException {
        try (BufferedReader in = new BufferedReader(new FileReader(rbnFile))) {
            String line;
            while ((line = in.readLine()) != null) {
                int comment = line.indexOf('%');
                if ((comment == -1 ? line : line.substring(0, comment)).contains("COMPUTEWITHTORCH"))
                    return true;
            }
        }
        return false;
    }

    /** The jep native library inside a Python environment, or null if jep is not installed there */
    public static File findJepLibrary(File env) {
        List<File> jepDirs = new ArrayList<>();
        // first the version bin/python points to (e.g. python -> python3.11), as an
        // environment can contain lib/ folders of other or older Python versions
        try {
            File python = new File(env, "bin/python");
            if (python.exists())
                jepDirs.add(new File(env, "lib/" + python.toPath().toRealPath().getFileName() + "/site-packages/jep"));
        } catch (IOException e) {
            // fall back to the lib/pythonX.Y folders below
        }
        File[] pyDirs = new File(env, "lib").listFiles(d -> d.isDirectory() && d.getName().matches("python\\d+\\.\\d+"));
        if (pyDirs != null) {
            // newest version first
            Arrays.sort(pyDirs, Comparator.comparing((File d) -> Integer.parseInt(d.getName().split("\\.")[1])).reversed());
            for (File d : pyDirs)
                jepDirs.add(new File(d, "site-packages/jep"));
        }
        jepDirs.add(new File(env, "Lib/site-packages/jep")); // Windows layout
        for (File dir : jepDirs) {
            File[] libs = dir.listFiles(f -> f.getName().startsWith("libjep.") || f.getName().equals("jep.dll"));
            if (libs != null && libs.length > 0)
                return libs[0];
        }
        return null;
    }

    /**
     * Points Jep to the native library of the configured Python environment.
     * Without one, Jep falls back to -Djava.library.path. Done once per JVM,
     * before the first interpreter is created.
     *
     * Jep tries to load its library only once per JVM: after a failed attempt
     * it cannot be pointed to another library anymore. So without a usable
     * library this throws before Jep is touched, and the environment can still
     * be set (e.g. in the GUI) and the RBN loaded again.
     */
    public static synchronized void initializeJep() {
        if (jepInitialized.get())
            return;
        String home = getPythonHome();
        if (home != null) {
            File lib = findJepLibrary(new File(home));
            if (lib == null)
                throw new IllegalStateException("No jep native library found in the Python environment " + home
                        + " (install it there with: pip install jep)");
            MainInterpreter.setJepLibraryPath(lib.getAbsolutePath());
            initializedHome = home;
            System.out.println("Jep initialized with library path: " + lib.getAbsolutePath());
        }
        else if (!jepOnLibraryPath())
            throw new IllegalStateException("No Python environment set for GNN models: set it in Options > GNN settings (GUI), "
                    + "with --python (command line) or the PYTHON_PRIMULA environment variable");
        jepInitialized.set(true);
    }

    /* whether -Djava.library.path contains the jep native library */
    private static boolean jepOnLibraryPath() {
        String path = System.getProperty("java.library.path", "");
        for (String dir : path.split(File.pathSeparator)) {
            if (dir.isEmpty())
                continue;
            for (String name : new String[]{System.mapLibraryName("jep"), "libjep.jnilib", "libjep.so", "jep.dll"})
                if (new File(dir, name).isFile())
                    return true;
        }
        return false;
    }

    public static SharedInterpreter getInterpreter(boolean baseImport) {
        SharedInterpreter interp = threadLocalInterpreter.get();
        if (interp == null) {
            initializeJep();
            interp = new SharedInterpreter();
            if (baseImport) {
                // Basic initialization for the interpreter
                interp.exec("""
                                import torch
                                import numpy as np
                                from torch_geometric.data import Data, HeteroData
                                from torch.autograd.functional import jacobian
                                import sys
                                """);
            }
            threadLocalInterpreter.set(interp);
            System.out.println("Interpreter created for thread: " + Thread.currentThread().getName());
        }
        return interp;
    }

    public static void closeInterpreter() {
        SharedInterpreter interp = threadLocalInterpreter.get();
        if (interp != null) {
            try {
                interp.exec("import gc; gc.collect()");
            } finally {
                interp.close();
                threadLocalInterpreter.remove();
                System.out.println("Interpreter closed for thread: " + Thread.currentThread().getName());
            }
        }
    }

    public static void addShutdownHook() {
        if (shutdownHookAdded.compareAndSet(false, true)) {
            Runtime.getRuntime().addShutdownHook(new Thread(JepManager::closeInterpreter));
        }
    }
}
