package org.gorpipe.gornew.oldgor;

import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.execution.StdoutSink;
import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.logical.VarJoin;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.script.ScriptExecutor;
import org.junit.BeforeClass;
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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * gornew's VARJOIN answers as old gorpipe's: the same variant joined, not every right row whose
 * span covers the left one, and old gorpipe's options honoured — natively for those gornew
 * implements, on old gorpipe for the rest.
 */
public class VarJoinOnOldGorpipeTest {

    /** The options gornew runs natively; each is checked to be. */
    private static final List<String> NATIVE_OPTIONS = List.of("", "-r ", "-l ", "-l -e NA ", "-r -l -e 0 ",
            "-i ", "-n ", "-ic ", "-rprefix X ", "-r -rprefix X ", "-span 0 ", "-span 7 ", "-maxseg 10 ",
            "-maxseg 0 -span 0 ", "-norm ", "-norm -nonorm ", "-as 1 ", "-as 2 ", "-l -i ", "-n -r ",
            "-refl Ref -altr Alt ", "-ir ", "-ir -norm ", "-ir -rprefix X ", "-xl Ref -xr Ref ",
            "-xl Ref -xr Ref -xcis ", "-l -r -xl Ref,Alt -xr Ref,Alt -xcis ", "-ic -xl Ref -xr Ref ");

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @BeforeClass
    public static void oldEngine() {
        OldEngineTestSupport.ensureOldEngineReady();
    }

    @Test
    public void varjoinAnswersAsOldGorpipeUnderEveryModel() throws IOException {
        Path root = tmp.newFolder().toPath();
        Files.writeString(root.resolve("l.gor"), "#Chrom\tPos\tRef\tAlt\tL\n"
                + "chr1\t100\tA\tC\tsame\n"
                + "chr1\t200\tA\tG\tdiffalt\n"
                + "chr1\t302\tC\tT\tinsideIns\n"
                + "chr1\t401\tC\tT\tinsideDel\n"
                + "chr1\t500\tA\tC\tnoright\n"
                + "chr1\t600\tAT\tA\tdelsame\n");
        Files.writeString(root.resolve("r.gor"), "#Chrom\tPos\tRef\tAlt\tR\n"
                + "chr1\t100\tA\tC\tr_same\n"
                + "chr1\t200\tA\tT\tr_diffalt\n"
                + "chr1\t300\tA\tACGTA\tr_ins\n"
                + "chr1\t400\tACGT\tA\tr_del\n"
                + "chr1\t600\tAT\tA\tr_delsame\n");
        List<String> differences = new ArrayList<>();
        for (String option : NATIVE_OPTIONS) {
            compare(root, "gor l.gor | varjoin " + option + "r.gor", List.of(1024), differences);
        }
        // Pruned: only some columns go on, so the sources deliver fewer, and the answer is the same.
        for (String q : List.of("gor l.gor | varjoin -r r.gor | select Chrom,Pos,R",
                "gor l.gor | varjoin r.gor | select Chrom,Pos,Posx,R",
                "gor l.gor | varjoin -ic r.gor | select Chrom,Pos,OverlapCount",
                "gor l.gor | varjoin -n r.gor | select Chrom,Pos,L")) {
            compare(root, q, List.of(1024), differences);
        }
        assertEquals(String.join("\n", differences), 0, differences.size());
    }

    /**
     * Random variants, many of them the same variant written differently, over chromosomes only
     * one side has, with gaps wider than VARJOIN looks back, Refs longer than it looks back, and
     * alleles in lower case; joined under every option gornew runs natively, every row model and
     * batch sizes that split the rows anywhere.
     */
    @Test
    public void randomVariantsJoinAsOnOldGorpipe() throws IOException {
        Random random = new Random(20261206L);
        List<String> differences = new ArrayList<>();
        int joined = 0;
        int leftRows = 0;
        for (int round = 0; round < 12 && differences.isEmpty(); round++) {
            Path root = tmp.newFolder().toPath();
            writeRandom(random, root);
            leftRows += Files.readAllLines(root.resolve("l.gor")).size() - 1;
            joined += old(root, "gor l.gor | varjoin r.gor").split("\n").length - 1;
            for (String option : NATIVE_OPTIONS) {
                String q = "gor l.gor | varjoin " + option + "r.gor";
                assertNative(root, q);
                compare(root, q, round == 0 ? List.of(1, 3, 1024) : List.of(1024), differences);
                if (differences.size() > 3) break;
            }
        }
        assertEquals(String.join("\n", differences), 0, differences.size());
        // Enough joined, and enough not, for the comparison to mean something.
        assertTrue(joined + " of " + leftRows, joined > leftRows / 5 && joined < leftRows);
    }

