package org.gorpipe.gor.model;

/**
 * A nested dictionary that has no entries and no usable COLUMNS: it adds no source to the dictionary it is nested in
 * (no rows, and no header to check against the other sources).  {@link GorOptions} drops it from the sources it
 * merges; it is never returned for a dictionary read on its own.
 */
public final class NoSourceIterator extends EmptyIterator {
    public NoSourceIterator() {
        super("");
    }
}
