package org.gorpipe.gornew;

import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.script.ScriptExecutor;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * PARTGOR parity with old gorpipe. Old PARTGOR is a macro over a dictionary: it reads the
 * bucket-to-tag mapping from the .gord, groups the tags into partitions, and expands a nested
 * query containing the {@code #{tags}} placeholder into one query per partition, each filtered
 * with {@code -f <tags>}.
 *
 * How tags are grouped into partitions changes only parallelism, never the rows produced — every
 * tag appears in exactly one partition either way — so these tests pin the results and the tag
 * filtering rather than the exact partition boundaries.
 */
public class PartGorCompatTest {

    private Path dir;
    private Path gord;

    @Before
    public void setUp() throws Exception {
        dir = Files.createTempDirectory("partgor-");
        // Four data files, two buckets, one tag each. A dictionary's rows carry their tag in a
        // Source column, as old gorpipe reads them; a bucket holds its files' rows so tagged, and
        // is read in their place when all its tags are asked for.
        write("a.gor", "chr1\t100\ta");
        write("b.gor", "chr1\t200\tb");
        write("c.gor", "chr2\t100\tc");
        write("d.gor", "chr2\t200\td");
        Files.writeString(dir.resolve("bucket1"), "#Chrom\tPos\tTag\tSource\nchr1\t100\ta\tpn1\nchr1\t200\tb\tpn2\n");
        Files.writeString(dir.resolve("bucket2"), "#Chrom\tPos\tTag\tSource\nchr2\t100\tc\tpn3\nchr2\t200\td\tpn4\n");
        gord = dir.resolve("d.gord");
        Files.writeString(gord, String.join("\n",
                "a.gor|bucket1\tpn1",
                "b.gor|bucket1\tpn2",
                "c.gor|bucket2\tpn3",
                "d.gor|bucket2\tpn4") + "\n");
    }

    @After
    public void tearDown() throws Exception {
        if (dir == null) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted((a, b) -> b.getNameCount() - a.getNameCount()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (Exception ignored) {}
            });
        }
    }

    private void write(String name, String row) throws Exception {
        Files.writeString(dir.resolve(name), "#Chrom\tPos\tTag\n" + row + "\n");
    }

    @Test
    public void partgorCoversEveryTagExactlyOnce() {
        List<String> rows = run("partgor -dict " + gord + " <(gor " + gord + " -f #{tags})");
        assertEquals(4, rows.size());
        assertTrue(rows.contains("chr1\t100\ta\tpn1"));
        assertTrue(rows.contains("chr1\t200\tb\tpn2"));
        assertTrue(rows.contains("chr2\t100\tc\tpn3"));
        assertTrue(rows.contains("chr2\t200\td\tpn4"));
    }

    @Test
    public void partsOptionDoesNotChangeTheRows() {
        List<String> one = run("partgor -dict " + gord + " -parts 1 <(gor " + gord + " -f #{tags})");
        List<String> four = run("partgor -dict " + gord + " -parts 4 <(gor " + gord + " -f #{tags})");
        assertEquals(4, one.size());
        assertEquals(one.size(), four.size());
        assertTrue(four.containsAll(one));
    }

    @Test
    public void partsizeOptionDoesNotChangeTheRows() {
        List<String> rows = run("partgor -dict " + gord + " -partsize 1 <(gor " + gord + " -f #{tags})");
        assertEquals(4, rows.size());
    }

    @Test
    public void tagFilterRestrictsToTheSelectedTags() {
        List<String> rows = run("partgor -dict " + gord + " -f pn1,pn3 <(gor " + gord + " -f #{tags})");
        assertEquals(2, rows.size());
        assertTrue(rows.contains("chr1\t100\ta\tpn1"));
        assertTrue(rows.contains("chr2\t100\tc\tpn3"));
    }

    @Test
    public void downstreamStepsApplyToTheWholeResult() {
        List<String> rows = run("partgor -dict " + gord + " <(gor " + gord + " -f #{tags}) | top 2");
        assertEquals(2, rows.size());
    }

    @Test
    public void unknownTagInFilterIsRejected() {
        try {
            run("partgor -dict " + gord + " -f pn1,nosuchtag <(gor " + gord + " -f #{tags})");
            fail("expected an error for a tag that is not in the dictionary");
        } catch (Exception e) {
            assertTrue(message(e).toLowerCase().contains("nosuchtag"));
        }
    }

    @Test
    public void missingDictionaryOptionIsRejected() {
        try {
            run("partgor <(gor " + gord + " -f #{tags})");
            fail("expected an error when -dict is missing");
        } catch (Exception e) {
            assertTrue(message(e).toLowerCase().contains("dict"));
        }
    }

    @Test
    public void nonNestedInputIsRejected() {
        try {
            run("partgor -dict " + gord + " " + gord);
            fail("expected an error when the input is not a nested query");
        } catch (Exception e) {
            assertTrue(message(e).toLowerCase().contains("nested"));
        }
    }

    @Test
    public void nestedQueryWithoutTagsPlaceholderIsRejected() {
        try {
            run("partgor -dict " + gord + " <(gor " + gord + ")");
            fail("expected an error when the nested query has no #{tags}");
        } catch (Exception e) {
            assertTrue(message(e).contains("#{tags}"));
        }
    }

    @Test
    public void onlyOneSplitMethodIsAllowed() {
        try {
            run("partgor -dict " + gord + " -parts 2 -partsize 2 <(gor " + gord + " -f #{tags})");
            fail("expected an error when more than one split method is given");
        } catch (Exception e) {
            assertTrue(message(e).toLowerCase().contains("split"));
        }
    }

    @Test
    public void deletedDictionaryEntriesAreSkipped() throws Exception {
        Files.writeString(gord, String.join("\n",
                "a.gor|bucket1\tpn1",
                "b.gor|D|bucket1\tpn2",
                "c.gor|bucket2\tpn3") + "\n");
        List<String> rows = run("partgor -dict " + gord + " <(gor " + gord + " -f #{tags})");
        assertEquals(2, rows.size());
        assertTrue(rows.contains("chr1\t100\ta\tpn1"));
        assertTrue(rows.contains("chr2\t100\tc\tpn3"));
    }

    // --- helpers ---

    private static String message(Throwable e) {
        StringBuilder sb = new StringBuilder();
        for (Throwable c = e; c != null; c = c.getCause()) {
            sb.append(c.getMessage()).append(" | ");
            if (c.getCause() == c) break;
        }
        return sb.toString();
    }

    private List<String> run(String query) {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        try (SimpleContext ctx = new SimpleContext(dir, 1, "partgor-compat")) {
            new ScriptExecutor(ctx).run(query, new org.gorpipe.gornew.execution.StdoutSink(
                    new PrintStream(buf, true, StandardCharsets.UTF_8)));
        }
        List<String> out = new ArrayList<>();
        boolean first = true;
        for (String line : buf.toString(StandardCharsets.UTF_8).split("\n", -1)) {
            if (line.isEmpty()) continue;
            // The sink writes the column header first, without a leading '#'.
            if (first) { first = false; continue; }
            out.add(line);
        }
        return out;
    }
}
