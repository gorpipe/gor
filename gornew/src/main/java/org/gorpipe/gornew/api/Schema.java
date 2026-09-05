package org.gorpipe.gornew.api;

import java.util.ArrayList;
import java.util.List;

public record Schema(List<Field> fields, boolean genomicOrdered) {

    public Schema {
        fields = List.copyOf(fields);
    }

    public static Schema of(List<Field> fields) {
        return new Schema(fields, false);
    }

    public static Schema ordered(List<Field> fields) {
        return new Schema(fields, true);
    }

    public int indexOf(String name) {
        for (int i = 0; i < fields.size(); i++) {
            if (fields.get(i).name().equalsIgnoreCase(name)) return i;
        }
        return -1;
    }

    public Field field(int i) {
        return fields.get(i);
    }

    public int size() {
        return fields.size();
    }

    public Schema project(int[] cols) {
        List<Field> out = new ArrayList<>(cols.length);
        for (int c : cols) out.add(fields.get(c));
        return new Schema(out, genomicOrdered && cols.length >= 2
                && fields.get(cols[0]).name().equalsIgnoreCase("chrom")
                && fields.get(cols[1]).name().equalsIgnoreCase("pos"));
    }
}
