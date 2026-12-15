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

    private char[] chars = new char[256];

    /**
     * Puts the first {@code len} characters of {@code text} at the start of {@code bytes}, one
     * byte each, and says whether every one was ASCII; when not, what was put is not the text's
     * UTF-8. A String or StringBuilder hands its characters over in bulk, and the loop over them
     * has no branch, where asking for each character went through the interface every time.
     */
    boolean putAscii(CharSequence text, int len) {
        ensure(len);
        if (chars.length < len) chars = new char[Math.max(len, chars.length * 2)];
        char[] cs = chars;
        if (text instanceof String s) {
            s.getChars(0, len, cs, 0);
        } else if (text instanceof StringBuilder sb) {
            sb.getChars(0, len, cs, 0);
        } else {
            for (int k = 0; k < len; k++) cs[k] = text.charAt(k);
        }
        byte[] b = bytes;
        int any = 0;
        for (int k = 0; k < len; k++) {
            char c = cs[k];
            any |= c;
            b[k] = (byte) c;
        }
        return any < 0x80;
    }

    /** Appends text as UTF-8 at {@code at}, returning where it ends. */
    int putText(CharSequence text, int at) {
        ensure(at + Utf8Bytes.maxEncodedLength(text.length()));
        return at + Utf8Bytes.encode(text, 0, text.length(), bytes, at);
    }
}
