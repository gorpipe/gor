package org.gorpipe.compat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Runs every case in the corpus and reports queries that end in an internal crash
 * rather than an error the engine words for the user: a NullPointerException, an
 * index out of bounds, a Scala MatchError, "head of empty list" and the like.
 *
 * This is the nightly lane's assertion. The mutation and grammar-fuzz generators
 * produce hundreds of new queries a night whose outputs nobody can vouch for, so
 * comparing them with anything is meaningless; but no query a user can type
 * should crash the engine. Crashes already known are listed, by signature, in
 * inventory/known-crashes.txt, so the scan fails only on a new kind of crash.
 */
public final class CrashScan {

    /** Exception types and texts that mean the engine failed rather than refused. */
    private static final Pattern INTERNAL = Pattern.compile(
            "NullPointerException|IndexOutOfBoundsException|ClassCastException"
                    + "|scala\\.MatchError|head of empty list|NoSuchElementException"
                    + "|ArithmeticException|NegativeArraySizeException|StackOverflowError"
                    + "|ConcurrentModificationException|UnsupportedOperationException");

    static final String KNOWN_FILE = "inventory/known-crashes.txt";

    private CrashScan() {
    }

    public static boolean isInternalCrash(String errorMessage) {
        if (errorMessage == null) {
            return false;
        }
        // An exception thrown without a message reaches the user as the bare text
        // "null", on a line of its own.
        for (String line : errorMessage.split("\n")) {
            if (line.strip().equals("null")) {
                return true;
            }
        }
        return INTERNAL.matcher(errorMessage).find();
    }

    /**
     * The first line of the message with numbers, quoted values and project paths
     * normalised, so the same defect hit by different inputs is one signature.
     */
    public static String signature(String errorMessage) {
        String first = errorMessage.strip().split("\n", 2)[0];
        return first.replaceAll("\\$\\{ROOT}\\S*", "<path>")
                .replaceAll("\"[^\"]*\"", "\"…\"")
                .replaceAll("'[^']*'", "'…'")
                .replaceAll("\\d+", "N")
                .replaceAll("\\s+", " ")
                .strip();
    }

    /** The found signatures, with the cases that hit them, that are not yet known. */
    public static Map<String, List<String>> newCrashes(Map<String, List<String>> found,
                                                       Set<String> known) {
        Map<String, List<String>> fresh = new TreeMap<>();
        found.forEach((sig, ids) -> {
            if (!known.contains(sig)) {
                fresh.put(sig, ids);
            }
        });
        return fresh;
    }

    static Set<String> readKnown(Path file) throws IOException {
        Set<String> known = new LinkedHashSet<>();
        if (!Files.exists(file)) {
            return known;
        }
        for (String line : Files.readAllLines(file)) {
            String l = line.strip();
            if (!l.isEmpty() && !l.startsWith("#")) {
                known.add(l);
            }
        }
        return known;
    }

    /**
     * Usage: CrashScan [--record]. Runs the whole corpus. With --record, writes
     * every signature found to inventory/known-crashes.txt instead of failing.
     */
    public static void main(String[] args) throws IOException {
        boolean record = args.length > 0 && args[0].equals("--record");
        Map<String, List<String>> found = new TreeMap<>();
        List<CompatCase> cases = CaseLoader.loadAll();
        for (CompatCase c : cases) {
            CompatResult r;
            try {
                r = CaseRunner.run(c);
            } catch (RuntimeException e) {
                r = CompatResult.error(String.valueOf(e));
            }
            if (r.failed() && isInternalCrash(r.errorMessage)) {
                found.computeIfAbsent(signature(r.errorMessage), k -> new ArrayList<>()).add(c.id);
            }
        }
        Path knownFile = CaseLoader.moduleRoot().resolve(KNOWN_FILE);
        StringBuilder report = new StringBuilder();
        report.append(String.format("Ran %d cases; %d crash signature(s) found.%n", cases.size(), found.size()));
        found.forEach((sig, ids) -> report.append("  ").append(sig).append("\n      ")
                .append(String.join(", ", ids)).append('\n'));
        Path out = Paths.get("build/reports/crash-scan.txt");
        Files.createDirectories(out.toAbsolutePath().getParent());
        Files.writeString(out, report.toString());

        if (record) {
            StringBuilder sb = new StringBuilder();
            sb.append("# Crash signatures already known, one per line. CrashScan fails only on a\n")
              .append("# signature not listed here. Each is an engine defect: a query that should\n")
              .append("# get an error worded for the user crashes instead. Remove a line when its\n")
              .append("# defect is fixed. Written by CrashScan --record; the cases hitting each are\n")
              .append("# in build/reports/crash-scan.txt.\n");
            found.keySet().forEach(sig -> sb.append(sig).append('\n'));
            Files.writeString(knownFile, sb.toString());
            System.out.print(report);
            System.out.println("Recorded " + found.size() + " signature(s) in " + knownFile);
            return;
        }
        Map<String, List<String>> fresh = newCrashes(found, readKnown(knownFile));
        System.out.print(report);
        if (!fresh.isEmpty()) {
            System.out.println("\nNEW crash signature(s), not in " + KNOWN_FILE + ":");
            fresh.forEach((sig, ids) -> System.out.println("  " + sig + "\n      " + String.join(", ", ids)));
            System.exit(1);
        }
        System.out.println("No new crash signatures.");
    }
}
