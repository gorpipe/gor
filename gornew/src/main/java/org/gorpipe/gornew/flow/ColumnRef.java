package org.gorpipe.gornew.flow;

/**
 * A column of one of a step's inputs: which input, the column's position there, and its name.
 *
 * The position is what identifies it. Two columns of an input can share a name — the same column
 * of both files of a JOIN — and a name alone would not say which one is meant; the name is kept
 * for printing.
 */
public record ColumnRef(int input, int index, String column) {

    @Override
    public String toString() {
        return input == 0 ? column : column + "@" + input;
    }
}
