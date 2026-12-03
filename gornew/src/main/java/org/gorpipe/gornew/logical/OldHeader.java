package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.Schema;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * What old gorpipe said about a command when the query was parsed: the header it gives for the
 * header it was handed, and — for a command something knows more about — where each output
 * column comes from and which input columns it reads.
 *
 * Three levels of knowledge, most general first:
 * <ul>
 *   <li><b>not described</b> ({@code from} null): only the header is known. Nothing is assumed
 *       about the values; a column keeps the type of the input column of the same name, as it
 *       always has, but the column flow takes the command to read every column and vouches for
 *       none of its output.</li>
 *   <li><b>described</b>: {@code from} gives, for each output column, the input column it is an
 *       unchanged copy of, or null for a column whose values the command makes — computed, or
 *       replaced. A copy keeps its input column's type and identity; a made column is text, of a
 *       type gornew does not know. {@code reads} names the input columns the command reads, or is
 *       null when it may read any of them.</li>
 *   <li><b>header-only</b>: the command renames columns and does nothing else — RENAME, PREFIX —
 *       so its output is its input, column for column, under new names.</li>
 * </ul>
 * Types are not stored: they are taken from the input each time the schema is asked for, since a
 * source's types can still be worked out after the query is parsed.
 *
 * @param in         the input header old gorpipe was given
 * @param out        the header it answered
 * @param headerOnly whether the command only renames columns
 * @param from       per output column, the input column it copies, or null; null if not described
 * @param reads      the input columns the command reads; null if it may read any
 * @param rows       what the command does with rows, as far as is known
 */
public record OldHeader(List<String> in, List<String> out, boolean headerOnly, List<String> from,
                        List<String> reads, Rows rows) {

    /**
     * What a command does with rows. A claim the adapter checks while the command runs: an input
     * row that gives more output rows than claimed fails the query.
     */
    public enum Rows {
        /** Each input row gives exactly one output row, in order: REPLACE, ROWNUM. */
        PRESERVED,
        /** Each input row gives one output row or none, in order: TRYWHERE, SKIP. */
        FILTERED,
        /** Nothing is known: rows may be held back, made, or reordered. */
        UNKNOWN
    }

    public OldHeader {
        in = List.copyOf(in);
        out = List.copyOf(out);
        if (headerOnly && in.size() != out.size()) {
            throw new IllegalArgumentException("A header-only command must keep every column: "
                    + in + " -> " + out);
        }
        if (from != null) {
            if (from.size() != out.size()) {
                throw new IllegalArgumentException("Need a source for every output column: " + out
                        + " from " + from);
            }
            from = Collections.unmodifiableList(new ArrayList<>(from));
        }
        if (reads != null) reads = List.copyOf(reads);
        if (rows == null || from == null) rows = Rows.UNKNOWN;
    }

    /** Described as to columns, with nothing known of rows. */
    public OldHeader(List<String> in, List<String> out, boolean headerOnly, List<String> from,
                     List<String> reads) {
        this(in, out, headerOnly, from, reads, Rows.UNKNOWN);
    }

    /** Only the header is known. */
    public OldHeader(List<String> in, List<String> out, boolean headerOnly) {
        this(in, out, headerOnly, null, null, Rows.UNKNOWN);
    }

    /** Whether something said where the output columns come from and what is read. */
    public boolean described() {
        return from != null;
    }

    /**
     * The output, for the input the command now has.
     *
     * The optimizer may have dropped input columns since the command was described — never ones
     * it reads — and the command is then fed an empty cell in their place. A header-only command
     * keeps every column still there, under its new name and with its type. Otherwise the header
     * is as old gorpipe gave it; a column copied from an input column that is still there has its
     * type, and any other is text.
     */
    public Schema schema(Schema input) {
        List<Field> fields = new ArrayList<>();
        if (headerOnly) {
            boolean[] taken = new boolean[in.size()];
            for (int j = 0; j < input.size(); j++) {
                Field f = input.field(j);
                int k = position(in, f.name(), taken);
                fields.add(new Field(k < 0 ? f.name() : out.get(k), f.type()));
            }
        } else {
            boolean[] taken = new boolean[input.size()];
            for (int j = 0; j < out.size(); j++) {
                String source = from == null ? out.get(j) : from.get(j);
                int i = source == null ? -1 : position(names(input), source, taken);
                if (from == null && i < 0) i = input.indexOf(out.get(j));
                fields.add(new Field(out.get(j), i < 0 ? DataType.STRING : input.field(i).type()));
            }
        }
        return input.genomicOrdered() ? Schema.ordered(fields) : Schema.of(fields);
    }

    private static List<String> names(Schema s) {
        List<String> n = new ArrayList<>(s.size());
        for (int i = 0; i < s.size(); i++) n.add(s.field(i).name());
        return n;
    }

    /** The first column of {@code header} named exactly {@code name} and not yet taken. */
    private static int position(List<String> header, String name, boolean[] taken) {
        for (int k = 0; k < header.size(); k++) {
            if (!taken[k] && header.get(k).equals(name)) {
                taken[k] = true;
                return k;
            }
        }
        return -1;
    }
}
