package RBNcli;

import java.io.File;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;

/**
 * Maximum Java heap for PRIMULA (the -Xmx JVM option), from the first of:
 * -Xmx given to java directly, --heap on the command line, the PRIMULA_HEAP
 * environment variable, the saved setting (CLI: config heap, GUI: Options >
 * Memory settings).
 *
 * The heap of a running JVM cannot be changed, so when a size is set main
 * starts PRIMULA again in a new JVM with -Xmx and waits for it.
 */
public class HeapSetting {

	private static final String SAVED_KEY = "maxHeap";
	/* set in the restarted JVM, so that it does not restart again */
	private static final String APPLIED_ENV = "PRIMULA_HEAP_APPLIED";
	private static final String APPLIED_FROM_ENV = "PRIMULA_HEAP_FROM";

	private static java.util.prefs.Preferences savedSettings() {
		return java.util.prefs.Preferences.userNodeForPackage(HeapSetting.class);
	}

	/**
	 * A size in gigabytes or megabytes as -Xmx value: "8", "8g", "8gb", "8 GB" -> "8g",
	 * "4096m", "4096 MB" -> "4096m". A number without unit is in GB.
	 */
	public static String normalize(String size) {
		String s = size.trim().toLowerCase().replaceAll("\\s+", "");
		java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d+)(g|gb|m|mb)?").matcher(s);
		if (!m.matches() || Long.parseLong(m.group(1)) == 0)
			throw new IllegalArgumentException("Not a heap size: " + size + " (a number of GB, e.g. 8, or MB with unit, e.g. 4096MB)");
		return m.group(1) + (m.group(2) != null && m.group(2).startsWith("m") ? "m" : "g");
	}

	/** A saved -Xmx value for people, e.g. "8g" -> "8 GB" */
	public static String display(String xmx) {
		return xmx.substring(0, xmx.length() - 1) + (xmx.endsWith("m") ? " MB" : " GB");
	}

	/** The RAM of this computer in GB, or -1 if unknown */
	public static double physicalMemoryGB() {
		if (ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os)
			return os.getTotalMemorySize() / (1024.0 * 1024 * 1024);
		return -1;
	}

	public static String getSaved() {
		try {
			return savedSettings().get(SAVED_KEY, null);
		} catch (SecurityException | IllegalStateException e) {
			return null;
		}
	}

	/** Saves the size for later runs (CLI and GUI); null removes the saved setting */
	public static void save(String size) {
		try {
			if (size == null || size.isEmpty())
				savedSettings().remove(SAVED_KEY);
			else
				savedSettings().put(SAVED_KEY, normalize(size));
			savedSettings().flush();
		} catch (java.util.prefs.BackingStoreException | SecurityException e) {
			System.err.println("Could not save the heap setting: " + e.getMessage());
		}
	}

	/** The -Xmx option java was started with, or null */
	public static String jvmXmx() {
		String xmx = null;
		for (String arg : ManagementFactory.getRuntimeMXBean().getInputArguments())
			if (arg.startsWith("-Xmx"))
				xmx = arg.substring(4);
		return xmx;
	}

	/** The size requested by PRIMULA_HEAP or the saved setting, ignoring -Xmx */
	public static String getConfigured() {
		String env = System.getenv("PRIMULA_HEAP");
		if (env != null && !env.isEmpty())
			return normalize(env);
		return getSaved();
	}

	/** Where the configured size comes from, for messages */
	public static String getConfiguredSource() {
		String env = System.getenv("PRIMULA_HEAP");
		if (env != null && !env.isEmpty())
			return "PRIMULA_HEAP environment variable";
		return getSaved() != null ? "saved setting" : "not set";
	}

	/** The maximum heap of this JVM, e.g. "7.8 GB" */
	public static String currentMax() {
		long bytes = Runtime.getRuntime().maxMemory();
		if (bytes == Long.MAX_VALUE)
			return "unlimited";
		return String.format(java.util.Locale.ROOT, "%.1f GB", bytes / (1024.0 * 1024 * 1024));
	}

	/**
	 * Removes --heap SIZE / --heap=SIZE from args. If a size is requested and
	 * this JVM was not started with it, runs PRIMULA in a new JVM with -Xmx and
	 * returns its exit code; otherwise returns null and main goes on with the
	 * returned args in remaining[0].
	 */
	public static Integer relaunchIfNeeded(String[] args, String[][] remaining) throws Exception {
		List<String> rest = new ArrayList<>();
		String heap = null;
		for (int i = 0; i < args.length; i++) {
			if (args[i].equals("--heap")) {
				if (i + 1 == args.length)
					throw new IllegalArgumentException("--heap needs a size in GB (e.g. 8)");
				heap = normalize(args[++i]);
			}
			else if (args[i].startsWith("--heap="))
				heap = normalize(args[i].substring(7));
			else
				rest.add(args[i]);
		}
		remaining[0] = rest.toArray(new String[0]);

		if (System.getenv(APPLIED_ENV) != null || jvmXmx() != null)
			return null; // already restarted, or -Xmx given to java: that wins
		String from = "--heap";
		if (heap == null) {
			heap = getConfigured();
			from = getConfiguredSource();
		}
		if (heap == null)
			return null;

		List<String> cmd = new ArrayList<>();
		cmd.add(System.getProperty("java.home") + File.separator + "bin" + File.separator + "java");
		cmd.addAll(ManagementFactory.getRuntimeMXBean().getInputArguments());
		cmd.add("-Xmx" + heap);
		cmd.add("-cp");
		cmd.add(System.getProperty("java.class.path"));
		cmd.add(PrimulaCLI.class.getName());
		cmd.addAll(rest);
		ProcessBuilder pb = new ProcessBuilder(cmd).inheritIO();
		pb.environment().put(APPLIED_ENV, heap);
		pb.environment().put(APPLIED_FROM_ENV, from);
		Process child = pb.start();
		// e.g. the terminal is closed: do not leave the restarted PRIMULA running
		Thread stop = new Thread(child::destroy);
		Runtime.getRuntime().addShutdownHook(stop);
		int code = child.waitFor();
		Runtime.getRuntime().removeShutdownHook(stop);
		return code;
	}

	/** Where the size applied by relaunchIfNeeded comes from */
	public static String appliedFrom() {
		return System.getenv(APPLIED_FROM_ENV);
	}

	/** The size this JVM was started with by relaunchIfNeeded, or null */
	public static String applied() {
		return System.getenv(APPLIED_ENV);
	}
}
