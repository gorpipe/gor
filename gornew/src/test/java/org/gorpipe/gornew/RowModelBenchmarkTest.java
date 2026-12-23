package org.gorpipe.gornew;

import org.gorpipe.gornew.bench.RowModelBenchmark;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * The benchmark harness itself. Timings are not asserted — only that it runs each model, agrees on
 * the rows, and reports the numbers it claims to.
 */
public class RowModelBenchmarkTest {

    private Path dir;

    @Before
    public void setUp() throws Exception {
        dir = Files.createTempDirectory("bench-");
        StringBuilder sb = new StringBuilder("#Chrom\tPos\tCat\tNum\n##types:S,I,S,I\n");
        for (int i = 1; i <= 3000; i++) {
            sb.append("chr1\t").append(i * 10).append('\t')
              .append((char) ('a' + (i % 3))).append('\t').append(i % 40).append('\n');
        }
        Files.writeString(dir.resolve("b.gor"), sb.toString());
    }

    @After
    public void tearDown() throws Exception {
        if (dir == null) return;
        try (var walk = Files.walk(dir)) {
            walk.sorted((a, b) -> b.getNameCount() - a.getNameCount()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (Exception ignored) {}
            });
        }
    }

    @Test
    public void reportsEveryModelAndAgreesOnRows() {
        var bench = new RowModelBenchmark(dir, 1, 2);
        List<RowModelBenchmark.Result> results =
                bench.run("gor b.gor | where Num > 10", List.of("heap", "arrow"));

        assertEquals(2, results.size());
        assertEquals("heap", results.get(0).model());
        assertEquals("arrow", results.get(1).model());

        // run() throws when the models disagree, so reaching here means they matched.
        assertEquals(results.get(0).rows(), results.get(1).rows());
        assertEquals(results.get(0).outputHash(), results.get(1).outputHash());
        assertTrue("expected some rows", results.get(0).rows() > 0);

        for (var r : results) {
            assertEquals(2, r.nanos().size());
            assertTrue("median should be positive", r.medianNanos() > 0);
            assertTrue("min should not exceed median", r.minNanos() <= r.medianNanos());
        }
    }

    @Test
    public void eachModelWritesItsTextOutputToItsOwnFile() throws Exception {
        Path out = dir.resolve("out");
        var bench = new RowModelBenchmark(dir, 0, 2, 1, out);
        var results = bench.run("gor b.gor | where Num > 10", List.of("heap", "line"));
        for (var r : results) {
            assertEquals(out.resolve(r.model() + ".txt"), r.output());
            List<String> lines = Files.readAllLines(r.output());
            assertEquals("Chrom\tPos\tCat\tNum", lines.get(0));
            assertEquals(r.rows(), lines.size() - 1);
        }
        assertEquals(Files.readString(results.get(0).output()), Files.readString(results.get(1).output()));
    }

    @Test
    public void arrowReportsAnOffHeapPeakAndHeapDoesNot() {
        var bench = new RowModelBenchmark(dir, 0, 1);
        // A text file's lines become Arrow vectors only for a column something reads as one: here
        // the column the filter compares as text.
        var results = bench.run("gor b.gor | where Cat = 'a'", List.of("heap", "arrow"));
        assertEquals(0, results.get(0).arrowPeakBytes());
        assertTrue("arrow should report an off-heap high-water mark",
                results.get(1).arrowPeakBytes() > 0);
    }

    @Test
    public void formatRendersARowPerModel() {
        var bench = new RowModelBenchmark(dir, 0, 1);
        var results = bench.run("gor b.gor | top 10", List.of("heap", "arrow"));
        String table = RowModelBenchmark.format("gor b.gor | top 10", results);
        assertTrue(table.contains("median ms"));
        assertTrue(table.contains("heap"));
        assertTrue(table.contains("arrow"));
        assertTrue(table.contains("rows:  10"));
    }

    @Test
    public void aggregatingQueriesAlsoAgree() {
        var bench = new RowModelBenchmark(dir, 0, 1);
        var results = bench.run("gor b.gor | group 1000 -gc Cat -ic Num -sum -max",
                List.of("heap", "arrow"));
        assertEquals(results.get(0).outputHash(), results.get(1).outputHash());
    }
}
