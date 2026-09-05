package org.gorpipe.gornew.sources;

import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.Schema;

import java.io.BufferedReader;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Reads the first line(s) of a native GOR file (plain `.gor` or decompressed `.gorz`) and infers a Schema
 * from its `#Chrom\tPos\t...` header. If a `##types:` pragma follows the header line, its type codes
 * are applied and {@link SchemaResult#headerLines()} returns 2; otherwise returns 1.
 */
public final class NativeSchemaInference {
    private NativeSchemaInference() {}

    /** Result of schema inference: the schema and the number of header lines consumed. */
    public record SchemaResult(Schema schema, int headerLines) {}

    public static SchemaResult readSchema(BufferedReader reader) {
        String line;
        try {
            line = reader.readLine();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read header", e);
        }
        if (line == null) throw new IllegalArgumentException("Empty file");
        if (line.startsWith("#") && !line.startsWith("##")) line = line.substring(1);
        String[] names = line.split("\t", -1);
        List<Field> fields = new ArrayList<>(names.length);
        for (int i = 0; i < names.length; i++) {
            DataType t = DataType.STRING;
            if (i == 1 && names[i].equalsIgnoreCase("pos")) t = DataType.INT;
            fields.add(new Field(names[i], t));
        }
        boolean ordered = names.length >= 2
                && (names[0].equalsIgnoreCase("chrom") || names[0].equalsIgnoreCase("chr"))
                && names[1].equalsIgnoreCase("pos");

        // Peek at the next line — if it's a ##types: line, apply types.
        try {
            reader.mark(65536);
            String second = reader.readLine();
            if (second != null && second.startsWith("##types:")) {
                String typePart = second.substring("##types:".length());
                String[] codes = typePart.split(",", -1);
                for (int i = 0; i < Math.min(codes.length, fields.size()); i++) {
                    DataType t = parseTypeCode(codes[i].trim());
                    fields.set(i, new Field(fields.get(i).name(), t));
                }
                return new SchemaResult(new Schema(fields, ordered), 2);
            } else {
                reader.reset(); // not a types line — put back
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read ##types line", e);
        }
        return new SchemaResult(new Schema(fields, ordered), 1);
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
