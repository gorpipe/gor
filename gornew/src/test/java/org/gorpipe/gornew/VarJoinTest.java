package org.gorpipe.gornew;

import org.gorpipe.gornew.api.*;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.planner.QueryPlanner;
import org.gorpipe.gornew.sources.MemoryDataSource;
import org.junit.Test;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

/**
 * VARJOIN joins the same variant, as old gorpipe's does: not every right row near the left one,
 * but those whose alleles make the same sequence — written the same way, or a deletion written
 * from one base earlier — and its options choose what goes out. These run natively, without old
 * gorpipe; gornew-adapters-scala compares them with old gorpipe itself.
 */
public class VarJoinTest {

    private static final Schema LEFT = Schema.ordered(List.of(
            new Field("Chrom", DataType.STRING), new Field("Pos", DataType.INT),
            new Field("Ref", DataType.STRING), new Field("Alt", DataType.STRING),
            new Field("L", DataType.STRING)));
    private static final Schema RIGHT = Schema.ordered(List.of(
            new Field("Chrom", DataType.STRING), new Field("Pos", DataType.INT),
            new Field("Ref", DataType.STRING), new Field("Alt", DataType.STRING),
            new Field("R", DataType.STRING)));

    private static MemoryDataSource leftSrc() {
        return source(LEFT, new String[][]{
                {"chr1", "100", "A", "C", "same"},
                {"chr1", "200", "A", "G", "diffalt"},
                {"chr1", "302", "C", "T", "insideIns"},
                {"chr1", "600", "AT", "A", "delShifted"},
                {"chr1", "700", "c", "t", "lowerCase"}});
    }

    private static MemoryDataSource rightSrc() {
        return source(RIGHT, new String[][]{
                {"chr1", "100", "A", "C", "r_same"},
                {"chr1", "200", "A", "T", "r_diffalt"},
                {"chr1", "300", "A", "ACGTA", "r_ins"},
                {"chr1", "599", "GAT", "GA", "r_delShifted"},
                {"chr1", "700", "C", "T", "r_lowerCase"}});
    }

    @Test
    public void joinsTheSameVariantWithTheRightRowAfterItsChrom() {
        assertEquals(List.of(
                "Chrom\tPos\tRef\tAlt\tL\tPosx\tRefx\tAltx\tR",
                "chr1\t100\tA\tC\tsame\t100\tA\tC\tr_same",
                "chr1\t600\tAT\tA\tdelShifted\t599\tGAT\tGA\tr_delShifted",
                "chr1\t700\tc\tt\tlowerCase\t700\tC\tT\tr_lowerCase"), run("gor L | varjoin R"));
    }

    @Test
    public void plainLeavesOutTheRightPositionRefAndAlt() {
        assertEquals(List.of(
                "Chrom\tPos\tRef\tAlt\tL\tR",
                "chr1\t100\tA\tC\tsame\tr_same",
                "chr1\t600\tAT\tA\tdelShifted\tr_delShifted",
                "chr1\t700\tc\tt\tlowerCase\tr_lowerCase"), run("gor L | varjoin -r R"));
    }

    @Test
    public void leftJoinFillsUnmatchedRowsWithTheEmptyValue() {
        assertEquals(List.of(
                "Chrom\tPos\tRef\tAlt\tL\tR",
                "chr1\t100\tA\tC\tsame\tr_same",
                "chr1\t200\tA\tG\tdiffalt\tNA",
                "chr1\t302\tC\tT\tinsideIns\tNA",
                "chr1\t600\tAT\tA\tdelShifted\tr_delShifted",
                "chr1\t700\tc\tt\tlowerCase\tr_lowerCase"), run("gor L | varjoin -r -l -e NA R"));
    }

    @Test
    public void includeExcludeAndCountKeepTheLeftRows() {
        assertEquals(List.of("Chrom\tPos\tRef\tAlt\tL",
                "chr1\t100\tA\tC\tsame",
                "chr1\t600\tAT\tA\tdelShifted",
                "chr1\t700\tc\tt\tlowerCase"), run("gor L | varjoin -i R"));
        assertEquals(List.of("Chrom\tPos\tRef\tAlt\tL",
                "chr1\t200\tA\tG\tdiffalt",
                "chr1\t302\tC\tT\tinsideIns"), run("gor L | varjoin -n R"));
        assertEquals(List.of("Chrom\tPos\tRef\tAlt\tL\tOverlapCount",
                "chr1\t100\tA\tC\tsame\t1",
                "chr1\t200\tA\tG\tdiffalt\t0",
                "chr1\t302\tC\tT\tinsideIns\t0",
                "chr1\t600\tAT\tA\tdelShifted\t1",
                "chr1\t700\tc\tt\tlowerCase\t1"), run("gor L | varjoin -ic R"));
    }

