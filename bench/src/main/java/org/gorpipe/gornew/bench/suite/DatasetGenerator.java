package org.gorpipe.gornew.bench.suite;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.planner.QueryPlanner;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * Writes the benchmark datasets.
 *
 * Every shape carries the same seven core columns — Chrom, Pos, Ref, Alt, Gene, Count, Val — so one
 * query runs against all of them and the difference in the numbers is a difference in the data
 * rather than in the query. What varies is the property being probed:
 *
 * <ul>
 *   <li><b>uniform</b> — the easy case: narrow, dense, ASCII, evenly spread group keys.</li>
 *   <li><b>wide</b> — 40 columns, so per-column overhead and projection pruning show up.</li>
 *   <li><b>nullheavy</b> — a third of the cells empty, which exercises the validity bitmaps and
 *       the null branches that dense data never reaches.</li>
 *   <li><b>unicode</b> — text outside ASCII, which is the one thing that defeats the byte-for-byte
 *       string paths in both the Arrow builder and the Arrow writer.</li>
 *   <li><b>longstrings</b> — 200-character values, where the cost is the bytes rather than the
 *       row count, and where a model that copies strings pays most.</li>
 *   <li><b>skewed</b> — nine rows in ten share one group key, so aggregation degenerates to a
 *       single accumulator and hash distribution stops helping.</li>
 *   <li><b>awkward</b> — the cells real files have and generated ones do not: one in seven a
 *       number column holds {@code NA}, a list such as {@code 3,4}, padding, {@code inf} or
 *       {@code NaN}, or is empty; a Gene is now and then empty, a list, padded, or has bytes that
 *       are not UTF-8; every line ends CRLF; and there is no {@code ##types} line, so each engine
 *       works out the types itself. Both engines read every variant, so a case run over it is a
 *       parity check on them as much as a measurement.</li>
 *   <li><b>buckets</b> — CSVSEL's horizontal layout: each position has a row for each of ten
 *       buckets of a hundred tags, its {@code values} a character a tag; one position in twenty
 *       lacks a bucket, whose tags are then unknown. The tags and their buckets are in
 *       {@value #TAG_BUCKETS}, a selection of every fourth in {@value #TAGS}.</li>
 * </ul>
 *
 * Generation is seeded per shape, so the same row count always produces byte-identical files and a
 * measurement can be repeated. The datasets are large and derivable, so they are built into
 * {@code build/data} rather than committed.
 *
 * Only chr1..chr9 and chrX are used: those ten names sort the same way numerically and
 * lexicographically, so no dataset depends on which convention the engine follows.
 */
public final class DatasetGenerator {

    /** The shapes the corpus can ask for. */
    public static final List<String> SHAPES =
            List.of("uniform", "wide", "nullheavy", "unicode", "longstrings", "skewed", "segments", "awkward",
                    "buckets");

    /** The formats a shape is materialized in. */
    public static final List<String> FORMATS = List.of("gor", "gorz", "arrow");

    private static final List<String> CHROMS =
            List.of("chr1", "chr2", "chr3", "chr4", "chr5", "chr6", "chr7", "chr8", "chr9", "chrX");

    private static final String[] BASES = {"A", "C", "G", "T"};

    /** Extra columns beyond the core seven, per shape. */
    private static final int WIDE_EXTRA = 33;

    private final Path dir;
    private final int rows;

    public DatasetGenerator(Path dir, int rows) {
        this.dir = dir;
        this.rows = rows;
    }

    /** The directory holding the datasets for this row count. */
    public Path dataDir() {
        return dir;
    }

    /** The file name a variant reads, which is what {@code ${DS}} expands to. */
    public static String fileName(String shape, String format) {
        return shape + "." + format;
    }

    /**
     * Materializes every shape in every format, skipping what is already there.
     *
     * @return the paths written or found, in order
     */
    public List<Path> generate(List<String> shapes, List<String> formats) {
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to create " + dir, e);
        }
        List<Path> out = new ArrayList<>();
        Path lookup = dir.resolve(LOOKUP);
        if (!Files.exists(lookup)) writeLookup(lookup);
        out.add(lookup);
        if (shapes.contains("buckets")) {
            Path tagBuckets = dir.resolve(TAG_BUCKETS);
            Path tags = dir.resolve(TAGS);
            if (!Files.exists(tagBuckets) || !Files.exists(tags)) writeTags(tagBuckets, tags);
            out.add(tagBuckets);
            out.add(tags);
        }
        for (String shape : shapes) {
            Path text = dir.resolve(fileName(shape, "gor"));
            if (!Files.exists(text)) writeText(shape, text);
            out.add(text);
            for (String format : formats) {
                if (format.equals("gor")) continue;
                Path derived = dir.resolve(fileName(shape, format));
                if (!Files.exists(derived)) convert(text, derived);
                out.add(derived);
            }
        }
        return out;
    }

    /** The lookup file MAP cases read, in the data directory beside the datasets. */
    public static final String LOOKUP = "genes.tsv";

    /** The tags of the buckets shape, and the bucket each is in, in the order of its values. */
    public static final String TAG_BUCKETS = "tagbuckets.tsv";
    /** The tags a CSVSEL case selects: every fourth, in an order other than the buckets'. */
    public static final String TAGS = "tags.tsv";

    private static final int BUCKETS = 10;
    private static final int BUCKET_SIZE = 100;

    private static void writeTags(Path tagBuckets, Path tags) {
        try (BufferedWriter b = Files.newBufferedWriter(tagBuckets, StandardCharsets.UTF_8);
             BufferedWriter t = Files.newBufferedWriter(tags, StandardCharsets.UTF_8)) {
            b.write("#PN\tbucket\n");
            t.write("#PN\n");
            for (int i = 0; i < BUCKETS * BUCKET_SIZE; i++) {
                b.write("T" + i + "\tb" + (i / BUCKET_SIZE) + "\n");
            }
            // Backwards, so the output's order is not the buckets'.
            for (int i = BUCKETS * BUCKET_SIZE - 1; i >= 0; i -= 4) t.write("T" + i + "\n");
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write " + tagBuckets, e);
        }
    }

    /**
     * A lookup of the genes the datasets draw from: GENE0 to GENE4999, every seventh left out so
     * that some rows find nothing, with a text and a number column. Every fiftieth gene has a
     * second line, whose values MAP joins to the first's with commas.
     */
    private static void writeLookup(Path path) {
        try (BufferedWriter w = Files.newBufferedWriter(path, StandardCharsets.UTF_8)) {
            w.write("#Gene\tDesc\tLen\n");
            for (int i = 0; i < 5000; i++) {
                if (i % 7 == 0) continue;
                w.write("GENE" + i + "\tdesc_gene" + i + "\t" + (i * 13) + "\n");
                if (i % 50 == 1) w.write("GENE" + i + "\talt_gene" + i + "\t" + (i * 7) + "\n");
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write " + path, e);
        }
    }

    // -----------------------------------------------------------------------
    // Text generation
    // -----------------------------------------------------------------------

    private void writeText(String shape, Path path) {
        if (shape.equals("awkward")) {
            writeAwkward(path);
            return;
        }
        if (shape.equals("buckets")) {
            writeBuckets(path);
            return;
        }
        Random rnd = new Random(seedFor(shape));
        List<String> names = columnNames(shape);
        String types = typeCodes(shape);
        // Positions climb within a chromosome and restart at the next one, so the file is in
        // genomic order without the generator having to sort anything.
        int perChrom = Math.max(1, rows / CHROMS.size());
        try (BufferedWriter w = Files.newBufferedWriter(path, StandardCharsets.UTF_8)) {
            // Pragma above the header, the order both engines read: old gorpipe takes the first
            // '#' line as the header and would parse a pragma below it as a data row.
            w.write("##types:");
            w.write(types);
            w.write('\n');
            w.write('#');
            w.write(String.join("\t", names));
            w.write('\n');
            StringBuilder line = new StringBuilder();
            int written = 0;
            for (String chrom : CHROMS) {
                int pos = 1000;
                for (int i = 0; i < perChrom && written < rows; i++, written++) {
                    pos += 1 + rnd.nextInt(200);
                    line.setLength(0);
                    appendRow(line, shape, chrom, pos, written, rnd);
                    line.append('\n');
                    w.append(line);
                }
            }
            // Any remainder from the integer division lands on the last chromosome.
            String last = CHROMS.get(CHROMS.size() - 1);
            int pos = 1_000_000;
            while (written < rows) {
                pos += 1 + rnd.nextInt(200);
                line.setLength(0);
                appendRow(line, shape, last, pos, written, rnd);
                line.append('\n');
                w.append(line);
                written++;
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write " + path, e);
        }
    }

    /** Stands in a generated line for a byte that is not UTF-8, 0xFF, written as that byte. */
    private static final char NOT_UTF8 = '\u0001';

    /** The awkward shape: written as bytes, since some of its cells are not UTF-8. */
    private void writeAwkward(Path path) {
        Random rnd = new Random(seedFor("awkward"));
        int perChrom = Math.max(1, rows / CHROMS.size());
        try (java.io.OutputStream out = new java.io.BufferedOutputStream(Files.newOutputStream(path), 1 << 16)) {
            write(out, "#Chrom\tPos\tRef\tAlt\tGene\tCount\tVal\r\n");
            StringBuilder line = new StringBuilder();
            int written = 0;
            for (int c = 0; c < CHROMS.size() && written < rows; c++) {
                String chrom = CHROMS.get(c);
                int pos = 1000;
                int last = c == CHROMS.size() - 1 ? rows : Math.min(rows, written + perChrom);
                for (; written < last; written++) {
                    pos += 1 + rnd.nextInt(200);
                    line.setLength(0);
                    line.append(chrom).append('\t').append(pos)
                            .append('\t').append(BASES[rnd.nextInt(4)])
                            .append('\t').append(BASES[rnd.nextInt(4)])
                            .append('\t').append(awkward(rnd, "GENE" + rnd.nextInt(5000),
                                    "", "NA", "GENE1,GENE2", " GENE3 ", "G" + NOT_UTF8 + "X"))
                            .append('\t').append(awkward(rnd, Integer.toString(rnd.nextInt(1000)),
                                    "NA", "", " 12 ", "3,4", "-5", "1e2", "inf"))
                            .append('\t').append(awkward(rnd, String.format(Locale.ROOT, "%.4f", rnd.nextDouble()),
                                    "NaN", "inf", "-Inf", "NA", "", "1e-3", " 0.5"))
                            .append("\r\n");
                    write(out, line);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write " + path, e);
        }
    }

    /** The buckets shape: a row a bucket at each position, a rows' worth in all. */
    private void writeBuckets(Path path) {
        Random rnd = new Random(seedFor("buckets"));
        int perChrom = Math.max(1, rows / CHROMS.size());
        try (BufferedWriter w = Files.newBufferedWriter(path, StandardCharsets.UTF_8)) {
            w.write("##types:S,I,S,S,S,S\n");
            w.write("#Chrom\tPos\tRef\tAlt\tbucket\tvalues\n");
            StringBuilder line = new StringBuilder();
            int written = 0;
            for (int c = 0; c < CHROMS.size() && written < rows; c++) {
                int last = c == CHROMS.size() - 1 ? rows : Math.min(rows, written + perChrom);
                int pos = 1000;
                while (written < last) {
                    pos += 1 + rnd.nextInt(200);
                    String ref = BASES[rnd.nextInt(4)];
                    String alt = BASES[rnd.nextInt(4)];
                    int missing = rnd.nextInt(20) == 0 ? rnd.nextInt(BUCKETS) : -1;
                    for (int b = 0; b < BUCKETS && written < last; b++) {
                        if (b == missing) continue;
                        line.setLength(0);
                        line.append(CHROMS.get(c)).append('\t').append(pos).append('\t').append(ref)
                                .append('\t').append(alt).append("\tb").append(b).append('\t');
                        for (int i = 0; i < BUCKET_SIZE; i++) line.append((char) ('0' + rnd.nextInt(4)));
                        line.append('\n');
                        w.append(line);
                        written++;
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write " + path, e);
        }
    }

    /** {@code usual} six times in seven, otherwise one of the odd cells. */
    private static String awkward(Random rnd, String usual, String... odd) {
        return rnd.nextInt(7) != 0 ? usual : odd[rnd.nextInt(odd.length)];
    }

    private static void write(java.io.OutputStream out, CharSequence text) throws IOException {
        byte[] b = text.toString().getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < b.length; i++) if (b[i] == NOT_UTF8) b[i] = (byte) 0xFF;
        out.write(b);
    }

    private void appendRow(StringBuilder line, String shape, String chrom, int pos, int row, Random rnd) {
        boolean nulls = shape.equals("nullheavy");
        line.append(chrom).append('\t').append(pos);
        if (shape.equals("segments")) {
            // A segment from after Pos to Stop, up to a thousand bases: with rows about a hundred
            // bases apart, each position lies in a handful of them.
            line.append('\t').append(pos + 1 + rnd.nextInt(1000));
            line.append('\t').append("GENE").append(rnd.nextInt(50));
            line.append('\t').append(rnd.nextInt(1000));
            return;
        }

        // Ref, Alt
        cell(line, nulls, rnd, () -> BASES[rnd.nextInt(4)]);
        cell(line, nulls, rnd, () -> BASES[rnd.nextInt(4)]);

        // Gene: the group key, evenly spread except in the skewed shape.
        cell(line, nulls, rnd, () -> shape.equals("skewed")
                ? (rnd.nextInt(10) == 0 ? "GENE" + rnd.nextInt(5000) : "GENE1")
                : "GENE" + rnd.nextInt(5000));

        // Count, Val
        cell(line, nulls, rnd, () -> Integer.toString(rnd.nextInt(1000)));
        cell(line, nulls, rnd, () -> String.format(Locale.ROOT, "%.4f", rnd.nextDouble()));

        switch (shape) {
            case "unicode" -> line.append('\t').append(unicodeNote(row));
            case "longstrings" -> line.append('\t').append(longNote(rnd));
            case "wide" -> {
                for (int c = 0; c < WIDE_EXTRA; c++) {
                    line.append('\t');
                    switch (c % 3) {
                        case 0 -> line.append("tag").append(rnd.nextInt(100));
                        case 1 -> line.append(rnd.nextInt(100000));
                        default -> line.append(String.format(Locale.ROOT, "%.3f", rnd.nextDouble()));
                    }
                }
            }
            default -> { /* core columns only */ }
        }
    }

    /** Appends one tab-separated cell, which in the null-heavy shape is empty a third of the time. */
    private static void cell(StringBuilder line, boolean nulls, Random rnd,
                             java.util.function.Supplier<String> value) {
        line.append('\t');
        if (nulls && rnd.nextInt(3) == 0) return;
        line.append(value.get());
    }

    /**
     * Text that is not ASCII, in several scripts and widths.
     *
     * Both the Arrow builder and the Arrow writer encode ASCII byte for byte and only fall back to
     * the UTF-8 encoder for anything else, so a benchmark over pure ASCII never measures the
     * fallback at all.
     */
    private static String unicodeNote(int row) {
        String[] notes = {"naïve variant", "Grüße", "変異体", "μταλλαγή", "вариант", "🧬 marker"};
        return notes[row % notes.length] + "-" + row;
    }

    private static String longNote(Random rnd) {
        StringBuilder sb = new StringBuilder(200);
        while (sb.length() < 200) {
            sb.append("annotation").append(rnd.nextInt(1000)).append(';');
        }
        return sb.substring(0, 200);
    }

    private static List<String> columnNames(String shape) {
        if (shape.equals("segments")) return List.of("Chrom", "Pos", "Stop", "Gene", "Count");
        List<String> names = new ArrayList<>(
                List.of("Chrom", "Pos", "Ref", "Alt", "Gene", "Count", "Val"));
        switch (shape) {
            case "unicode", "longstrings" -> names.add("Note");
            case "wide" -> {
                for (int c = 0; c < WIDE_EXTRA; c++) names.add("C" + c);
            }
            default -> { /* core columns only */ }
        }
        return names;
    }

    private static String typeCodes(String shape) {
        if (shape.equals("segments")) return "S,I,I,S,I";
        StringBuilder sb = new StringBuilder("S,I,S,S,S,I,D");
        switch (shape) {
            case "unicode", "longstrings" -> sb.append(",S");
            case "wide" -> {
                for (int c = 0; c < WIDE_EXTRA; c++) {
                    sb.append(',').append(switch (c % 3) {
                        case 0 -> 'S';
                        case 1 -> 'I';
                        default -> 'D';
                    });
                }
            }
            default -> { /* core columns only */ }
        }
        return sb.toString();
    }

    /** Fixed per shape, so a given row count always produces the same file. */
    private static long seedFor(String shape) {
        return 0x9E3779B97F4A7C15L ^ shape.hashCode();
    }

    // -----------------------------------------------------------------------
    // Format conversion, through the engine's own write path
    // -----------------------------------------------------------------------

    /**
     * Writes the .gor file out again in another format, using WRITE.
     *
     * The conversion goes through the engine rather than a separate encoder so that the fixtures
     * are exactly what gornew produces — including the detail that a .gorz carries no type
     * information, which is itself part of what the .gorz variants measure.
     */
    private void convert(Path text, Path target) {
        String query = "gor " + text.getFileName() + " | write " + target.getFileName();
        try (SimpleContext ctx = new SimpleContext(dir, 1, "bench-generate")) {
            var logical = new QueryParser(ctx).parse(query);
            PhysicalPlan physical = new QueryPlanner().plan(Optimizer.defaults().optimize(logical));
            try (CloseableBatchIterator it = physical.execute(ctx)) {
                while (it.hasNext()) it.next().close();
            }
        }
    }
}
