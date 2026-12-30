package org.gorpipe.gornew.bench.suite;

import java.util.List;

/**
 * {@code ./gradlew :bench:accept} — re-records the committed baselines.
 *
 * Meant to be run deliberately and committed with the change that moved the numbers, so the
 * before/after is in the pull request where it can be reviewed.
 */
public final class AcceptMain {

    private AcceptMain() {}

    public static void main(String[] args) {
        BenchConfig config = BenchConfig.fromProperties();
        List<BenchCase> cases = config.select(CaseLoader.load(config.casesDir()));
        List<BenchRunner.Measurement> measurements = new BenchRunner(config).run(cases);
        System.out.print(config.matrixView()
                ? BenchRunner.formatMatrix(measurements)
                : BenchRunner.format(measurements));
        Baselines.write(config.baselineDir(), config.rows(), measurements);
        System.out.println();
        System.out.println("recorded " + measurements.size() + " variants at "
                + config.rows() + " rows into " + config.baselineDir());
    }
}
