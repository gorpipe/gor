package org.gorpipe.gornew;

import org.gorpipe.exceptions.GorDataException;
import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.planner.QueryPlanner;
import org.gorpipe.gornew.support.TestSources;
import org.junit.Test;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** THROWIF, CALCIFMISSING and CALC of several columns, as old gorpipe has them. */
public class ThrowIfAndCalcIfMissingTest {

    private static ExecutionContext ctx(DataSource source) {
        return new ExecutionContext() {
            public Path projectRoot() { return Paths.get("."); }
            public int parallelism() { return 1; }
            public String queryId() { return "test"; }
            public DataSource open(String path) { return source; }
        };
    }

    @Test
    public void throwIfPassesEveryRowWhenNoneMeetsTheCondition() {
        assertEquals(5, run("gor sample.gor | throwif Pos > 1000", new ArrayList<>()).size());
    }

    @Test
    public void throwIfFailsOnTheFirstRowMeetingTheConditionAfterPassingTheRowsBefore() {
        List<String> seen = new ArrayList<>();
        GorDataException e = assertThrows(GorDataException.class,
                () -> run("gor sample.gor | throwif Pos > 250", seen));
        assertEquals(List.of("chr1\t100\tA\tG", "chr1\t200\tC\tT"), seen);
        assertEquals("Gor throw on: Pos > 250", e.getMessage());
        assertEquals("Chrom\tPos\tRef\tAlt", e.getHeader());
        assertEquals("chr1\t300\tG\tA", e.getRow());
        assertFalse(e.isFullRetry());
    }

    /** A TOP that has its rows before the row THROWIF fails on stops it, as in old gorpipe. */
    @Test
    public void throwIfBeforeATopThatHasItsRowsDoesNotFail() {
        assertEquals(List.of("chr1\t100\tA\tG", "chr1\t200\tC\tT"),
                run("gor sample.gor | throwif Pos > 250 | top 2", new ArrayList<>()));
    }

    @Test
    public void throwIfTakesItsMessageAndRetriableFromItsOptions() {
        GorDataException e = assertThrows(GorDataException.class,
                () -> run("gor sample.gor | throwif -retriable -m 'bad ref' Ref = 'A'", new ArrayList<>()));
        assertEquals("bad ref", e.getMessage());
        assertEquals("chr1\t100\tA\tG", e.getRow());
        assertTrue(e.isFullRetry());
    }

    @Test
    public void calcIfMissingAddsOnlyTheColumnsTheInputLacks() {
        assertEquals(List.of("chr1\t100\tA\tG\t101"),
                run("gor sample.gor | calcifmissing ref,X 'z',Pos+1 | top 1", new ArrayList<>()));
        assertEquals(List.of("chr1\t100\tA\tG"),
                run("gor sample.gor | calcifmissing REF 'z' | top 1", new ArrayList<>()));
    }

    @Test
    public void calcOfSeveralColumnsAddsOneForEachExpression() {
        assertEquals(List.of("chr1\t100\tA\tG\t200\ta"),
                run("gor sample.gor | calc X,Y Pos*2,lower(Ref) | top 1", new ArrayList<>()));
    }

    /** Runs the query, every row it gives added to {@code seen} as it comes. */
    private static List<String> run(String query, List<String> seen) {
        ExecutionContext c = ctx(TestSources.sampleGor());
        var logical = new QueryParser(c).parse(query);
        PhysicalPlan physical = new QueryPlanner().plan(Optimizer.defaults().optimize(logical));
        try (CloseableBatchIterator it = physical.execute(c)) {
            while (it.hasNext()) {
                RecordBatch b = it.next();
                for (int r = 0; r < b.rowCount(); r++) {
                    StringBuilder sb = new StringBuilder();
                    for (int col = 0; col < b.schema().size(); col++) {
                        if (col > 0) sb.append('\t');
                        if (!b.column(col).isNull(r)) sb.append(b.column(col).getString(r));
                    }
                    seen.add(sb.toString());
                }
            }
        }
        return seen;
    }
}
