package org.gorpipe.gornew.bench.suite;

import java.util.List;

/**
 * {@code ./gradlew :bench:report} — measures and compares against the committed baselines.
 *
 * Exits non-zero on a regression so the task can gate a build. It runs the suite itself rather
 * than reading a file another task left behind, so what it compares is always current.
 */
public final class ReportMain {

    private ReportMain() {}

    public static void main(String[] args) {
        BenchConfig config = BenchConfig.fromProperties();
        List<BenchCase> cases = config.select(CaseLoader.load(config.casesDir()));
        List<BenchRunner.Measurement> measurements = new BenchRunner(config).run(cases);
        System.out.print(config.matrixView()
                ? BenchRunner.formatMatrix(measurements)
                : BenchRunner.format(measurements));
        System.out.println();

        List<BenchReport.Line> lines = BenchReport.compare(config, measurements);
        System.out.print(BenchReport.format(lines, config.baselineDir()));

        long baselineRows = cases.isEmpty() ? -1
                : Baselines.baselineRows(config.baselineDir(), cases.get(0).id());
        if (baselineRows > 0 && baselineRows != config.rows()) {
            System.out.println();
            System.out.println("NOTE: baselines were recorded at " + baselineRows
                    + " rows, this run used " + config.rows()
                    + " — the comparison is not meaningful.");
            return;
        }
        if (BenchReport.hasRegression(lines)) {
            System.out.println();
            System.out.println("Allocation regressed beyond "
                    + Math.round(config.tolerance() * 100) + "% and "
                    + Math.round(config.floorBytes() / 1048576.0) + " MB"
                    + (config.gateCpu() ? ", or CPU time beyond " + Math.round(config.cpuTolerance() * 100)
                            + "% and " + Math.round(config.cpuFloorMillis()) + " ms" : "")
                    + ". Either fix it, or run ./gradlew :bench:" + (config.timingTier() ? "acceptTiming" : "accept")
                    + " and commit the new numbers.");
            System.exit(1);
        }
    }
}
