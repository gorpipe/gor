package org.gorpipe.gornew;

import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.logical.AggSpec;
import org.gorpipe.gornew.logical.BinMode;
import org.gorpipe.gornew.logical.Column;
import org.gorpipe.gornew.logical.GroupWindow;
import org.gorpipe.gornew.logical.Limit;
import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.logical.LogicalPlanRewriter;
import org.gorpipe.gornew.logical.Scan;
import org.gorpipe.gornew.logical.Selection;
import org.gorpipe.gornew.logical.Sort;
import org.gorpipe.gornew.logical.SortCol;
import org.gorpipe.gornew.sources.MemoryDataSource;
import org.junit.Test;

import java.lang.reflect.RecordComponent;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertTrue;

/**
 * Swapping a scan out of a plan must not change anything else about it.
 *
 * This is the rewrite PGOR expansion runs once per chromosome, and it was silently dropping
 * options: GroupWindow was rebuilt through a four-argument constructor that defaulted groupCols,
 * setLen and sep, and Sort through a one-argument one that defaulted mode, window and cols. So
 * {@code pgor ... | group 1000000 -gc Gene -count} grouped by bin only — one row per chromosome
 * with an empty Gene — while the same GROUP without PGOR was correct.
 *
 * The check is generic on purpose: every record component that is not the child being replaced has
 * to survive, so a node that gains a field and is not handled here fails this test rather than
 * losing data in production.
 */
public class LogicalPlanRewriterTest {

    private static final Schema SCHEMA = Schema.ordered(List.of(
            new Field("Chrom", DataType.STRING),
            new Field("Pos", DataType.INT),
            new Field("Gene", DataType.STRING),
            new Field("Val", DataType.DOUBLE)));

    private static final Scan ORIGINAL = new Scan("a", new MemoryDataSource(SCHEMA, List.of()));
    private static final Scan REPLACEMENT = new Scan("b", new MemoryDataSource(SCHEMA, List.of()));

    /** Every node built with non-default options, so a dropped field is visible. */
    private static List<LogicalPlan> nodesWithOptions() {
        return List.of(
                new GroupWindow(ORIGINAL, BinMode.CHROM, 1000, List.of(AggSpec.count()),
                        List.of("Gene"), 42, ";"),
                new Sort(ORIGINAL, BinMode.NUMERIC, 20000,
                        List.of(new SortCol("Gene", true, false))),
                new Limit(ORIGINAL, 7),
                new Selection(ORIGINAL, new Column("Gene")));
    }

    @Test
    public void everyOptionSurvivesTheScanSwap() {
        for (LogicalPlan node : nodesWithOptions()) {
            LogicalPlan rewritten = LogicalPlanRewriter.replace(node, ORIGINAL, REPLACEMENT);
            assertNotSame("the scan was not replaced in " + node.getClass().getSimpleName(),
                    node, rewritten);
            assertEquals(node.getClass(), rewritten.getClass());
            assertSameExceptChild(node, rewritten);
        }
    }

    @Test
    public void groupOptionsSurviveInParticular() {
        GroupWindow group = new GroupWindow(ORIGINAL, BinMode.CHROM, 1000,
                List.of(AggSpec.count()), List.of("Gene"), 42, ";");

        GroupWindow rewritten = (GroupWindow) LogicalPlanRewriter.replace(group, ORIGINAL, REPLACEMENT);

        // The -gc columns are the ones PGOR was losing: without them GROUP collapses every row of
        // a chromosome into one bin and emits an empty group column.
        assertEquals(List.of("Gene"), rewritten.groupCols());
        assertEquals(42, rewritten.setLen());
        assertEquals(";", rewritten.sep());
        assertEquals(BinMode.CHROM, rewritten.mode());
        assertEquals(REPLACEMENT, rewritten.input());
    }

    @Test
    public void sortOptionsSurviveInParticular() {
        Sort sort = new Sort(ORIGINAL, BinMode.NUMERIC, 20000,
                List.of(new SortCol("Gene", true, false)));

        Sort rewritten = (Sort) LogicalPlanRewriter.replace(sort, ORIGINAL, REPLACEMENT);

        assertEquals(BinMode.NUMERIC, rewritten.mode());
        assertEquals(20000, rewritten.window());
        assertEquals(List.of(new SortCol("Gene", true, false)), rewritten.cols());
    }

    @Test
    public void anUntouchedSubtreeIsReturnedByReference() {
        Limit limit = new Limit(REPLACEMENT, 3);

        // Nothing to replace: the same object comes back, which is what keeps the rewrite cheap.
        assertTrue(LogicalPlanRewriter.replace(limit, ORIGINAL, REPLACEMENT) == limit);
    }

    /** Asserts every record component matches, except the one holding the replaced child. */
    private static void assertSameExceptChild(LogicalPlan before, LogicalPlan after) {
        RecordComponent[] components = before.getClass().getRecordComponents();
        assertTrue(before.getClass() + " is not a record; extend this test",
                components != null);
        for (RecordComponent component : components) {
            Object oldValue = read(component, before);
            Object newValue = read(component, after);
            if (oldValue == ORIGINAL) {
                assertEquals("child was not replaced in " + component.getName(),
                        REPLACEMENT, newValue);
                continue;
            }
            assertEquals(before.getClass().getSimpleName() + "." + component.getName()
                    + " was lost in the rewrite", oldValue, newValue);
        }
    }

    private static Object read(RecordComponent component, Object target) {
        try {
            return component.getAccessor().invoke(target);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Failed to read " + component.getName(), e);
        }
    }
}
