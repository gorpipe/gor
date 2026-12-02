package org.gorpipe.gornew.flow;

/** A column of one of a step's inputs: which input, and the column's name there. */
public record ColumnRef(int input, String column) {

    @Override
    public String toString() {
        return input == 0 ? column : column + "@" + input;
    }
}
