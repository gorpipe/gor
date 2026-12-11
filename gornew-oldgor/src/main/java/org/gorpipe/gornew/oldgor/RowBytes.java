package org.gorpipe.gornew.oldgor;

import org.gorpipe.gornew.api.Utf8Bytes;

import java.util.Arrays;

/** A growable byte array one row's text is gathered in, owned by one iterator. */
final class RowBytes {
    byte[] bytes = new byte[256];
    /** Cell ends for a whole line handed to a builder. */
    int[] ends = new int[16];
    /**
     * The chromosome of the last row made from a line, so that rows of the same chromosome share
     * one String rather than each making its own.
     */
    String chr;

    void ensure(int len) {
        if (len > bytes.length) bytes = Arrays.copyOf(bytes, Math.max(len, bytes.length * 2));
    }

    /** Appends text as UTF-8 at {@code at}, returning where it ends. */
    int putText(CharSequence text, int at) {
        ensure(at + Utf8Bytes.maxEncodedLength(text.length()));
        return at + Utf8Bytes.encode(text, 0, text.length(), bytes, at);
    }
}
