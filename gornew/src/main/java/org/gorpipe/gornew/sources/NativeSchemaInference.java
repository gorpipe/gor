package org.gorpipe.gornew.sources;

import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.Schema;

import java.io.BufferedReader;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Reads the first line(s) of a native GOR file (plain `.gor` or decompressed `.gorz`) and infers a
 * Schema from its `#Chrom\tPos\t...` header.
 *
 * A `##types:` pragma supplies the column types. It is read either above the header — where the
 * write path puts it, because old gorpipe takes the first '#' line as the header and would parse a
 * pragma below it as a data row — or below it, which is where builds before that fix wrote it and
 * where their files still carry it. {@link SchemaResult#headerLines()} counts every line consumed,
 * so a reader can skip exactly the right number.
 */
public final class NativeSchemaInference {
    private NativeSchemaInference() {}

    /** Result of schema inference: the schema and the number of header lines consumed. */
    /** @param typesDeclared whether a ##types line gave the types, rather than defaults */
    public record SchemaResult(Schema schema, int headerLines, boolean typesDeclared) {}

    public static SchemaResult readSchema(BufferedReader reader) {
        return readSchema(reader, false);
    }

    /**
     * As {@link #readSchema(BufferedReader)}, for a file whose format says what its first two
     * columns are.
     *
     * @param genomic whether the file is a GOR file, whose first two columns are its chromosome
     *                and position whatever the header calls them — as old gorpipe reads a
     *                {@code .gor} or {@code .gorz} file. Otherwise the header must name them
     *                Chrom and Pos.
     */
    public static SchemaResult readSchema(BufferedReader reader, boolean genomic) {
        String line;
        String[] leadingCodes = null;
        int consumed = 0;
        try {
            // Pragma lines come before the header. Only ##types: says anything about the schema;
            // any other ## line is skipped, the way the old engine skips it.
            while (true) {
                line = reader.readLine();
                if (line == null) break;
                consumed++;
                if (!line.startsWith("##")) break;
                if (line.startsWith("##types:")) {
                    leadingCodes = line.substring("##types:".length()).split(",", -1);
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read header", e);
        }
        if (line == null) throw new IllegalArgumentException("Empty file");
        if (line.startsWith("#")) line = line.substring(1);
        String[] names = line.split("\t", -1);
        List<Field> fields = new ArrayList<>(names.length);
        boolean ordered = names.length >= 2 && (genomic
                || (names[0].equalsIgnoreCase("chrom") || names[0].equalsIgnoreCase("chr"))
                && names[1].equalsIgnoreCase("pos"));
        for (int i = 0; i < names.length; i++) {
            DataType t = DataType.STRING;
            if (i == 1 && (ordered || names[i].equalsIgnoreCase("pos"))) t = DataType.INT;
            fields.add(new Field(names[i], t));
        }

        if (leadingCodes != null) {
            applyTypes(fields, leadingCodes);
            return new SchemaResult(new Schema(fields, ordered), consumed, true);
        }

        // No pragma above the header: peek below it, where older builds wrote it.
        try {
            reader.mark(65536);
            String second = reader.readLine();
            if (second != null && second.startsWith("##types:")) {
                applyTypes(fields, second.substring("##types:".length()).split(",", -1));
                return new SchemaResult(new Schema(fields, ordered), consumed + 1, true);
            } else {
                reader.reset(); // not a types line — put back
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read ##types line", e);
        }
        return new SchemaResult(new Schema(fields, ordered), consumed, false);
    }

    private static void applyTypes(List<Field> fields, String[] codes) {
        for (int i = 0; i < Math.min(codes.length, fields.size()); i++) {
            fields.set(i, new Field(fields.get(i).name(), parseTypeCode(codes[i].trim())));
        }
    }

    /**
     * The {@code ##types:} code for a type — the inverse of {@link #parseTypeCode}. Writers use
     * this so that anything they emit reads back with the schema it was written with.
     */
    public static char typeCode(DataType type) {
        return switch (type) {
            case INT -> 'I';
            case LONG -> 'L';
            case DOUBLE -> 'D';
            case BOOLEAN -> 'B';
            default -> 'S';
        };
    }

    private static DataType parseTypeCode(String code) {
        return switch (code.toUpperCase()) {
            case "I" -> DataType.INT;
            case "L" -> DataType.LONG;
            case "D" -> DataType.DOUBLE;
            case "B" -> DataType.BOOLEAN;
            default -> DataType.STRING;
        };
    }
}
