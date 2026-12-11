package org.gorpipe.gornew;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.arrow.ArrowRowModel;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.optimizer.Optimizer;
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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Arithmetic on a column that carries numbers as text.
 *
 * A GORZ file has no type information at all and a .gor file need not have a ##types pragma, so a
 * column of numbers arrives as STRING. gornew used to reject arithmetic on it outright — "MUL
 * requires numeric operands, got STRING and INT" — while old gorpipe computes it: on the same
 * GORZ file, "calc Score Val*2" gives 1.1378 there and failed the query here. Comparisons already
 * coerced text (see {@code LooseTypingCompareTest}); arithmetic now does too.
 *
 * The residual difference from old gorpipe is the result type. Old gorpipe infers a typeless
 * column's type from the data — {@code coltype} on such a file reports I(932), D(0.5689) — so
 * integral text there yields an integer, where coercion here always yields a double. Matching that
 * exactly needs the same data-driven inference, which would also re-render every value it typed and
 * is a much larger change than this.
 */
public class UntypedArithmeticTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    /** No ##types pragma, so every column but Pos is STRING. */
    private Path untyped() throws IOException {
        Path file = tmp.getRoot().toPath().resolve("untyped.gor");
        Files.writeString(file,
                "#Chrom\tPos\tCount\tVal\tGene\n"
                        + "chr1\t100\t932\t0.5689\tBRCA1\n"
                        + "chr1\t200\t868\t0.7144\tBRCA2\n");
        return file;
    }

    @Test
    public void multipliesATextColumnByALiteral() throws Exception {
        // The value old gorpipe produces for the same input.
        assertEquals(List.of("1.1378", "1.4288"),
                lastColumn(untyped(), "gor untyped.gor | calc Score Val * 2 | select Score"));
    }

    @Test
    public void everyArithmeticOperatorCoercesText() throws Exception {
        Path file = untyped();
        assertEquals(List.of("2.5689", "2.7144"),
                lastColumn(file, "gor untyped.gor | calc S Val + 2 | select S"));
        // Count holds whole numbers, which the old engine infers as an integer column, so
        // integer arithmetic stays integral: 930, not 930.0 — what old gorpipe answers, on a
        // .gor and a .gorz alike. Division is floating-point either way.
        assertEquals(List.of("930", "866"),
                lastColumn(file, "gor untyped.gor | calc S Count - 2 | select S"));
        assertEquals(List.of("466.0", "434.0"),
                lastColumn(file, "gor untyped.gor | calc S Count / 2 | select S"));
    }

    @Test
    public void twoTextColumnsTogether() throws Exception {
        assertEquals(List.of("530.2148", "620.0992"),
                lastColumn(untyped(), "gor untyped.gor | calc S Count * Val | select S"));
    }

    @Test
    public void theResultIsADouble() throws Exception {
        Path file = untyped();
        var schema = plan(file, "gor untyped.gor | calc Score Val * 2").schema();
        // Coercion cannot know whether the text is integral, so the result is a double. Old
        // gorpipe, which infers the column type from the data, would call Count * 2 an integer.
        assertEquals(DataType.DOUBLE, schema.field(schema.size() - 1).type());
    }

    @Test
    public void textThatIsNotANumberFailsWithAClearMessage() throws Exception {
        Path file = untyped();
        try {
            lastColumn(file, "gor untyped.gor | calc S Gene * 2 | select S");
            fail("expected arithmetic on non-numeric text to fail");
        } catch (RuntimeException e) {
            // Old gorpipe fails this too, with "Expression compiled as String".
            String message = String.valueOf(e.getMessage());
            assertTrue("unhelpful message: " + message, message.contains("BRCA1"));
            assertTrue("unhelpful message: " + message, message.toLowerCase().contains("number"));
        }
    }

    @Test
    public void anEmptyCellIsNaNInFloatingPointArithmetic() throws Exception {
        // Val holds a decimal, so it is a double column, and the old engine reads an empty cell
        // of one as NaN: old gorpipe answers NaN here, not an empty cell.
        Path file = tmp.getRoot().toPath().resolve("holes.gor");
        Files.writeString(file, "#Chrom\tPos\tVal\nchr1\t100\t\nchr1\t200\t2.5\n");

        assertEquals(List.of("NaN", "5.0"),
                lastColumn(file, "gor holes.gor | calc S Val * 2 | select S"));
    }

    @Test
    public void bothRowModelsAgree() throws Exception {
        Path file = untyped();
        ArrowRowModel arrow = new ArrowRowModel();
        try {
            assertEquals(
                    lastColumn(file, "gor untyped.gor | calc S Count * Val | select Chrom,Pos,S",
                            RowModels.defaultModel()),
                    lastColumn(file, "gor untyped.gor | calc S Count * Val | select Chrom,Pos,S", arrow));
        } finally {
            arrow.close();
        }
    }

    // --- helpers ---

    private List<String> lastColumn(Path file, String query) {
        return lastColumn(file, query, RowModels.defaultModel());
    }

    private List<String> lastColumn(Path file, String query, RowModel model) {
        Path root = file.getParent();
        try (SimpleContext ctx = new SimpleContext(root, 1, "untyped-arith")) {
            ctx.setRowModel(model);
            PhysicalPlan physical = plan(ctx, query);
            List<String> out = new ArrayList<>();
            StringBuilder sb = new StringBuilder();
            try (CloseableBatchIterator it = physical.execute(ctx)) {
                while (it.hasNext()) {
                    try (RecordBatch b = it.next()) {
                        for (int r = 0; r < b.rowCount(); r++) {
                            sb.setLength(0);
                            b.column(b.schema().size() - 1).appendTo(sb, r);
                            out.add(sb.toString());
                        }
                    }
                }
            }
            return out;
        }
    }

    private PhysicalPlan plan(Path file, String query) {
        try (SimpleContext ctx = new SimpleContext(file.getParent(), 1, "untyped-arith")) {
            return plan(ctx, query);
        }
    }

    private static PhysicalPlan plan(SimpleContext ctx, String query) {
        var logical = new QueryParser(ctx).parse(query);
        return new QueryPlanner().plan(Optimizer.defaults().optimize(logical));
    }
}
