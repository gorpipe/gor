package org.gorpipe.gornew;

import org.gorpipe.gornew.api.CellValues;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.api.Schema;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.Assert.assertEquals;

/**
 * Every row model reads the same cell text as the same value.
 *
 * The rules live in {@link CellValues}, but each model reads text its own way — the heap model at
 * read time, the line model when a cell is first asked for, Arrow into its own vectors — and each
 * reads a cell written alone and one handed over as part of a whole line by different code. A
 * model that stopped calling the rules, or read around them on a fast path, would answer
 * differently on exactly the cells real files have and generated ones do not; GROUP failing on
 * {@code NA} was one such. So the awkward cells are written into a column of every type, by cell
 * and by line, in every model, and every way of reading them back must agree — across models, and
 * with the rules.
 */
public class CellReadingAcrossModelsTest {

    private static final String[] CELLS = {
            "12", "-5", "0", " 12 ", "012", "42.0", "1.5", "1e2", "1e-3", "-0.0", ".5", "5.",
            "NA", "", "3,4", "NaN", "nan", "inf", "-Inf", "Infinity", "true", "TRUE", "false", "1",
            "GENE1", "9223372036854775807", "9223372036854775808", "2147483648", "  ", "+7", "0x1F"};

    private static final DataType[] TYPES = {DataType.INT, DataType.LONG, DataType.DOUBLE,
            DataType.BOOLEAN, DataType.STRING};

    @Test
    public void everyModelReadsEveryCellAlikeAndByTheRules() {
        for (DataType type : TYPES) {
            Schema schema = new Schema(List.of(new Field("Chrom", DataType.STRING),
                    new Field("Pos", DataType.INT), new Field("V", type)), true);
            Map<String, List<String>> readings = new LinkedHashMap<>();
            for (String name : RowModels.names()) {
                RowModel model = RowModels.require(name);
                readings.put(name + " by cell", read(model, schema, false));
                readings.put(name + " by line", read(model, schema, true));
            }
            List<String> first = readings.values().iterator().next();
            for (var e : readings.entrySet()) {
                for (int i = 0; i < CELLS.length; i++) {
                    assertEquals(type + " '" + CELLS[i] + "' read by " + e.getKey()
                                    + " differs from " + readings.keySet().iterator().next(),
                            first.get(i), e.getValue().get(i));
                }
            }
            for (int i = 0; i < CELLS.length; i++) {
                assertEquals(type + " '" + CELLS[i] + "' as the rules read it", expected(type, CELLS[i]),
                        first.get(i));
            }
        }
    }

    /** What reading a cell of {@code type} gives, as {@link #describe} puts it, by the rules. */
    private static String expected(DataType type, String cell) {
        if (cell.isEmpty()) return "null";
        String typed = switch (type) {
            case INT -> outcome(() -> String.valueOf(CellValues.toInt(CellValues.integral(cell))));
            case LONG -> outcome(() -> String.valueOf(CellValues.integral(cell)));
            case DOUBLE -> outcome(() -> String.valueOf(Double.parseDouble(cell)));
            case BOOLEAN -> String.valueOf(CellValues.isTrue(cell, 0, cell.length()));
            default -> "-";
        };
        return cell + " | " + typed + " | " + CellValues.forAggregate(cell);
    }

    /**
     * Each cell as one line: its text, then its typed value or that reading it fails, then the
     * number GROUP reads from it. Typed reading is compared only by outcome where it fails, since
     * which exception says so is the model's business.
     */
    private static List<String> read(RowModel model, Schema schema, boolean byLine) {
        List<String> out = new ArrayList<>();
        try (RowModel.BatchBuilder builder = model.newBuilder(schema, CELLS.length)) {
            for (int r = 0; r < CELLS.length; r++) {
                byte[] line = ("chr1\t" + (r + 1) + "\t" + CELLS[r]).getBytes(StandardCharsets.UTF_8);
                int[] ends = {4, 5 + String.valueOf(r + 1).length(), line.length};
                if (byLine && builder.appendLine(r, line, 0, ends, 0)) continue;
                builder.setFromText(0, r, line, 0, ends[0]);
                builder.setFromText(1, r, line, ends[0] + 1, ends[1]);
                builder.setFromText(2, r, line, ends[1] + 1, ends[2]);
            }
            try (RecordBatch b = builder.build(CELLS.length)) {
                ColumnVector v = b.column(2);
                DataType type = schema.field(2).type();
                for (int r = 0; r < CELLS.length; r++) out.add(describe(v, type, r));
            }
        }
        return out;
    }

    private static String describe(ColumnVector v, DataType type, int r) {
        if (v.isNull(r)) return "null";
        String typed = switch (type) {
            case INT -> outcome(() -> String.valueOf(v.getInt(r)));
            case LONG -> outcome(() -> String.valueOf(v.getLong(r)));
            case DOUBLE -> outcome(() -> String.valueOf(v.getDouble(r)));
            case BOOLEAN -> outcome(() -> String.valueOf(v.getBoolean(r)));
            default -> "-";
        };
        return v.getString(r) + " | " + typed + " | " + CellValues.forAggregate(v, r);
    }

    private static String outcome(java.util.function.Supplier<String> read) {
        try {
            return read.get();
        } catch (RuntimeException fails) {
            return "fails";
        }
    }
}
