package org.gorpipe.gornew;

import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.script.ScriptExecutor;
import org.gorpipe.gornew.sources.NativeSchemaInference;
import org.junit.After;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Regression tests for the CREATE result cache. The cache file was written with a bare column
 * header and no ##types pragma, so a cache hit re-inferred every column as STRING while a cache
 * miss used the planned schema — the same CREATE produced a DOUBLE column on its first run and a
 * STRING column on its second. The file was also written in place, so a crash mid-write left a
 * truncated file that every later run treated as a valid hit.
 */
public class CreateCacheSchemaTest {

    private Path src;
    private Path cacheDir;

    @After
    public void tearDown() throws Exception {
        if (src != null) Files.deleteIfExists(src);
        if (cacheDir != null) {
            try (Stream<Path> walk = Files.walk(cacheDir)) {
                walk.sorted((a, b) -> b.getNameCount() - a.getNameCount()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }
    }

    private void setUpFiles() throws Exception {
        src = Files.createTempFile("cache-src-", ".gor");
        Files.writeString(src, "#Chrom\tPos\tVal\nchr1\t100\tX\nchr1\t200\tY\n");
        cacheDir = Files.createTempDirectory("cache-schema-");
    }

    @Test
    public void cacheFileCarriesTypesSoAHitSeesTheSameSchema() throws Exception {
        setUpFiles();
        String script = "create foo = gor " + src + " | calc score Pos * 2.0; gor [foo]";

        List<String> first = run(script, "run1");
        Path cacheFile = onlyCacheFile();

        // The materialized file must declare its types, or reading it back loses them.
        NativeSchemaInference.SchemaResult result;
        try (BufferedReader r = Files.newBufferedReader(cacheFile, StandardCharsets.UTF_8)) {
            result = NativeSchemaInference.readSchema(r);
        }
        assertEquals(2, result.headerLines());
        int scoreIdx = result.schema().indexOf("score");
        assertTrue("score column missing from cache file", scoreIdx >= 0);
        assertEquals("a calc'd numeric column must survive the cache round-trip as DOUBLE",
                DataType.DOUBLE, result.schema().field(scoreIdx).type());

        // And the cache hit must produce byte-identical output to the cache miss.
        List<String> second = run(script, "run2");
        assertEquals(first, second);
        assertEquals(cacheFile, onlyCacheFile());
    }

    @Test
    public void intColumnsAlsoSurviveTheCacheRoundTrip() throws Exception {
        setUpFiles();
        String script = "create foo = gor " + src + " | calc doubled Pos + Pos; gor [foo]";
        List<String> first = run(script, "run1");

        NativeSchemaInference.SchemaResult result;
        try (BufferedReader r = Files.newBufferedReader(onlyCacheFile(), StandardCharsets.UTF_8)) {
            result = NativeSchemaInference.readSchema(r);
        }
        assertEquals(DataType.INT, result.schema().field(result.schema().indexOf("Pos")).type());
        assertEquals(DataType.INT, result.schema().field(result.schema().indexOf("doubled")).type());

        assertEquals(first, run(script, "run2"));
    }

    /**
     * A CREATE that dies partway through must not leave a file behind that later runs treat as a
     * complete cached result.
     */
    @Test
    public void failedCreateLeavesNoCacheFile() throws Exception {
        cacheDir = Files.createTempDirectory("cache-fail-");
        src = Files.createTempFile("cache-bad-", ".gor");
        // Declared INT, but the second row holds text. Reading it as a number is what fails, and
        // the CREATE has to read it as one for this to be a failing CREATE at all: the readers
        // keep a numeric column's text until something asks for a number, so a value nobody
        // computes on passes straight through — which is what old gorpipe does with it too.
        Files.writeString(src, "##types:S,I,I\n#Chrom\tPos\tN\nchr1\t100\t7\nchr1\t200\tnotanint\n");

        String script = "create foo = gor " + src + " | calc D N * 2; gor [foo]";
        try {
            run(script, "boom");
            fail("expected the bad row to fail the CREATE");
        } catch (Exception expected) {
            // fall through
        }

        try (Stream<Path> files = Files.list(cacheDir)) {
            List<Path> left = files.toList();
            assertTrue("a failed CREATE left files behind: " + left, left.isEmpty());
        }
    }

    // --- helpers ---

    private Path onlyCacheFile() throws Exception {
        try (Stream<Path> files = Files.list(cacheDir)) {
            List<Path> gor = files.filter(p -> p.toString().endsWith(".gor")).toList();
            assertEquals("expected exactly one cache file, found " + gor, 1, gor.size());
            return gor.get(0);
        }
    }

    private List<String> run(String script, String queryId) throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        SimpleContext ctx = new SimpleContext(Paths.get(".").toAbsolutePath().normalize(), 1, queryId);
        ctx.setCacheDir(cacheDir);
        try (ctx) {
            new ScriptExecutor(ctx).run(script, new org.gorpipe.gornew.execution.StdoutSink(
                    new PrintStream(buf, true, StandardCharsets.UTF_8)));
        }
        List<String> out = new ArrayList<>();
        for (String line : buf.toString(StandardCharsets.UTF_8).split("\n", -1)) {
            if (!line.isEmpty()) out.add(line);
        }
        assertNotNull(out);
        return out;
    }
}