    @Test
    public void normJoinsOnlyVariantsWrittenTheSameWay() {
        assertEquals(List.of("Chrom\tPos\tRef\tAlt\tL\tR",
                "chr1\t100\tA\tC\tsame\tr_same",
                "chr1\t700\tc\tt\tlowerCase\tr_lowerCase"), run("gor L | varjoin -r -norm R"));
    }

    @Test
    public void rightPrefixNamesTheRightColumns() {
        assertEquals("Chrom\tPos\tRef\tAlt\tL\tX_Pos\tX_Ref\tX_Alt\tX_R",
                run("gor L | varjoin -rprefix X R").get(0));
    }

    @Test
    public void inverseWritesEachMatchedRightRowOnce() {
        assertEquals(List.of("Chrom\tPos\tRef\tAlt\tR",
                "chr1\t100\tA\tC\tr_same",
                "chr1\t599\tGAT\tGA\tr_delShifted",
                "chr1\t700\tC\tT\tr_lowerCase"), run("gor L | varjoin -ir R"));
        assertEquals("X_Chrom\tX_Pos\tX_Ref\tX_Alt\tX_R", run("gor L | varjoin -ir -rprefix X R").get(0));
    }

    @Test
    public void equiJoinColumnsMustShareTheirTextAsWell() {
        // The left Ref of the last variant is lower case, the right's upper.
        assertEquals(List.of("Chrom\tPos\tRef\tAlt\tL\tR",
                "chr1\t100\tA\tC\tsame\tr_same"), run("gor L | varjoin -r -xl Ref,Alt -xr Ref,Alt R"));
        assertEquals(List.of("Chrom\tPos\tRef\tAlt\tL\tR",
                "chr1\t100\tA\tC\tsame\tr_same",
                "chr1\t700\tc\tt\tlowerCase\tr_lowerCase"),
                run("gor L | varjoin -r -xl Ref,Alt -xr Ref,Alt -xcis R"));
    }

    @Test
    public void optionsGornewDoesNotRunAreLeftToOldGorpipe() {
        // Old gorpipe is not here, so they are refused rather than run differently.
        for (String q : List.of("gor L | varjoin -ir -l R", "gor L | varjoin -xl L R",
                "gor L | varjoin -ic -l R", "gor L | varjoin -span x R", "gor L | varjoin -s R R",
                "gor L | varjoin -stdin R", "gor L | varjoin -p chr1 R")) {
            try {
                run(q);
                fail(q + " ran natively");
            } catch (IllegalArgumentException expected) {
                // refused
            }
        }
    }

    private static MemoryDataSource source(Schema s, String[][] rows) {
        List<ColumnVector> cols = new ArrayList<>();
        for (int c = 0; c < s.size(); c++) {
            if (c == 1) {
                int[] v = new int[rows.length];
                for (int r = 0; r < rows.length; r++) v[r] = Integer.parseInt(rows[r][c]);
                cols.add(new IntColumn(v));
            } else {
                String[] v = new String[rows.length];
                for (int r = 0; r < rows.length; r++) v[r] = rows[r][c];
                cols.add(new StringColumn(v));
            }
        }
        return new MemoryDataSource(s, List.of(RecordBatch.of(s, cols, rows.length)));
    }

    private static List<String> run(String query) {
        MemoryDataSource left = leftSrc();
        MemoryDataSource right = rightSrc();
        ExecutionContext ctx = new ExecutionContext() {
            public Path projectRoot() { return Paths.get("."); }
            public int parallelism() { return 1; }
            public String queryId() { return "t"; }
            public DataSource open(String p) { return p.equals("L") ? left : right; }
        };
        var logical = new QueryParser(ctx).parse(query);
        var physical = new QueryPlanner().plan(Optimizer.defaults().optimize(logical));
        List<String> rows = new ArrayList<>();
        StringJoiner header = new StringJoiner("\t");
        for (int c = 0; c < physical.schema().size(); c++) header.add(physical.schema().field(c).name());
        rows.add(header.toString());
        try (CloseableBatchIterator it = physical.execute(ctx)) {
            while (it.hasNext()) {
                try (RecordBatch b = it.next()) {
                    for (int r = 0; r < b.rowCount(); r++) {
                        StringJoiner sb = new StringJoiner("\t");
                        for (int c = 0; c < b.schema().size(); c++) {
                            sb.add(b.column(c).isNull(r) ? "" : b.column(c).getString(r));
                        }
                        rows.add(sb.toString());
                    }
                }
            }
        }
        return rows;
    }
}
