package org.gorpipe.gornew;

import org.gorpipe.gor.binsearch.GorIndexType;
import org.gorpipe.gor.binsearch.GorZipLexOutputStream;
import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.execution.StdoutSink;
import org.gorpipe.gornew.script.ScriptExecutor;
import org.gorpipe.gornew.sources.GorzNativeDataSource;
import org.gorpipe.gornew.sources.TsvFileDataSource;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.TreeSet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * A range over a chromosome the file does not hold reads next to nothing.
 *
 * PGOR makes a partition for every chromosome of the build, and a file seldom holds them all. The
 * seek lands where an absent chromosome would be, and the reader used to pass over every row
 * after it as not yet in range, to the end of the file — a partition per absent chromosome, each
 * reading much of the file: a million-row file read twelve and a half million lines under PGOR.
 * Files are in the text order of their chromosome names, as old gorpipe's seek and GORZ writer
 * take them to be, so a row there whose chromosome sorts later means there is none.
 *
 * Random files hold random subsets of chromosomes, with rows of random widths so the bisection
 * lands differently each time; every range is checked against filtering the rows directly.
 */
public class RangeOverAbsentChromosomesTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final List<String> BUILD = new ArrayList<>(new TreeSet<>(List.of(
            "chr1", "chr2", "chr3", "chr4", "chr5", "chr6", "chr7", "chr8", "chr9", "chr10", "chr11",
            "chr12", "chr13", "chr14", "chr15", "chr16", "chr17", "chr18", "chr19", "chr20", "chr21",
            "chr22", "chrX", "chrY", "chrM")));

    @Test
    public void everyRangeAnswersAsFilteringDoesAndAnAbsentOneReadsNothing() throws IOException {
        Random rnd = new Random(11);
        for (int file = 0; file < 12; file++) {
            Path root = tmp.newFolder("f" + file).toPath();
            List<String[]> rows = new ArrayList<>();
            for (String chrom : BUILD) {
                if (rnd.nextInt(3) != 0) continue;
                int n = 1 + rnd.nextInt(400);
                int pos = 0;
                for (int i = 0; i < n; i++) {
                    pos += 1 + rnd.nextInt(50);
                    rows.add(new String[]{chrom, Integer.toString(pos), "x".repeat(1 + rnd.nextInt(120))});
                }
            }
            if (rows.isEmpty()) continue;
            StringBuilder text = new StringBuilder("#Chrom\tPos\tV\n");
            for (String[] r : rows) text.append(String.join("\t", r)).append('\n');
            Files.writeString(root.resolve("in.gor"), text);
            writeGorz(root.resolve("in.gorz"), rows);

            List<String> ranges = new ArrayList<>(BUILD);
            ranges.addAll(List.of("chr0", "chrZ", "chr10a", "chr"));
            for (String chrom : BUILD) ranges.add(chrom + ":100-400");
            for (String range : ranges) {
                String chrom = range.contains(":") ? range.substring(0, range.indexOf(':')) : range;
                int from = range.contains(":") ? 100 : 0;
                int to = range.contains(":") ? 400 : Integer.MAX_VALUE;
                StringBuilder expected = new StringBuilder("Chrom\tPos\tV\n");
                int matches = 0;
                for (String[] r : rows) {
                    int pos = Integer.parseInt(r[1]);
                    if (r[0].equals(chrom) && pos >= from && pos <= to) {
                        expected.append(String.join("\t", r)).append('\n');
                        matches++;
                    }
                }
                for (String ext : List.of("gor", "gorz")) {
                    TsvFileDataSource.resetLinesRead();
                    assertEquals("file " + file + " -p " + range + " ." + ext, expected.toString(),
                            run(root, "gor -p " + range + " in." + ext));
                    if (ext.equals("gor")) {
                        // The rows of the range, the row after it, and the line or two before it
                        // the bisection may land on.
                        long read = TsvFileDataSource.linesRead();
                        assertTrue("file " + file + " -p " + range + " read " + read + " lines for "
                                + matches + " rows", read <= matches + 3);
                    }
                }
            }

            // PGOR over the file reads it about once, not once per absent chromosome.
            TsvFileDataSource.resetLinesRead();
            assertEquals(rows.size() + 1, run(root, "pgor in.gor").split("\n").length);
            assertTrue("PGOR read " + TsvFileDataSource.linesRead() + " lines of " + rows.size(),
                    TsvFileDataSource.linesRead() <= rows.size() + 2L * BUILD.size());
        }
    }

    @Test
    public void anAbsentChromosomeInflatesNoBlockOfAGorz() throws IOException {
        Path root = tmp.newFolder("blocks").toPath();
        List<String[]> rows = new ArrayList<>();
        for (String chrom : List.of("chr1", "chr2", "chr3")) {
            for (int i = 1; i <= 20_000; i++) rows.add(new String[]{chrom, Integer.toString(i), "v" + i});
        }
        writeGorz(root.resolve("in.gorz"), rows);
        for (String absent : List.of("chr10", "chr15", "chr0", "chrX")) {
            GorzNativeDataSource.resetBlocksDecompressed();
            assertEquals("Chrom\tPos\tV\n", run(root, "gor -p " + absent + " in.gorz"));
            assertEquals(absent, 0, GorzNativeDataSource.blocksDecompressed());
        }
    }

    private static void writeGorz(Path out, List<String[]> rows) throws IOException {
        try (GorZipLexOutputStream w = new GorZipLexOutputStream(
                out.toString(), false, false, false, false, GorIndexType.NONE)) {
            w.setHeader("Chrom\tPos\tV");
            for (String[] r : rows) w.write(String.join("\t", r));
        }
    }

    private static String run(Path root, String q) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (SimpleContext ctx = new SimpleContext(root, 2, "ranges")) {
            ctx.setRowModel(RowModels.require("heap"));
            new ScriptExecutor(ctx).run(q, new StdoutSink(new PrintStream(bytes, true, StandardCharsets.UTF_8)));
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }
}
