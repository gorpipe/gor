package org.gorpipe.gornew.arrow;

import org.apache.arrow.memory.ArrowBuf;

/**
 * Reaches the UTF-8 conversion from a test, which lives in another package.
 *
 * The malformed-input behaviour is worth pinning directly rather than only through a query, since
 * no file gornew writes can produce it.
 */
public final class ArrowTestAccess {

    private ArrowTestAccess() {}

    public static void append(ArrowBuf buf, int from, int to, StringBuilder sb) {
        Utf8.append(buf, from, to, sb);
    }

    public static int charLength(ArrowBuf buf, int from, int to) {
        return Utf8.charLength(buf, from, to);
    }
}
