package org.gorpipe.gornew.arrow;

import org.apache.arrow.vector.types.FloatingPointPrecision;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.FieldType;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.Schema;

import java.util.ArrayList;
import java.util.List;

/**
 * Translates between a gornew {@link Schema} and an Arrow one.
 *
 * The mapping is deliberately narrow: exactly the five Arrow types {@link ArrowColumns} knows how
 * to view, at exactly the widths whose vector classes it casts to. A 16-bit Arrow integer would
 * map onto gornew's INT well enough in principle, but it arrives as a {@code SmallIntVector} and
 * would fail on the cast — so it is rejected here, where the message can say why.
 */
public final class ArrowSchemas {

    private ArrowSchemas() {}

    /**
     * The gornew view of an Arrow file's schema. A file whose first two columns are named Chrom
     * and Pos is taken to be in genomic order, the same assumption the .gor reader makes about a
     * header line.
     */
    public static Schema toGornew(org.apache.arrow.vector.types.pojo.Schema arrow) {
        List<Field> fields = new ArrayList<>(arrow.getFields().size());
        for (org.apache.arrow.vector.types.pojo.Field f : arrow.getFields()) {
            fields.add(new Field(f.getName(), typeOf(f)));
        }
        boolean ordered = fields.size() >= 2
                && fields.get(0).name().equalsIgnoreCase("chrom")
                && fields.get(1).name().equalsIgnoreCase("pos");
        return ordered ? Schema.ordered(fields) : Schema.of(fields);
    }

    private static DataType typeOf(org.apache.arrow.vector.types.pojo.Field f) {
        ArrowType t = f.getType();
        if (t instanceof ArrowType.Utf8) return DataType.STRING;
        if (t instanceof ArrowType.Bool) return DataType.BOOLEAN;
        if (t instanceof ArrowType.Int i && i.getIsSigned()) {
            if (i.getBitWidth() == 32) return DataType.INT;
            if (i.getBitWidth() == 64) return DataType.LONG;
        }
        if (t instanceof ArrowType.FloatingPoint fp
                && fp.getPrecision() == FloatingPointPrecision.DOUBLE) {
            return DataType.DOUBLE;
        }
        throw new IllegalArgumentException("Unsupported Arrow type for column '" + f.getName()
                + "': " + t + " (gornew reads utf8, int32, int64, float64 and bool)");
    }

    /** The Arrow schema gornew writes. Every column is nullable, since every gornew column is. */
    public static org.apache.arrow.vector.types.pojo.Schema toArrow(Schema schema) {
        List<org.apache.arrow.vector.types.pojo.Field> fields = new ArrayList<>(schema.size());
        for (Field f : schema.fields()) {
            fields.add(new org.apache.arrow.vector.types.pojo.Field(
                    f.name(), FieldType.nullable(arrowType(f.type())), null));
        }
        return new org.apache.arrow.vector.types.pojo.Schema(fields);
    }

    private static ArrowType arrowType(DataType type) {
        return switch (type) {
            case STRING -> new ArrowType.Utf8();
            case INT -> new ArrowType.Int(32, true);
            case LONG -> new ArrowType.Int(64, true);
            case DOUBLE -> new ArrowType.FloatingPoint(FloatingPointPrecision.DOUBLE);
            case BOOLEAN -> new ArrowType.Bool();
        };
    }
}