    /**
     * Ref and Alt found as old gorpipe finds them: by the other names it knows, by position when
     * no column has one of them, and by -ref and -alt naming columns elsewhere — and -r leaving
     * them out wherever they are.
     */
    @Test
    public void refAndAltColumnsAreFoundAsOldGorpipeFindsThem() throws IOException {
        Path root = tmp.newFolder().toPath();
        String[][] left = {{"100", "A", "C"}, {"200", "A", "G"}, {"599", "GAT", "GA"}, {"700", "c", "t"}};
        String[][] right = {{"100", "A", "C"}, {"200", "A", "T"}, {"600", "AT", "A"}, {"700", "C", "T"}};
        Files.writeString(root.resolve("named.gor"), variants("#Chrom\tPos\tInfo\tReference\tCall\tL\n", left,
                "i\t%2$s\t%3$s\tl%1$s"));
        Files.writeString(root.resolve("allele.gor"), variants("#Chrom\tPos\tTag\tRef\tAllele\tR\n", right,
                "t\t%2$s\t%3$s\tr%1$s"));
        Files.writeString(root.resolve("positional.gor"), variants("#Chrom\tPos\tA1\tA2\tR\n", right,
                "%2$s\t%3$s\tr%1$s"));
        Files.writeString(root.resolve("mine.gor"), variants("#Chrom\tPos\tX\tMyAlt\tY\tMyRef\n", right,
                "x\t%3$s\ty\t%2$s"));
        Files.writeString(root.resolve("minel.gor"), variants("#Chrom\tPos\tMyRef\tZ\tMyAlt\n", left,
                "%2$s\tz\t%3$s"));
        List<String> differences = new ArrayList<>();
        for (String option : List.of("", "-r ", "-l -r ")) {
            for (String q : List.of("gor named.gor | varjoin " + option + "allele.gor",
                    "gor named.gor | varjoin " + option + "positional.gor",
                    "gor minel.gor | varjoin " + option + "-ref MyRef -alt MyAlt mine.gor",
                    "gor named.gor | varjoin " + option + "-refr MyRef -altr MyAlt mine.gor")) {
                assertNative(root, q);
                compare(root, q, List.of(1024), differences);
            }
        }
        assertEquals(String.join("\n", differences), 0, differences.size());
    }

    private static String variants(String header, String[][] rows, String rest) {
        StringBuilder sb = new StringBuilder(header);
        for (String[] r : rows) {
            sb.append("chr1\t").append(r[0]).append('\t').append(String.format(rest, r[0], r[1], r[2])).append('\n');
        }
        return sb.toString();
    }

    /**
     * The right side read from other kinds of source — a .gorz old gorpipe wrote, a nested
     * query — which old gorpipe seeks and moves through differently.
     */
    @Test
    public void otherRightSourcesJoinAsOnOldGorpipe() throws IOException {
        Random random = new Random(7L);
        List<String> differences = new ArrayList<>();
        for (int round = 0; round < 6 && differences.isEmpty(); round++) {
            Path root = tmp.newFolder().toPath();
            writeRandom(random, root);
            gorsat.TestUtils.runGorPipe("gor r.gor | write r.gorz", root.toString(),
                    oldCache(root), false, "", new String[]{"test", "user_data", "result_cache"});
            for (String right : List.of("r.gorz", "<(gor r.gor)")) {
                for (String option : List.of("", "-maxseg 0 -span 0 ", "-l -r ")) {
                    String q = "gor l.gor | varjoin " + option + right;
                    compare(root, q, List.of(1024), differences);
                }
            }
        }
        assertEquals(String.join("\n", differences), 0, differences.size());
    }

    private static final String[] LEFT_CHROMS = {"chr1", "chr10", "chr2", "chr3"};
    private static final String[] RIGHT_CHROMS = {"chr1", "chr10", "chr2", "chr4"};

    private static void writeRandom(Random random, Path root) throws IOException {
        List<String[]> left = new ArrayList<>();
        List<String[]> right = new ArrayList<>();
        for (String chr : new String[]{"chr1", "chr10", "chr2", "chr3", "chr4"}) {
            boolean onLeft = List.of(LEFT_CHROMS).contains(chr);
            boolean onRight = List.of(RIGHT_CHROMS).contains(chr);
            int pos = 1 + random.nextInt(50);
            int n = 20 + random.nextInt(60);
            for (int i = 0; i < n; i++) {
                // Clusters of variants with gaps longer than VARJOIN reads back between them.
                pos += random.nextInt(10) == 0 ? 1100 + random.nextInt(3000) : random.nextInt(6);
                String ref = seq(random, random.nextInt(25) == 0 ? 1001 + random.nextInt(1500)
                        : 1 + random.nextInt(random.nextInt(4) == 0 ? 6 : 2));
                String alt = alt(random, ref);
                int side = random.nextInt(4);
                if (onLeft && side != 1) left.add(row(chr, pos, ref, alt, "L" + i, random));
                if (onRight && side != 0) {
                    if (random.nextBoolean()) {
                        right.add(row(chr, pos, ref, alt, "R" + i, random));
                    } else {
                        // The same deletion or insertion written one base earlier, with that base.
                        String before = seq(random, 1);
                        right.add(row(chr, Math.max(1, pos - 1), before + ref, before + alt, "R" + i, random));
                    }
                }
                if (onRight && random.nextInt(5) == 0) {
                    right.add(row(chr, pos + random.nextInt(4), seq(random, 1 + random.nextInt(2)),
                            seq(random, 1 + random.nextInt(3)), "X" + i, random));
                }
            }
        }
        Files.writeString(root.resolve("l.gor"), lines("#Chrom\tPos\tRef\tAlt\tL\tScore\n", left));
        Files.writeString(root.resolve("r.gor"), lines("#Chrom\tPos\tRef\tAlt\tR\tScore\n", right));
    }

