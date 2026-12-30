package org.gorpipe.gornew;

import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.Schema;
import org.junit.Test;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;

import static org.gorpipe.gornew.JoinTest.run;
import static org.gorpipe.gornew.JoinTest.schema;
import static org.gorpipe.gornew.JoinTest.src;
import static org.junit.Assert.assertEquals;

/**
 * JOIN of positions, segments and variants ({@code SegJoin}), as old gorpipe answers it: the
 * comparison with old gorpipe itself is in {@code NativeVsOldCommandTest}.
 */
public class SegJoinTest {

    private static ExecutionContext ctx(Map<String, DataSource> files) {
        return new ExecutionContext() {
            public Path projectRoot() { return Paths.get("."); }
            public int parallelism() { return 1; }
            public String queryId() { return "t"; }
            public DataSource open(String path) { return files.get(path); }
        };
    }

    private static final Schema SNPS = schema("Ref", "Gene");
    private static final Schema SEGS = schema("Stop", "Name");

    /** A segment covers the bases after its position up to its stop: (Pos, Stop]. */
    private static ExecutionContext covering() {
        return ctx(Map.of(
                "L", src(SNPS, new String[][] {
                        {"chr1", "95", "A", "g1"}, {"chr1", "100", "A", "g1"}, {"chr1", "101", "GTT", "g2"},
                        {"chr1", "150", "A", "g1"}, {"chr1", "151", "A", "g2"}, {"chr1", "160", "A", "g1"}}),
                "R", src(SEGS, new String[][] {{"chr1", "100", "150", "s1"}})));
    }

    @Test
    public void aPositionJoinsTheSegmentsCoveringIt() {
        assertEquals(List.of(
                        "chr1\t101\tGTT\tg2\t0\t100\t150\ts1",
                        "chr1\t150\tA\tg1\t0\t100\t150\ts1"),
                run(covering(), "gor L | join -snpseg R"));
    }

    @Test
    public void withFuzzTheDistanceIsSignedAsOldGorpipeHasIt() {
        assertEquals(List.of(
                        "chr1\t95\tA\tg1\t6\t100\t150\ts1",
                        "chr1\t100\tA\tg1\t1\t100\t150\ts1",
                        "chr1\t101\tGTT\tg2\t0\t100\t150\ts1",
                        "chr1\t150\tA\tg1\t0\t100\t150\ts1",
                        "chr1\t151\tA\tg2\t-1\t100\t150\ts1",
                        "chr1\t160\tA\tg1\t-10\t100\t150\ts1"),
                run(covering(), "gor L | join -snpseg -f 10 R"));
    }

    @Test
    public void theModesAnswerPerLeftRow() {
        ExecutionContext c = covering();
        assertEquals(List.of("chr1\t101\tGTT\tg2", "chr1\t150\tA\tg1"), run(c, "gor L | join -i -snpseg R"));
        assertEquals(List.of("chr1\t95\tA\tg1", "chr1\t100\tA\tg1", "chr1\t151\tA\tg2", "chr1\t160\tA\tg1"),
                run(c, "gor L | join -n -snpseg R"));
        assertEquals(List.of("chr1\t95\tA\tg1\t0", "chr1\t100\tA\tg1\t0", "chr1\t101\tGTT\tg2\t1",
                        "chr1\t150\tA\tg1\t1", "chr1\t151\tA\tg2\t0", "chr1\t160\tA\tg1\t0"),
                run(c, "gor L | join -ic -snpseg R"));
        assertEquals("chr1\t100\tA\tg1\tNA\tNA\tNA\tNA",
                run(c, "gor L | join -l -e NA -snpseg R").get(1));
        assertEquals(List.of("chr1\t101\tGTT\tg2\ts1", "chr1\t150\tA\tg1\ts1"),
                run(c, "gor L | join -r -snpseg R"));
    }

    @Test
    public void aVariantCoversItsRef() {
        // GTT at 101 covers 101-103; with -varseg the one at 100 covers 100 alone and does not.
        ExecutionContext c = ctx(Map.of(
                "L", src(SNPS, new String[][] {{"chr1", "100", "A", "g1"}, {"chr1", "148", "GTTA", "g1"}}),
                "R", src(SEGS, new String[][] {{"chr1", "150", "160", "s1"}})));
        assertEquals(List.of("chr1\t148\tGTTA\tg1\t0\t150\t160\ts1"), run(c, "gor L | join -varseg R"));
        assertEquals(List.of(), run(c, "gor L | join -snpseg R"));
    }

    @Test
    public void withXlAndXrOnlyRowsSharingTheTextJoin() {
        ExecutionContext c = ctx(Map.of(
                "L", src(SNPS, new String[][] {{"chr1", "120", "A", "g1"}, {"chr1", "130", "A", "G2"}}),
                "R", src(schema("Stop", "Gene"), new String[][] {
                        {"chr1", "100", "150", "g2"}, {"chr1", "110", "140", "g1"}})));
        assertEquals(List.of("chr1\t120\tA\tg1\t0\t110\t140\tg1"),
                run(c, "gor L | join -snpseg -xl Gene -xr Gene R"));
        assertEquals(List.of("chr1\t120\tA\tg1\t0\t110\t140\tg1", "chr1\t130\tA\tG2\t0\t100\t150\tg2"),
                run(c, "gor L | join -snpseg -xcis -xl Gene -xr Gene R"));
    }

    /**
     * Old gorpipe reads the right side from -maxseg before a left row on, so a longer segment
     * that starts before that is not joined; without -maxseg, a segment file is read so that none
     * is missed.
     */
    @Test
    public void aSegmentLongerThanMaxsegIsMissedAsOldGorpipeMissesIt() {
        ExecutionContext c = ctx(Map.of(
                "L", src(SNPS, new String[][] {{"chr1", "4000", "A", "g1"}}),
                "R", src(SEGS, new String[][] {{"chr1", "10", "5000", "long"}, {"chr1", "3950", "4050", "short"}})));
        assertEquals(List.of("chr1\t4000\tA\tg1\t0\t3950\t4050\tshort"),
                run(c, "gor L | join -snpseg -maxseg 100 R"));
        assertEquals(2, run(c, "gor L | join -snpseg R").size());
    }

    @Test
    public void segmentsJoinSegmentsAndPositions() {
        ExecutionContext c = ctx(Map.of(
                "L", src(SEGS, new String[][] {{"chr1", "100", "200", "a"}}),
                "R", src(SEGS, new String[][] {{"chr1", "200", "300", "b"}, {"chr1", "199", "250", "c"}}),
                "P", src(SNPS, new String[][] {{"chr1", "100", "A", "x"}, {"chr1", "200", "A", "y"}})));
        // (100,200] and (200,300] do not meet; (199,250] does.
        assertEquals(List.of("chr1\t100\t200\ta\t0\t199\t250\tc"), run(c, "gor L | join -segseg R"));
        assertEquals(List.of("chr1\t100\t200\ta\t0\t200\tA\ty"), run(c, "gor L | join -segsnp P"));
    }

    @Test
    public void theDistanceIsOldGorpipes() {
        assertEquals(0, org.gorpipe.gornew.physical.SegJoinExec.distance(99, 100, 99, 150));
        assertEquals(6, org.gorpipe.gornew.physical.SegJoinExec.distance(94, 95, 100, 150));
        assertEquals(-10, org.gorpipe.gornew.physical.SegJoinExec.distance(159, 160, 100, 150));
    }
}
