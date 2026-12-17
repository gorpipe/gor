package org.gorpipe.gornew.api;

/**
 * A reusable {@link CharSlice}: a movable window onto a char array.
 *
 * Readers keep one of these and point it at each row, or each field, in the buffer they have
 * already decoded. Nothing is copied and nothing is allocated per row, and a row model that wants
 * the characters can bulk-copy them.
 */
public final class CharWindow implements CharSlice {

    private char[] array = new char[0];
    private int from;
    private int to;

    public void set(char[] array, int from, int to) {
        this.array = array;
        this.from = from;
        this.to = to;
    }

    /** Points the window at the whole of {@code array} up to {@code length}. */
    public void set(char[] array, int length) {
        set(array, 0, length);
    }

    @Override
    public char[] array() {
        return array;
    }

    @Override
    public int start() {
        return from;
    }

    @Override
    public int length() {
        return to - from;
    }

    @Override
    public char charAt(int index) {
        return array[from + index];
    }

    @Override
    public CharSequence subSequence(int start, int end) {
        return new String(array, from + start, end - start);
    }

    @Override
    public String toString() {
        return new String(array, from, to - from);
    }
}
