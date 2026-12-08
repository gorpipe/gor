package org.gorpipe.gornew;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.planner.QueryPlanner;
import org.gorpipe.gornew.sources.GorFileDataSource;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * A GOR file's first two columns are its chromosome and position whatever its header calls
 * them, as old gorpipe reads it: a file headed {@code chr start end Name} groups, merges and
 * joins as one headed {@code Chrom Pos ...} does. Only a TSV file needs the names to be in
 * genomic order.
 */
public class GorColumnNamesTest {

    private Path dir;

    @Before
    public void setUp() throws Exception {
        dir = Files.createTempDirectory("gor-column-names");
        Files.writeString(dir.resolve("seg.gor"),
                "#chr\tstart\tend\tName\nchr1\t100\t200\tA\nchr1\t150\t400\tB\nchr2\t50\t60\tC\n");
        Files.writeString(dir.resolve("snp.gor"),
                "CHROM\tposition\trsid\nchr1\t120\trs1\nchr1\t300\trs2\nchr2\t55\trs3\nchr3\t1\trs4\n");
        Files.writeString(dir.resolve("snp.tsv"), "CHROM\tposition\trsid\nchr1\t120\trs1\n");
    }

    @After
    public void tearDown() throws Exception {
        try (var files = Files.list(dir)) {
            for (Path p : files.toList()) Files.delete(p);
        }
        Files.delete(dir);
    }

    @Test
    public void aGorFilesFirstTwoColumnsAreChromosomeAndPositionWhateverTheirNames() {
        var seg = new GorFileDataSource(dir.resolve("seg.gor")).schema();
        assertTrue(seg.genomicOrdered());
        assertEquals("start", seg.field(1).name());
        assertEquals(DataType.INT, seg.field(1).type());
        // Kept first, they stay so through a projection.
        assertTrue(seg.project(new int[]{0, 1, 3}).genomicOrdered());
        assertFalse(seg.project(new int[]{3, 0, 1}).genomicOrdered());
        // A TSV file is genomic only when its header says so.
        assertFalse(new GorFileDataSource(dir.resolve("snp.tsv")).schema().genomicOrdered());
    }

    @Test
    public void groupBinsOnThePositionColumn() {
        assertEquals(List.of("chr1\t100\t200\t1", "chr1\t200\t300\t1", "chr2\t0\t100\t1", "chr3\t0\t100\t1"),
                run("gor snp.gor | group 100 -count"));
    }

    @Test
    public void mergeLinesUpThePositionColumnsAndTheRestByName() {
        assertEquals(List.of(
                "chr1\t100\tA\t\tL",
                "chr1\t120\t\trs1\tR",
                "chr1\t150\tB\t\tL",
                "chr1\t300\t\trs2\tR",
                "chr2\t50\tC\t\tL",
                "chr2\t55\t\trs3\tR",
                "chr3\t1\t\trs4\tR"), run("gor seg.gor | select 1,2,4 | merge -s snp.gor"));
    }

    @Test
    public void segmentsJoinOnTheirStartAndEndColumns() {
        assertEquals(List.of(
                "chr1\t100\t200\tA\t0\t120\trs1",
                "chr1\t150\t400\tB\t0\t300\trs2",
                "chr2\t50\t60\tC\t0\t55\trs3"), run("gor seg.gor | join -segsnp snp.gor"));
    }

    private List<String> run(String query) {
        ExecutionContext ctx = new ExecutionContext() {
            public Path projectRoot() { return dir; }
            public int parallelism() { return 1; }
            public String queryId() { return "gor-column-names"; }
            public DataSource open(String path) { return new GorFileDataSource(dir.resolve(path)); }
        };
        var logical = new QueryParser(ctx).parse(query);
        PhysicalPlan physical = new QueryPlanner().plan(Optimizer.defaults().optimize(logical));
        List<String> out = new ArrayList<>();
        try (CloseableBatchIterator it = physical.execute(ctx)) {
            while (it.hasNext()) {
                try (RecordBatch b = it.next()) {
                    for (int r = 0; r < b.rowCount(); r++) {
                        StringBuilder sb = new StringBuilder();
                        for (int c = 0; c < b.schema().size(); c++) {
                            if (c > 0) sb.append('\t');
                            if (!b.column(c).isNull(r)) sb.append(b.column(c).getString(r));
                        }
                        out.add(sb.toString());
                    }
                }
            }
        }
        return out;
    }
}
