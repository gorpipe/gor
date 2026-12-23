package org.gorpipe.gornew.api;

/**
 * A {@link CharSequence} that is a window onto a char array, and says so.
 *
 * A file reader hands each row to the row model as a range of a decoded buffer. A model that wants
 * those characters — rather than the numbers they spell — would otherwise have to copy them one
 * {@code charAt} at a time or materialize a String first. This lets it bulk-copy instead.
 */
public interface CharSlice extends CharSequence {

    /** The backing array. Valid from {@link #start()} for {@link #length()} characters. */
    char[] array();

    /** Where this window begins in {@link #array()}. */
    int start();
}