    private static String[] row(String chr, int pos, String ref, String alt, String label, Random random) {
        if (random.nextInt(8) == 0) alt = alt.toLowerCase();
        if (random.nextInt(12) == 0) ref = ref.toLowerCase();
        return new String[]{chr, Integer.toString(pos), ref, alt, label, Integer.toString(random.nextInt(1000))};
    }

    private static String lines(String header, List<String[]> rows) {
        rows.sort((a, b) -> {
            int c = a[0].compareTo(b[0]);
            return c != 0 ? c : Integer.compare(Integer.parseInt(a[1]), Integer.parseInt(b[1]));
        });
        StringBuilder sb = new StringBuilder(header);
        for (String[] r : rows) sb.append(String.join("\t", r)).append('\n');
        return sb.toString();
    }

    private static String seq(Random random, int length) {
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) sb.append("ACGT".charAt(random.nextInt(4)));
        return sb.toString();
    }

    private static String alt(Random random, String ref) {
        String one = switch (random.nextInt(4)) {
            case 0 -> ref.substring(0, 1);                                      // a deletion
            case 1 -> ref + seq(random, 1 + random.nextInt(3));                 // an insertion
            case 2 -> seq(random, ref.length());                                // a substitution
            default -> seq(random, 1 + random.nextInt(3));
        };
        return random.nextInt(10) == 0 ? one + "," + seq(random, 1) : one;
    }

    private static void assertNative(Path root, String q) {
        try (SimpleContext ctx = new SimpleContext(root, 1, "varjoin-native")) {
            LogicalPlan plan = new QueryParser(ctx).parse(q);
            // -ir's rows are sorted after, as old gorpipe sorts them.
            if (plan instanceof org.gorpipe.gornew.logical.Sort sort) plan = sort.input();
            assertTrue(q + " runs natively: " + plan, plan instanceof VarJoin);
        }
    }

    private static void compare(Path root, String q, List<Integer> batchSizes, List<String> differences) {
        String old = old(root, q);
        for (String model : List.of("heap", "arrow", "line")) {
            for (int batch : batchSizes) {
                String got = gornew(root, q, model, batch);
                if (!got.equals(old)) {
                    differences.add(q + " [" + model + ", " + batch + "]:\n" + firstDifference(got, old));
                }
            }
        }
    }

    private static String firstDifference(String got, String expected) {
        String[] g = got.split("\n", -1);
        String[] e = expected.split("\n", -1);
        for (int i = 0; i < Math.max(g.length, e.length); i++) {
            String gi = i < g.length ? g[i] : "<none>";
            String ei = i < e.length ? e[i] : "<none>";
            if (!gi.equals(ei)) {
                return "line " + i + " (" + g.length + " vs " + e.length + " lines)\n got: " + gi + "\n old: " + ei;
            }
        }
        return "same lines?";
    }

    private static String gornew(Path root, String q, String model, int batch) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (SimpleContext ctx = new SimpleContext(root, 1, "varjoin-old")) {
            ctx.setRowModel(RowModels.require(model));
            ctx.setBatchSize(batch);
            new ScriptExecutor(ctx).run(q, new StdoutSink(new PrintStream(bytes, true, StandardCharsets.UTF_8)));
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }

    private static String old(Path root, String q) {
        String text = gorsat.TestUtils.runGorPipe(q, root.toString(),
                    oldCache(root), false, "", new String[]{"test", "user_data", "result_cache"});
        return text.replaceFirst("^#", "");
    }

    /** A cache folder for old gorpipe in the test's own folder, so it leaves nothing in the temp directory. */
    private static String oldCache(java.nio.file.Path root) {
        java.nio.file.Path dir = root.resolve(".old-cache");
        try {
            java.nio.file.Files.createDirectories(dir);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return dir.toString();
    }
}
