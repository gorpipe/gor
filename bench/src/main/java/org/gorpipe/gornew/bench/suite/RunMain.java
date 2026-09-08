package org.gorpipe.gornew.bench.suite;

import java.util.List;

/** {@code ./gradlew :bench:run} — measures every variant and prints the table. */
public final class RunMain {

    private RunMain() {}

    public static void main(String[] args) {
        BenchConfig config = BenchConfig.fromProperties();
        List<BenchCase> cases = config.select(CaseLoader.load(config.casesDir()));
        List<BenchRunner.Measurement> measurements = new BenchRunner(config).run(cases);
        System.out.println("rows " + config.rows()
                + ", warmup " + config.warmup() + ", iterations " + config.iterations());
        System.out.println();
        System.out.print(config.matrixView()
                ? BenchRunner.formatMatrix(measurements)
                : BenchRunner.format(measurements));
    }
}
