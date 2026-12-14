package org.gorpipe.compat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Runs the whole corpus against the engine the system properties select, many
 * cases at a time, and reports every case whose outcome differs from what the
 * corpus expects: a spec case's expectation, or a baseline case's committed
 * output.
 *
 * For an external engine this is the acceptance run. JUnit would run the same
 * checks one case at a time, which with one process per case is slow. A
 * difference the engine is known to have is listed, with a reason, in
 * inventory/engine-exceptions/<name>.txt; the run fails on any other.
 */
public final class EngineRun {

    private EngineRun() {
    }

    /** A case's failure under the selected engine, or null when it holds. */
    static String check(CompatCase c) {
        if (c.isSpec() || (CaseRunner.specProfile() && c.correct != null)) {
            try {
                CaseRunner.assertSpec(c);
                return null;
            } catch (AssertionError e) {
                return e.getMessage();
            }
        }
        String committed = BaselineStore.load(c);
        if (committed == null) {
            return "[" + c.id + "] has no committed baseline";
        }
        CompatResult result = CaseRunner.run(c);
        String actual = BaselineStore.render(result);
        String expected = CommandEngine.inEngineForm(committed, result);
        if (OutputComparison.equal(actual, expected, OutputComparison.tolerance())) {
            return null;
        }
        if (result.failed() && expected.startsWith("ERROR: ") && CommandEngine.decoratesErrors()
                && CommandEngine.errorMatches(expected.substring("ERROR: ".length()), result.errorMessage)) {
            return null;
        }
        return "[" + c.id + "] (baseline) differs\n  query: " + c.query
                + "\n--- committed ---\n" + expected.replace("\t", "<TAB>")
                + "--- now ---\n" + actual.replace("\t", "<TAB>");
    }

    static Map<String, String> readExceptions(Path file) throws IOException {
        Map<String, String> out = new TreeMap<>();
        if (!Files.exists(file)) {
            return out;
        }
        for (String line : Files.readAllLines(file)) {
            String l = line.strip();
            if (l.isEmpty() || l.startsWith("#")) {
                continue;
            }
            String[] parts = l.split("\\s+", 2);
            out.put(parts[0], parts.length > 1 ? parts[1] : "");
        }
        return out;
    }

    /** Usage: EngineRun [name] [threads] [id-substring]. */
    public static void main(String[] args) throws Exception {
        String name = args.length > 0 ? args[0] : System.getProperty("compat.engine.dialect", "inprocess");
        int threads = args.length > 1 ? Integer.parseInt(args[1]) : 8;
        String filter = args.length > 2 ? args[2] : "";

        List<CompatCase> cases = new ArrayList<>();
        for (CompatCase c : CaseLoader.loadAll()) {
            if (c.id.contains(filter)) {
                cases.add(c);
            }
        }
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        Map<String, Future<String>> futures = new TreeMap<>();
        for (CompatCase c : cases) {
            futures.put(c.id, pool.submit(() -> check(c)));
        }
        Map<String, String> failures = new TreeMap<>();
        for (Map.Entry<String, Future<String>> e : futures.entrySet()) {
            String f = e.getValue().get();
            if (f != null) {
                failures.put(e.getKey(), f);
            }
        }
        pool.shutdown();

        Path exceptionsFile = CaseLoader.moduleRoot().resolve("inventory/engine-exceptions/" + name + ".txt");
        Map<String, String> known = readExceptions(exceptionsFile);
        List<String> unexplained = new ArrayList<>();
        List<String> stale = new ArrayList<>();
        for (String id : failures.keySet()) {
            if (!known.containsKey(id)) {
                unexplained.add(id);
            }
        }
        for (String id : known.keySet()) {
            if (futures.containsKey(id) && !failures.containsKey(id)) {
                stale.add(id);
            }
        }
        Collections.sort(unexplained);

        StringBuilder report = new StringBuilder();
        report.append(String.format("Engine %s: ran %d cases, %d differ, %d listed in %s, %d unexplained.%n",
                name, cases.size(), failures.size(), failures.size() - unexplained.size(),
                exceptionsFile.getFileName(), unexplained.size()));
        if (!stale.isEmpty()) {
            report.append("Listed but now passing (remove them): ").append(stale).append('\n');
        }
        for (String id : unexplained) {
            report.append("\n").append(failures.get(id)).append('\n');
        }
        Path out = Paths.get("build/reports/engine-run-" + name + ".txt");
        Files.createDirectories(out.toAbsolutePath().getParent());
        Files.writeString(out, report.toString());
        System.out.println(report.toString().split("\n", 2)[0]);
        if (!stale.isEmpty()) {
            System.out.println("Listed but now passing: " + stale.size());
        }
        System.out.println("Report: " + out.toAbsolutePath());
        System.exit(unexplained.isEmpty() ? 0 : 1);
    }
}
