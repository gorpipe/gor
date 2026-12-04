package org.gorpipe.gornew.adapters.scalabridge;

import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.execution.StdoutSink;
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

import static org.junit.Assert.assertEquals;

/**
 * VARJOIN, unless its native form is asked for, runs on old gorpipe and answers as it does: the
 * same variant joined, not every right row whose span covers the left one, and old gorpipe's
 * options honoured. The cases are the ones gornew's own VARJOIN gets wrong: a different allele at
 * the same position, a position inside an insertion or a deletion, and every option tried.
 */
public class VarJoinOnOldGorpipeTest {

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
        for (String options : List.of("", "-r ", "-l ", "-l -e NA ", "-i ", "-n ", "-ic ", "-ir ",
                "-rprefix X ")) {
            String q = "gor l.gor | varjoin " + options + "r.gor";
            String old = old(root, q);
            for (String model : List.of("heap", "arrow", "line")) {
                String got = gornew(root, q, model);
                if (!got.equals(old)) differences.add(q + " [" + model + "]:\n" + got + "expected:\n" + old);
            }
        }
        assertEquals(String.join("\n", differences), 0, differences.size());
    }

    private static String gornew(Path root, String q, String model) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (SimpleContext ctx = new SimpleContext(root, 1, "varjoin-old")) {
            ctx.setRowModel(RowModels.require(model));
            new ScriptExecutor(ctx).run(q, new StdoutSink(new PrintStream(bytes, true, StandardCharsets.UTF_8)));
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }

    private static String old(Path root, String q) {
        String text = gorsat.TestUtils.runGorPipe(q, root.toString(), false, "");
        return text.replaceFirst("^#", "");
    }
}
