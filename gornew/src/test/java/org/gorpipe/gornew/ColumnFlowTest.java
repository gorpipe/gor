package org.gorpipe.gornew;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.flow.ColumnFlowAnalyzer;
import org.gorpipe.gornew.flow.ColumnRef;
import org.gorpipe.gornew.flow.FlowColumn;
import org.gorpipe.gornew.flow.OutColumn;
import org.gorpipe.gornew.flow.PlanFlow;
import org.gorpipe.gornew.flow.RowEffect;
import org.gorpipe.gornew.flow.StepFlow;
import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.logical.OldHeader;
import org.gorpipe.gornew.logical.Scan;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.parser.OldCommandResolver;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.planner.QueryPlanner;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Each step's columns in, columns read and columns out.
 *
 * An adapter that is wrong in the generous direction — reporting a column as read when it is not —
 * only costs an optimization. One wrong in the other direction lets an optimization drop a column
 * a step needs, and the query then fails or, worse, answers differently. So beyond the per-command
 * expectations these tests hold every adapter to the plan's own schemas, to the projection
 * pushdown that already exists, and to the behaviour of the query with everything it did not
 * declare taken away.
 */
public class ColumnFlowTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    /** The benchmark's queries, over a file with the benchmark's seven core columns. */
    private static final List<String> BENCH = List.of(
            "gor in.gor",
            "gor in.gor | select Chrom,Pos,Gene",
            "gor in.gor | where Count > 500",
            "gor in.gor | calc Score Pos * 2",
            "gor in.gor | group 1000000 -gc Gene -count",
            "gor in.gor | sort genome",
            "gor in.gor | top 100",
            "pgor in.gor | group 1000000 -gc Gene -count",
            "gor in.gor | where Gene >= 'GENE5'",
            "gor in.gor | calc L len(Gene) | calc U upper(Gene) | calc S substr(Gene,0,4)",
            "gor in.gor | select Chrom,Pos,Count | calc Twice Count * 2",
            "gor in.gor | calc Twice Count * 2 | select Chrom,Pos,Twice",
            "gor in.gor | group 1000000 -sum -avg -min -max -ic Count",
            "gor in.gor | merge in.gor",
            "gor in.gor | where Pos < 5000 | merge in.gor",
            "gor in.gor | join -snpsnp in.gor");

    /** Steps the benchmark does not cover, which have to be described pessimistically. */
    private static final List<String> OTHERS = List.of(
            "gor in.gor | sort 1000 -c Gene",
            "gor in.gor | group 1000 -cdist",
            "gor in.gor | group 1000 -set -sc Gene",
            "gor in.gor | leftjoin -snpsnp in.gor",
            "gor in.gor | where Count > 20 and Val < 5.0 | calc D Count * 2 | top 3");

    // --- invariants, over every query and both before and after optimizing ---

    @Test
    public void everyStepDescribesItsOwnSchemaAndReadsOnlyWhatArrives() throws Exception {
        Path root = fixture();
        try (SimpleContext ctx = new SimpleContext(root, 1, "flow")) {
            List<String> all = new ArrayList<>(BENCH);
            all.addAll(OTHERS);
            for (String query : all) {
                LogicalPlan parsed = new QueryParser(ctx).parse(query);
                for (LogicalPlan plan : List.of(parsed, Optimizer.defaults().optimize(parsed))) {
                    PlanFlow flow = ColumnFlowAnalyzer.analyze(plan);
                    for (LogicalPlan step : flow.steps()) {
                        StepFlow f = flow.of(step);
                        String where = query + " / " + f.step();
                        assertEquals(where, names(step.schema()), f.outNames());
                        assertEquals(where, step.children().size(), f.inputs().size());
                        for (int i = 0; i < f.inputs().size(); i++) {
                            Set<String> in = set(f.inputs().get(i).in());
                            assertEquals(where, names(step.children().get(i).schema()),
                                    f.inputs().get(i).in());
                            assertTrue(where + " reads a column that does not arrive",
                                    in.containsAll(f.inputs().get(i).used()));
                            for (OutColumn c : f.out()) {
                                for (ColumnRef r : c.sources()) {
                                    if (r.input() == i) {
                                        assertTrue(where + " carries " + r, in.contains(r.column()));
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // --- what each adapter says about the benchmark's commands ---

    @Test
    public void whereReadsItsPredicateAndCarriesEverything() throws Exception {
        StepFlow f = last("gor in.gor | where Count > 500");
        assertEquals("where", f.command());
        assertEquals(List.of("Count"), f.inputs().get(0).used());
        assertEquals(List.of("Chrom", "Pos", "Ref", "Alt", "Gene", "Val"), f.untouched(0));
        assertEquals(RowEffect.FILTERED, f.rows());
    }

    @Test
    public void topReadsNothing() throws Exception {
        StepFlow f = last("gor in.gor | top 100");
        assertEquals(List.of(), f.inputs().get(0).used());
        assertEquals(7, f.untouched(0).size());
        assertEquals(RowEffect.FILTERED, f.rows());
    }

    @Test
    public void selectReadsNothingAndDropsTheRest() throws Exception {
        StepFlow f = last("gor in.gor | select Chrom,Pos,Gene");
        assertEquals(List.of(), f.inputs().get(0).used());
        assertEquals(List.of("Chrom", "Pos", "Gene"), f.untouched(0));
        assertEquals(List.of("Ref", "Alt", "Count", "Val"), f.dropped(0));
    }

    @Test
    public void calcReadsItsExpressionAndAddsOneColumn() throws Exception {
        StepFlow f = last("gor in.gor | calc Score Pos * 2");
        assertEquals(List.of("Pos"), f.inputs().get(0).used());
        OutColumn added = f.out().get(f.out().size() - 1);
        assertEquals("Score", added.name());
        assertEquals(OutColumn.Origin.PRODUCED, added.origin());
        assertEquals(RowEffect.PRESERVED, f.rows());
    }

    @Test
    public void replaceReadsItsColumnsAndExpressionsAndProducesTheColumnsInPlace() throws Exception {
        StepFlow f = last("gor in.gor | replace Ref,Alt upper(#rc),lower(Gene)");
        assertEquals(List.of("Ref", "Alt", "Gene"), f.inputs().get(0).used());
        assertEquals(7, f.out().size());
        assertEquals("Ref", f.out().get(2).name());
        assertEquals(OutColumn.Origin.PRODUCED, f.out().get(2).origin());
        assertEquals(OutColumn.Origin.PRODUCED, f.out().get(3).origin());
        assertEquals(OutColumn.Origin.CARRIED, f.out().get(4).origin());
        assertEquals(RowEffect.PRESERVED, f.rows());
    }

    @Test
    public void functionArgumentsCountAsRead() throws Exception {
        StepFlow f = last("gor in.gor | calc L len(Gene)");
        assertEquals(List.of("Gene"), f.inputs().get(0).used());
    }

    @Test
    public void sortWithoutColumnsReadsTheWholeRow() throws Exception {
        // Ties on position are broken by the rest of the row, so every column is compared.
        StepFlow f = last("gor in.gor | sort genome");
        assertEquals(7, f.inputs().get(0).used().size());
        assertEquals(RowEffect.REORDERED, f.rows());
        StepFlow byGene = last("gor in.gor | sort 1000 -c Gene");
        assertEquals(List.of("Chrom", "Pos", "Gene"), byGene.inputs().get(0).used());
    }

    @Test
    public void groupReadsTheWindowTheKeyAndTheAggregatedColumns() throws Exception {
        StepFlow gc = last("gor in.gor | group 1000000 -gc Gene -count");
        assertEquals(List.of("Chrom", "Pos", "Gene"), gc.inputs().get(0).used());
        assertEquals(RowEffect.AGGREGATED, gc.rows());
        for (OutColumn c : gc.out()) assertEquals(OutColumn.Origin.PRODUCED, c.origin());

        StepFlow sum = last("gor in.gor | group 1000000 -sum -avg -min -max -ic Count");
        assertEquals(List.of("Chrom", "Pos", "Count"), sum.inputs().get(0).used());

        StepFlow cdist = last("gor in.gor | group 1000 -cdist");
        assertEquals(7, cdist.inputs().get(0).used().size());
    }

    @Test
    public void mergeReadsPositionsAndCarriesFromEither() throws Exception {
        // Rows level in position go left first, so nothing else is read.
        StepFlow f = last("gor in.gor | merge in.gor");
        assertEquals(2, f.inputs().size());
        assertEquals(List.of("Chrom", "Pos"), f.inputs().get(0).used());
        assertEquals(List.of("Chrom", "Pos"), f.inputs().get(1).used());
        assertEquals(List.of("Chrom", "Pos"), f.inputs().get(0).numeric());
        assertEquals(2, f.out().get(4).sources().size());
        assertEquals(RowEffect.COMBINED, f.rows());
    }

    @Test
    public void mergeDashCAlsoReadsTheColumnsItOrdersTiesBy() throws Exception {
        StepFlow f = last("gor in.gor | merge -c Gene,Count:n in.gor");
        for (int side = 0; side < 2; side++) {
            assertEquals(List.of("Chrom", "Pos", "Gene", "Count"), f.inputs().get(side).used());
            assertEquals(List.of("Chrom", "Pos", "Count"), f.inputs().get(side).numeric());
        }
    }

    @Test
    public void joinCarriesTheLeftRowAndTheRightDataColumns() throws Exception {
        StepFlow f = last("gor in.gor | join -snpsnp in.gor");
        assertEquals(List.of("Chrom", "Pos"), f.inputs().get(0).used());
        assertEquals(List.of("Chrom", "Pos"), f.inputs().get(1).used());
        assertEquals(12, f.out().size());
        assertEquals(new ColumnRef(1, 2, "Ref"), f.out().get(7).sources().get(0));
        assertEquals(RowEffect.PAIRED, f.rows());
    }

    @Test
    public void sourcesReadEveryColumnFromTheFile() throws Exception {
        for (String q : List.of("gor in.gor", "pgor in.gor")) {
            StepFlow f = last(q);
            assertEquals(q.split(" ")[0], f.command());
            assertEquals(0, f.inputs().size());
            assertEquals(RowEffect.READ, f.rows());
        }
    }

    @Test
    public void anOldCommandNothingDescribesIsAssumedToReadEverything() throws Exception {
        StepFlow f = last("gor in.gor | verifyorder");
        assertEquals(RowEffect.UNKNOWN, f.rows());
        assertEquals(7, f.inputs().get(0).used().size());
        for (OutColumn c : f.out()) assertEquals(OutColumn.Origin.UNKNOWN, c.origin());
    }

    @Test
    public void leftJoinReadsPositionsAndCarriesBothSides() throws Exception {
        StepFlow f = last("gor in.gor | leftjoin -snpsnp in.gor");
        assertEquals("leftjoin", f.command());
        assertEquals(RowEffect.PAIRED, f.rows());
        assertEquals(List.of("Chrom", "Pos"), f.inputs().get(0).used());
        assertEquals(List.of("Chrom", "Pos"), f.inputs().get(1).used());
        assertEquals(new ColumnRef(1, 2, "Ref"), f.out().get(7).sources().get(0));
    }

    @Test
    public void varJoinReadsBothSidesRefAndAlt() throws Exception {
        StepFlow f = last("gor in.gor | varjoin in.gor");
        assertEquals(List.of("Chrom", "Pos", "Ref", "Alt"), f.inputs().get(0).used());
        assertEquals(List.of("Chrom", "Pos", "Ref", "Alt"), f.inputs().get(1).used());
        assertEquals(List.of("Chrom", "Pos"), f.inputs().get(0).numeric());
        assertEquals(List.of("Chrom", "Pos"), f.inputs().get(1).numeric());
    }

    @Test
    public void atMaxReadsItsColumnAsANumberAndKeepsWholeRows() throws Exception {
        StepFlow f = last("gor in.gor | atmax 1000 Count");
        assertEquals("atmax", f.command());
        assertEquals(RowEffect.FILTERED, f.rows());
        assertEquals(List.of("Chrom", "Pos", "Count"), f.inputs().get(0).numeric());
        for (OutColumn c : f.out()) assertEquals(OutColumn.Origin.CARRIED, c.origin());
    }

    @Test
    public void writeReadsEveryColumn() throws Exception {
        StepFlow f = last("gor in.gor | write out.gor");
        assertEquals(7, f.inputs().get(0).used().size());
        assertEquals(0, f.inputs().get(0).numeric().size());
    }

    // --- agreement with what already prunes columns ---

    @Test
    public void sourcesDeliverWhatTheOldPushdownDidWhereItApplied() throws Exception {
        // The rule the flow replaced handled SELECT, WHERE, CALC, TOP and GROUP. On queries made
        // of only those, these are the columns it had each source deliver; the flow must agree.
        Path root = fixture();
        List<String> all = List.of("Chrom", "Pos", "Ref", "Alt", "Gene", "Count", "Val");
        Map<String, List<String>> expected = new java.util.LinkedHashMap<>();
        expected.put("gor in.gor | select Chrom,Pos,Gene", List.of("Chrom", "Pos", "Gene"));
        expected.put("gor in.gor | where Count > 500", all);
        expected.put("gor in.gor | calc Score Pos * 2", all);
        expected.put("gor in.gor | group 1000000 -gc Gene -count", List.of("Chrom", "Pos", "Gene"));
        expected.put("gor in.gor | top 100", all);
        expected.put("gor in.gor | where Gene >= 'GENE5'", all);
        expected.put("gor in.gor | calc L len(Gene) | calc U upper(Gene) | calc S substr(Gene,0,4)",
                all);
        expected.put("gor in.gor | select Chrom,Pos,Count | calc Twice Count * 2",
                List.of("Chrom", "Pos", "Count"));
        expected.put("gor in.gor | calc Twice Count * 2 | select Chrom,Pos,Twice",
                List.of("Chrom", "Pos", "Count"));
        expected.put("gor in.gor | group 1000000 -sum -avg -min -max -ic Count",
                List.of("Chrom", "Pos", "Count"));
        try (SimpleContext ctx = new SimpleContext(root, 1, "flow")) {
            for (Map.Entry<String, List<String>> e : expected.entrySet()) {
                LogicalPlan parsed = new QueryParser(ctx).parse(e.getKey());
                Map<Scan, List<String>> needed = ColumnFlowAnalyzer.analyze(parsed).neededFromSources();
                assertEquals(e.getKey(), e.getValue(), needed.values().iterator().next());
                Scan delivered = scanOf(Optimizer.defaults().optimize(parsed));
                assertEquals(e.getKey(), e.getValue(), names(delivered.schema()));
            }
        }
    }

    // --- the declared reads are all a step needs ---

    @Test
    public void aStepAnswersTheSameWithOnlyTheColumnsItDeclares() throws Exception {
        // Narrow the input to what the flow says the step needs, and the answer must not change.
        // A step that reads a column its adapter left out fails here.
        Path root = fixture();
        List<String> steps = List.of(
                "select Chrom,Pos,Gene", "where Count > 500", "calc Score Pos * 2",
                "group 1000000 -gc Gene -count", "sort genome", "top 100",
                "where Gene >= 'GENE5'", "calc L len(Gene)",
                "group 1000000 -sum -avg -min -max -ic Count", "sort 1000 -c Gene");
        try (SimpleContext ctx = new SimpleContext(root, 1, "flow")) {
            for (String step : steps) {
                String query = "gor in.gor | " + step;
                LogicalPlan parsed = new QueryParser(ctx).parse(query);
                List<String> needed = ColumnFlowAnalyzer.analyze(parsed).neededFromSources()
                        .values().iterator().next();
                String narrowed = "gor in.gor | select " + String.join(",", needed) + " | " + step;
                assertEquals(query, run(ctx, query), run(ctx, narrowed));
            }
        }
    }

    @Test
    public void twoInputStepsAnswerTheSameFromFilesHoldingOnlyWhatTheyDeclare() throws Exception {
        // MERGE and JOIN take their second input from a file, so narrowing it means writing a
        // narrower file: each side gets exactly the columns the flow says it must deliver.
        Path root = fixture();
        List<String> queries = List.of(
                "gor in.gor | merge in.gor | select Chrom,Pos,Gene",
                "gor in.gor | join -snpsnp in.gor | select Chrom,Pos,Count");
        try (SimpleContext ctx = new SimpleContext(root, 1, "flow")) {
            for (String query : queries) {
                LogicalPlan parsed = new QueryParser(ctx).parse(query);
                List<List<String>> sides = new ArrayList<>(
                        ColumnFlowAnalyzer.analyze(parsed).neededFromSources().values());
                assertEquals(query, 2, sides.size());
                String narrowed = query;
                for (int side = 0; side < 2; side++) {
                    String name = "side" + side + ".gor";
                    writeNarrowed(root, name, sides.get(side));
                    narrowed = narrowed.replaceFirst("in\\.gor", name);
                }
                // MERGE reads every column; JOIN's right side can be narrowed.
                if (query.contains("join")) assertTrue(query, sides.get(1).size() < 7);
                assertEquals(query, run(ctx, query), run(ctx, narrowed));
            }
        }
    }

    /** Writes in.gor's rows with only the named columns, as their own file. */
    private static void writeNarrowed(Path root, String name, List<String> columns)
            throws IOException {
        List<String> lines = Files.readAllLines(root.resolve("in.gor"));
        String[] header = lines.get(1).substring(1).split("\t");
        String[] types = lines.get(0).substring("##types:".length()).split(",");
        List<Integer> keep = new ArrayList<>();
        for (String c : columns) keep.add(java.util.Arrays.asList(header).indexOf(c));
        StringBuilder sb = new StringBuilder("##types:");
        for (int i = 0; i < keep.size(); i++) sb.append(i > 0 ? "," : "").append(types[keep.get(i)]);
        sb.append("\n#");
        for (int i = 0; i < keep.size(); i++) sb.append(i > 0 ? "\t" : "").append(header[keep.get(i)]);
        sb.append('\n');
        for (String line : lines.subList(2, lines.size())) {
            String[] f = line.split("\t", -1);
            for (int i = 0; i < keep.size(); i++) sb.append(i > 0 ? "\t" : "").append(f[keep.get(i)]);
            sb.append('\n');
        }
        Files.writeString(root.resolve(name), sb.toString());
    }

    @Test
    public void aSourceHoldingAPushedFilterKeepsEveryColumn() throws Exception {
        // The optimizer moves a WHERE into a source that can run it, and the predicate then lives
        // only as the source's query text. Its columns cannot be read off that, so the source
        // must not be told it can drop any.
        Path root = fixture();
        try (SimpleContext ctx = new SimpleContext(root, 1, "flow")) {
            Scan scan = (Scan) new QueryParser(ctx).parse("gor in.gor");
            LogicalPlan plan = new org.gorpipe.gornew.logical.Projection(
                    scan.withPushedFilter("Count > 500"), List.of("Chrom", "Pos"));
            List<String> needed = ColumnFlowAnalyzer.analyze(plan).neededFromSources()
                    .values().iterator().next();
            assertEquals(7, needed.size());
        }
    }

    @Test
    public void columnsNobodyNeedsAreNotNeeded() throws Exception {
        Path root = fixture();
        try (SimpleContext ctx = new SimpleContext(root, 1, "flow")) {
            LogicalPlan plan = new QueryParser(ctx).parse(
                    "gor in.gor | where Count > 500 | select Chrom,Pos,Gene");
            List<String> needed = ColumnFlowAnalyzer.analyze(plan).neededFromSources()
                    .values().iterator().next();
            assertEquals(List.of("Chrom", "Pos", "Gene", "Count"), needed);
            assertFalse(needed.contains("Val"));
        }
    }

    // --- types ---

    @Test
    public void aTypesLineOnlyHintsAndAColumnReadAsANumberIsWorkedOut() throws Exception {
        // As old gorpipe reads it: the ##types line gives the types columns are passed on with,
        // but the one a step reads as a number has its type worked out from the rows. Once it has
        // been, the source's types are settled.
        Path root = fixture();
        try (SimpleContext ctx = new SimpleContext(root, 1, "flow")) {
            LogicalPlan plan = new QueryParser(ctx).parse("gor in.gor | where Count > 500");
            PlanFlow flow = ColumnFlowAnalyzer.analyze(plan);
            assertEquals("[Count:I]", flow.typedUsed(plan, 0).toString());
            assertEquals("[Chrom:S, Pos:I, Ref:S, Alt:S, Gene:S, Count:I, Val:D]",
                    flow.typedOut(plan).toString());
        }
    }

    @Test
    public void aFileWithoutATypesLineOnlyAssumesItsTypes() throws Exception {
        // Text because nothing said otherwise — Count holds numbers, but its type is a default.
        // Chrom and Pos are fixed by the format, so those are known all the same. Nothing here
        // reads a value, so nothing is inferred.
        Path root = plain();
        try (SimpleContext ctx = new SimpleContext(root, 1, "flow")) {
            LogicalPlan plan = new QueryParser(ctx).parse("gor plain.gor | top 5");
            List<FlowColumn> out = ColumnFlowAnalyzer.analyze(plan).typedOut(plan);
            assertTrue(out.get(0).declared());
            assertTrue(out.get(1).declared());
            assertEquals("Count:(S)", out.get(5).toString());
        }
    }

    @Test
    public void readingAnAssumedColumnInfersItsType() throws Exception {
        // A step reads Count, so its type is worked out the way the old engine works it out —
        // whole numbers, an integer — and is settled from then on.
        Path root = plain();
        try (SimpleContext ctx = new SimpleContext(root, 1, "flow")) {
            LogicalPlan plan = new QueryParser(ctx).parse("gor plain.gor | where Count > 500");
            assertEquals("[Count:I]", ColumnFlowAnalyzer.analyze(plan).typedUsed(plan, 0).toString());
        }
    }

    @Test
    public void readingAColumnOnlyAsTextInfersNothing() throws Exception {
        // A sort tie-break and a group key compare text, and -ic states the type itself, so none
        // of these needs the file sampled: the source is left as the file gave it.
        Path root = plain();
        try (SimpleContext ctx = new SimpleContext(root, 1, "flow")) {
            for (String q : List.of("gor plain.gor | sort genome",
                    "gor plain.gor | sort genome -c Gene",
                    "gor plain.gor | group 1000 -gc Gene -count",
                    "gor plain.gor | group 1000 -sum -ic Count")) {
                LogicalPlan plan = new QueryParser(ctx).parse(q);
                LogicalPlan source = plan;
                while (!source.children().isEmpty()) source = source.children().get(0);
                assertFalse(q, ((org.gorpipe.gornew.logical.Scan) source).source().declaresTypes());
            }
            LogicalPlan plan = new QueryParser(ctx).parse("gor plain.gor | sort genome -c Count:n");
            assertEquals("[Chrom:S, Pos:I, Count:I]",
                    ColumnFlowAnalyzer.analyze(plan).typedUsed(plan, 0).toString());
        }
    }

    @Test
    public void aComputedColumnsTypeIsKnownAndACarriedOneKeepsItsOwn() throws Exception {
        Path root = plain();
        try (SimpleContext ctx = new SimpleContext(root, 1, "flow")) {
            // The CALC reads nothing, so Count stays as assumed as the file left it.
            LogicalPlan plan = new QueryParser(ctx).parse(
                    "gor plain.gor | calc One 1 | select Chrom,Pos,Count,One");
            List<FlowColumn> out = ColumnFlowAnalyzer.analyze(plan).typedOut(plan);
            assertFalse("carried from a file without types", out.get(2).declared());
            assertTrue("computed by CALC", out.get(3).declared());
        }
    }

    private Path plain() throws IOException {
        Path root = fixture();
        List<String> lines = Files.readAllLines(root.resolve("in.gor"));
        Files.write(root.resolve("plain.gor"), lines.subList(1, lines.size()));
        return root;
    }

    @Test
    public void aMergedColumnIsDeclaredOnlyIfBothSidesDeclareIt() throws Exception {
        Path root = fixture();
        List<String> lines = Files.readAllLines(root.resolve("in.gor"));
        Files.write(root.resolve("plain.gor"), lines.subList(1, lines.size()));
        try (SimpleContext ctx = new SimpleContext(root, 1, "flow")) {
            // Count is read as a number after the MERGE, so it is worked out on both sides.
            LogicalPlan both = new QueryParser(ctx).parse("gor in.gor | merge in.gor | where Count > 500");
            assertTrue(ColumnFlowAnalyzer.analyze(both).typedOut(both).get(5).declared());
            try {
                // Nothing reads Gene, so it keeps the type the ##types line hints on one side and
                // the text default on the other: declared on neither.
                LogicalPlan one = new QueryParser(ctx).parse("gor in.gor | merge plain.gor");
                assertFalse(ColumnFlowAnalyzer.analyze(one).typedOut(one).get(4).declared());
            } catch (IllegalArgumentException typesDiffer) {
                // The schemas disagree on Count's type, so MERGE refuses them; nothing to compare.
            }
        }
    }

    // --- column identity ---

    /**
     * Stands in for old gorpipe's RENAME: {@code rename <name> <new>} with literal names, which
     * changes only the header. gornew itself cannot see old gorpipe, so these tests describe the
     * command as old gorpipe would.
     */
    private static final OldCommandResolver RENAME = (command, header, genomic, args) -> {
        String[] a = args.trim().split("\\s+");
        List<String> out = new ArrayList<>(header);
        for (int i = 0; i < out.size(); i++) if (out.get(i).equalsIgnoreCase(a[0])) out.set(i, a[1]);
        return new OldHeader(header, out, true);
    };

    @Test
    public void aRenamedColumnIsTheColumnItWas() throws Exception {
        Path root = fixture();
        try (SimpleContext ctx = new SimpleContext(root, 1, "flow")) {
            LogicalPlan plan = new QueryParser(ctx, RENAME).parse(
                    "gor in.gor | rename Count N | select Chrom,Pos,N");
            PlanFlow flow = ColumnFlowAnalyzer.analyze(plan);
            Scan scan = scanOf(plan);
            FlowColumn count = flow.typedOut(scan).get(5);
            FlowColumn n = flow.typedOut(plan).get(2);
            assertEquals("N", n.name());
            assertEquals("a rename keeps the column's id", count.id(), n.id());
            assertEquals("its type comes along", count.type(), n.type());
            // Nothing reads Ref, Alt, Gene or Val, and the rename reads nothing either.
            assertEquals(List.of("Chrom", "Pos", "Count"), flow.neededFromSources().get(scan));
            assertEquals(List.of("Chrom", "Pos", "Count"),
                    names(scanOf(Optimizer.defaults().optimize(plan)).schema()));
            // And with those pruned the rename still names the right column, and runs.
            assertEquals(run(ctx, "gor in.gor | select Chrom,Pos,Count"),
                    runWith(ctx, RENAME, "gor in.gor | rename Count N | select Chrom,Pos,N"));
        }
    }

    @Test
    public void aColumnReadAsANumberAfterARenameIsTypedAtItsSource() throws Exception {
        Path root = plain();
        try (SimpleContext ctx = new SimpleContext(root, 1, "flow")) {
            LogicalPlan plan = new QueryParser(ctx, RENAME).parse(
                    "gor plain.gor | rename Count N | where N > 500");
            Scan scan = scanOf(plan);
            assertTrue("the file is sampled for N, which is Count", scan.source().declaresTypes());
            assertEquals(org.gorpipe.gornew.api.DataType.INT,
                    scan.schema().field(scan.schema().indexOf("Count")).type());
            assertEquals("[N:I]",
                    ColumnFlowAnalyzer.analyze(plan).typedUsed(plan, 0).toString());
        }
    }

    /**
     * Whether gornew or old gorpipe evaluates a CALC or WHERE is decided once the types of a file
     * without a types line are known: while parsing, Count is still text, and comparing it with a
     * number would have sent every such WHERE to old gorpipe.
     */
    @Test
    public void calcAndWhereAreGornewsOnlyIfTheyAnswerAlikeOnceTypesAreKnown() throws Exception {
        Path root = plain();
        try (SimpleContext ctx = new SimpleContext(root, 1, "flow")) {
            for (String[] q : new String[][] {
                    {"gor plain.gor | where Count > 500", "Selection"},
                    {"gor plain.gor | calc x Count*2", "Calc"},
                    {"gor plain.gor | calc x substr(Gene,0,4)", "Calc"},
                    {"gor plain.gor | calc x substr(Gene,0)", "OldCommand"},
                    {"gor plain.gor | where Count = 'a'", "OldCommand"},
                    {"gor plain.gor | calc x upper(Count)", "OldCommand"},
                    // IF of two numbers or two texts, NOT, and text IN quoted values are gornew's;
                    // IF of a number and text, and of longs, a CALC of a condition, a column of
                    // numbers IN a list, and a backslash in a quoted value are old gorpipe's.
                    {"gor plain.gor | calc x if(Count > 500, Count, 0)", "Calc"},
                    {"gor plain.gor | calc x if(Gene in ('A','B'), Gene, 'no')", "Calc"},
                    {"gor plain.gor | where not(Gene in ('A','B'))", "Selection"},
                    // FLOAT and INT of a number or text, FLOAT of text with a default, ISINT and
                    // ISFLOAT of text are gornew's; FLOAT of a column of numbers with a default and
                    // ISINT of one test the text as written, which is old gorpipe's.
                    {"gor plain.gor | calc x float(Count)", "Calc"},
                    {"gor plain.gor | calc x int(Gene)", "Calc"},
                    {"gor plain.gor | calc x float(Gene, 0)", "Calc"},
                    {"gor plain.gor | where isfloat(Gene) and float(Gene) > 1", "Selection"},
                    {"gor plain.gor | calc x if(isint(Gene), int(Gene), -1)", "Calc"},
                    {"gor plain.gor | calc x float(Count, 0)", "OldCommand"},
                    {"gor plain.gor | where isint(Count)", "OldCommand"},
                    {"gor plain.gor | calc x isfloat(Gene)", "OldCommand"},
                    // FORM with a width and precision that make a format, and text LIKE, RLIKE or
                    // ~ a pattern that makes a regular expression, are gornew's.
                    {"gor plain.gor | calc x form(Count, 6, 2)", "Calc"},
                    {"gor plain.gor | calc x gform(Count / 3, 8, 3)", "Calc"},
                    {"gor plain.gor | where Gene like 'A*' or Gene ~ 'b?' or Gene rlike '[0-9]+'", "Selection"},
                    {"gor plain.gor | calc x form(Count, 0, 2)", "OldCommand"},
                    {"gor plain.gor | calc x form(Count, Count, 2)", "OldCommand"},
                    {"gor plain.gor | where Gene like '('", "OldCommand"},
                    {"gor plain.gor | where Count like '5*'", "OldCommand"},
                    {"gor plain.gor | where Gene like Gene", "OldCommand"},
                    // A negative whole number is an int, as old gorpipe has it, not a long.
                    {"gor plain.gor | calc x if(Count > 500, -1, 0)", "Calc"},
                    {"gor plain.gor | calc x if(Count > 500, Gene, Count)", "OldCommand"},
                    {"gor plain.gor | calc x if(Count > 500, Count, 0) + 3000000000", "OldCommand"},
                    {"gor plain.gor | calc x Count > 500", "OldCommand"},
                    {"gor plain.gor | where if(Count > 500, 1, 0)", "OldCommand"},
                    {"gor plain.gor | where Count in ('5')", "OldCommand"},
                    {"gor plain.gor | where Gene in ('a\\b')", "OldCommand"},
                    // Text passes for a number while parsing, but a column of text against a
                    // number, which old gorpipe refuses, is old gorpipe's once types are known.
                    {"gor plain.gor | where Gene > 5", "OldCommand"},
                    {"gor plain.gor | where Gene = 5", "OldCommand"},
                    {"gor plain.gor | calc x if(Gene > 5, 1, 0)", "OldCommand"}}) {
                LogicalPlan plan = new QueryParser(ctx, RENAME).parse(q[0]);
                assertEquals(q[0], q[1], plan.getClass().getSimpleName());
            }
            // A CALC whose output cannot be worked out until Count is known to be numbers goes to
            // old gorpipe, and does not stop the ATMAX before it from reading Count as numbers.
            LogicalPlan plan = new QueryParser(ctx, RENAME).parse(
                    "gor plain.gor | atmax 1000 Count | calc x substr(Gene,0,Count)");
            assertEquals("OldCommand", plan.getClass().getSimpleName());
            Scan scan = scanOf(plan);
            assertEquals(org.gorpipe.gornew.api.DataType.INT,
                    scan.schema().field(scan.schema().indexOf("Count")).type());
        }
    }

    @Test
    public void columnsOfTheSameNameFromBothSidesOfAJoinAreToldApart() throws Exception {
        // The JOIN's output has a Count from each file. The SELECT picks the first, the left one;
        // the right file's Count is not needed, though it has the same name.
        Path root = fixture();
        try (SimpleContext ctx = new SimpleContext(root, 1, "flow")) {
            LogicalPlan plan = new QueryParser(ctx).parse(
                    "gor in.gor | join -snpsnp in.gor | select Chrom,Pos,Count");
            List<List<String>> sides = new ArrayList<>(
                    ColumnFlowAnalyzer.analyze(plan).neededFromSources().values());
            assertEquals(List.of("Chrom", "Pos", "Count"), sides.get(0));
            assertEquals(List.of("Chrom", "Pos"), sides.get(1));
        }
    }

    @Test
    public void eachStepKnowsWhatIsNeededOfItsOutput() throws Exception {
        Path root = fixture();
        try (SimpleContext ctx = new SimpleContext(root, 1, "flow")) {
            LogicalPlan plan = new QueryParser(ctx).parse(
                    "gor in.gor | where Count > 500 | select Chrom,Pos,Gene");
            PlanFlow flow = ColumnFlowAnalyzer.analyze(plan);
            // The WHERE reads Count from its input, but nothing after it needs Count; the source
            // has to deliver it for the WHERE.
            LogicalPlan where = plan.children().get(0);
            assertEquals("[Chrom:S, Pos:I, Gene:S]", flow.typedNeeded(where).toString());
            assertEquals("[Chrom:S, Pos:I, Gene:S, Count:I]", flow.typedNeeded(scanOf(plan)).toString());
        }
    }

    private static List<String> runWith(SimpleContext ctx, OldCommandResolver resolver, String query) {
        LogicalPlan logical = new QueryParser(ctx, resolver).parse(query);
        PhysicalPlan physical = new QueryPlanner().plan(Optimizer.defaults().optimize(logical));
        List<String> out = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        try (CloseableBatchIterator it = physical.execute(ctx)) {
            while (it.hasNext()) {
                try (RecordBatch b = it.next()) {
                    for (int r = 0; r < b.rowCount(); r++) {
                        sb.setLength(0);
                        for (int c = 0; c < b.schema().size(); c++) {
                            if (c > 0) sb.append('\t');
                            b.column(c).appendTo(sb, r);
                        }
                        out.add(sb.toString());
                    }
                }
            }
        }
        return out;
    }

    // --- helpers ---

    private StepFlow last(String query) throws IOException {
        Path root = fixture();
        try (SimpleContext ctx = new SimpleContext(root, 1, "flow")) {
            LogicalPlan plan = new QueryParser(ctx).parse(query);
            return ColumnFlowAnalyzer.analyze(plan).of(plan);
        }
    }

    private static Scan scanOf(LogicalPlan plan) {
        if (plan instanceof Scan s) return s;
        for (LogicalPlan c : plan.children()) {
            Scan s = scanOf(c);
            if (s != null) return s;
        }
        return null;
    }

    private Path fixture() throws IOException {
        Path root = tmp.getRoot().toPath();
        Path file = root.resolve("in.gor");
        if (Files.exists(file)) return root;
        StringBuilder sb = new StringBuilder(
                "##types:S,I,S,S,S,I,D\n#Chrom\tPos\tRef\tAlt\tGene\tCount\tVal\n");
        String[] bases = {"A", "C", "G", "T"};
        for (int chr = 1; chr <= 2; chr++) {
            for (int i = 0; i < 300; i++) {
                sb.append("chr").append(chr).append('\t').append(1000 + i * 37).append('\t')
                  .append(bases[i % 4]).append('\t').append(bases[(i + 1) % 4]).append('\t')
                  .append("GENE").append(i % 9).append('\t').append((i * 53) % 1000).append('\t')
                  .append(String.format(java.util.Locale.ROOT, "%.3f", (i % 17) / 3.0)).append('\n');
            }
        }
        Files.writeString(file, sb.toString());
        return root;
    }

    private static List<String> run(SimpleContext ctx, String query) {
        return runWith(ctx, null, query);
    }

    private static List<String> names(Schema s) {
        List<String> n = new ArrayList<>();
        for (int i = 0; i < s.size(); i++) n.add(s.field(i).name());
        return n;
    }

    private static Set<String> set(List<String> list) {
        Set<String> s = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        s.addAll(list);
        return s;
    }
}
