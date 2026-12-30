package org.gorpipe.gornew.oldgor;

import org.junit.Test;

import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** A row's text is put as bytes in bulk, and only ASCII text is taken as its own UTF-8. */
public class RowBytesTest {

    @Test
    public void asciiTextOfEveryKindIsPutAsItsBytes() {
        String text = "chr1\t100\tA\tsome text\t";
        for (CharSequence cs : new CharSequence[]{text, new StringBuilder(text), CharBuffer.wrap(text)}) {
            RowBytes out = new RowBytes();
            assertTrue(cs.getClass().getSimpleName(), out.putAscii(cs, cs.length()));
            assertEquals(text, new String(out.bytes, 0, text.length(), StandardCharsets.US_ASCII));
        }
    }

    @Test
    public void textPastAsciiIsNotTakenAsBytes() {
        // Latin-1, a character whose low byte is ASCII, and one past the BMP.
        for (String text : new String[]{"chr1\t1\tGén", "chr1\t1\tŁx", "chr1\t1\t😀"}) {
            for (CharSequence cs : new CharSequence[]{text, new StringBuilder(text), CharBuffer.wrap(text)}) {
                assertFalse(text, new RowBytes().putAscii(cs, cs.length()));
            }
        }
    }

    @Test
    public void aLongRowGrowsTheBuffers() {
        String text = "x".repeat(10_000);
        RowBytes out = new RowBytes();
        assertTrue(out.putAscii(text, text.length()));
        assertEquals(text, new String(out.bytes, 0, text.length(), StandardCharsets.US_ASCII));
    }
}
