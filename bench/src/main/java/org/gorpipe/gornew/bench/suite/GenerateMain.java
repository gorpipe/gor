package org.gorpipe.gornew.bench.suite;

import java.nio.file.Path;
import java.util.List;

/** {@code ./gradlew :bench:generate} — builds the datasets the corpus asks for. */
public final class GenerateMain {

    private GenerateMain() {}

    public static void main(String[] args) {
        BenchConfig config = BenchConfig.fromProperties();
        List<BenchCase> cases = CaseLoader.load(config.casesDir());
        List<Path> files = new DatasetGenerator(config.dataDir(), config.rows())
                .generate(DatasetGenerator.SHAPES, DatasetGenerator.FORMATS);
        System.out.println("cases: " + cases.size());
        System.out.println("rows per dataset: " + config.rows());
        for (Path f : files) {
            System.out.println("  " + f.getFileName() + "  " + megabytes(f));
        }
    }

    private static String megabytes(Path f) {
        try {
            return String.format("%.1f MB", java.nio.file.Files.size(f) / 1048576.0);
        } catch (java.io.IOException e) {
            return "?";
        }
    }
}
