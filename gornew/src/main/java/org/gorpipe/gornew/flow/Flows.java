package org.gorpipe.gornew.flow;

import org.gorpipe.gornew.api.Schema;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/** Small pieces the column-flow descriptions have in common. */
public final class Flows {

    private Flows() {}

    public static List<String> names(Schema s) {
        List<String> names = new ArrayList<>(s.size());
        for (int i = 0; i < s.size(); i++) names.add(s.field(i).name());
        return names;
    }

    /** Every column of {@code input}, handed on unchanged and in order. */
    public static List<OutColumn> carryAll(Schema in, int input) {
        List<OutColumn> out = new ArrayList<>(in.size());
        for (int i = 0; i < in.size(); i++) {
            String name = in.field(i).name();
            out.add(OutColumn.carried(name, new ColumnRef(input, i, name)));
        }
        return out;
    }

    /**
     * The given columns, as the input spells them and in the order the input has them.
     *
     * Names resolve the way Schema#indexOf resolves them, case-insensitively. A name the input
     * does not have is an error here rather than a silent omission, since leaving a column out of
     * what a step reads is the mistake that lets an optimization drop it.
     */
    public static List<String> inInputOrder(Schema in, Collection<String> names) {
        boolean[] wanted = new boolean[in.size()];
        for (String n : names) {
            int i = in.indexOf(n);
            if (i < 0) throw new IllegalArgumentException("Unknown column '" + n + "'");
            wanted[i] = true;
        }
        List<String> out = new ArrayList<>();
        for (int i = 0; i < wanted.length; i++) if (wanted[i]) out.add(in.field(i).name());
        return out;
    }

    /** Chrom and Pos: the columns a genomic step reads by position, whatever they are called. */
    public static List<String> genomicKey(Schema in) {
        return List.of(in.field(0).name(), in.field(1).name());
    }
}
