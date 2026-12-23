package org.gorpipe.gornew;

import org.gorpipe.gornew.parser.QueryParser;
import org.junit.Test;

import java.lang.reflect.Method;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class UrlRoutingTest {

    @Test
    public void splitOnPipePreservesUrlScheme() throws Exception {
        Method m = QueryParser.class.getDeclaredMethod("splitOnPipe", String.class);
        m.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<String> parts = (List<String>) m.invoke(null, "gor s3://bucket/path | top 2 | where Chrom = 'chr1'");
        assertEquals(3, parts.size());
        assertEquals("gor s3://bucket/path ", parts.get(0));
        assertTrue(parts.get(1).trim().startsWith("top"));
        assertTrue(parts.get(2).trim().startsWith("where"));
    }

    @Test
    public void splitOnPipeHandlesHttpUrl() throws Exception {
        Method m = QueryParser.class.getDeclaredMethod("splitOnPipe", String.class);
        m.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<String> parts = (List<String>) m.invoke(null, "gor http://example.com/foo.gor | top 5");
        assertEquals(2, parts.size());
        assertTrue(parts.get(0).contains("http://example.com/foo.gor"));
    }
}
