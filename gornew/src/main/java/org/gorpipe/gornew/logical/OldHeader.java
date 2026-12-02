package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.Schema;

import java.util.ArrayList;
import java.util.List;

/**
 * The header an old gorpipe command gives, as old gorpipe worked it out for the header it was
 * handed.
 *
 * {@code headerOnly} is true for a command that changes only the header — RENAME, PREFIX — and
 * passes every row on as it came: its output has the input's columns in the input's order, so
 * each output column is the input column at the same position under a new name. Any other
 * command may rewrite values while keeping a name, so nothing is assumed about where its columns
 * come from.
 *
 * Types are not stored: they are taken from the input each time the schema is asked for, since a
 * source's types can still be worked out after the query is parsed.
 *
 * @param in         the input header old gorpipe was given
 * @param out        the header it answered
 * @param headerOnly whether the command only renames columns
 */
public record OldHeader(List<String> in, List<String> out, boolean headerOnly) {

    public OldHeader {
        in = List.copyOf(in);
        out = List.copyOf(out);
        if (headerOnly && in.size() != out.size()) {
            throw new IllegalArgumentException("A header-only command must keep every column: "
                    + in + " -> " + out);
        }
    }

    /**
     * The output, for the input the command now has.
     *
     * A header-only command is told the name of every column it kept, and the optimizer may have
     * dropped some since: each column still there keeps the name the command gave it, and its
     * type. Columns of any other command take the input's type where an input column has the same
     * name, and are text otherwise — old gorpipe writes text.
     */
    public Schema schema(Schema input) {
        List<Field> fields = new ArrayList<>();
        if (headerOnly) {
            boolean[] taken = new boolean[in.size()];
            for (int j = 0; j < input.size(); j++) {
                Field f = input.field(j);
                int k = resolvedPosition(f.name(), taken);
                fields.add(new Field(k < 0 ? f.name() : out.get(k), f.type()));
            }
        } else {
            for (String name : out) {
                int i = input.indexOf(name);
                fields.add(new Field(name, i < 0 ? DataType.STRING : input.field(i).type()));
            }
        }
        return input.genomicOrdered() ? Schema.ordered(fields) : Schema.of(fields);
    }

    /** Where a column of the current input was in the header the command was given. */
    private int resolvedPosition(String name, boolean[] taken) {
        for (int k = 0; k < in.size(); k++) {
            if (!taken[k] && in.get(k).equals(name)) {
                taken[k] = true;
                return k;
            }
        }
        return -1;
    }
}
