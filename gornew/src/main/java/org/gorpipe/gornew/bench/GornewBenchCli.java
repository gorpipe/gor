package org.gorpipe.gornew.bench;

import org.gorpipe.gornew.api.RowModels;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;

/**
 * Compares row models on a query: {@code gornew-bench --models heap,arrow "gor x.gor | ..."}.
 *
 * Reports median and minimum wall time, heap bytes allocated per run, and Arrow's off-heap
 * high-water mark, after checking that every model produced the same rows.
 */
@Command(name = "gornew-bench", mixinStandardHelpOptions = true, version = "0.1",
        description = "Run a GOR query under several row models and compare time and allocations.")
public final class GornewBenchCli implements Callable<Integer> {

    @Parameters(index = "0", description = "The GOR query to benchmark")
    private String query;

    @Option(names = {"--project", "-p"}, description = "Project root directory (defaults to CWD)")
    private Path projectRoot;

    @Option(names = "--models", split = ",",
            description = "Row models to compare, in order (default: every registered model)")
    private List<String> models = new ArrayList<>();

    @Option(names = "--iterations", description = "Measured runs per model (default 5)")
    private int iterations = 5;

    @Option(names = "--warmup", description = "Unmeasured runs per model before measuring (default 2)")
    private int warmup = 2;

    @Option(names = "--parallelism",
            description = "Executor size for the query (default 1). Allocation is summed over the "
                    + "query's pool threads, so this no longer has to be 1.")
    private int parallelism = 1;

    @Option(names = "--output",
            description = "Directory each model writes its text output to, one file a model, kept "
                    + "for inspection (default: a temporary directory)")
    private Path outputDir;

    @Override
    public Integer call() {
        Path root = projectRoot != null ? projectRoot : Paths.get(".").toAbsolutePath().normalize();
        List<String> chosen = models.isEmpty() ? RowModels.names() : models;
        for (String m : chosen) {
            if (!RowModels.has(m)) {
                System.err.println("Unknown row model '" + m + "'; available: " + RowModels.names());
                return 2;
            }
        }
        if (parallelism < 1) {
            System.err.println("--parallelism must be at least 1");
            return 2;
        }
        if (iterations < 1 || warmup < 0) {
            System.err.println("--iterations must be at least 1 and --warmup cannot be negative");
            return 2;
        }

        var bench = new RowModelBenchmark(root, warmup, iterations, parallelism, outputDir);
        try {
            var results = bench.run(query, chosen);
            System.out.print(RowModelBenchmark.format(query, results));
            return 0;
        } catch (IllegalStateException disagreement) {
            // Models producing different rows is a correctness bug, not a slow benchmark.
            System.err.println(disagreement.getMessage());
            return 1;
        }
    }

    public static void main(String[] args) {
        System.exit(new CommandLine(new GornewBenchCli()).execute(args));
    }
}
