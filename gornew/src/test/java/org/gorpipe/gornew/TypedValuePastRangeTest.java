package org.gorpipe.gornew;

import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.execution.StdoutSink;
import org.gorpipe.gornew.script.ScriptExecutor;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.fail;

/**
 * A column's type, for a step that reads it as a number, is worked out from its first rows, as old
 * gorpipe works it out, and a later value past that type is never read as a different number.
 *
 * Arithmetic over a dense INT column took its operands as longs and cut the result back to an
 * int, so a value past an int's range came out of {@code I+1} as -1294967295 under the heap and
 * Arrow models, while the line model failed on it. Old gorpipe fails on it ("Number is too large
 * for Int"), and so does every model now. A {@code ##types} line only hints, as it does to old
 * gorpipe: a value in the rows looked at decides the type whatever the line says.
 */
public class TypedValuePastRangeTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void aValuePastAnIntAfterTheRowsLookedAtFailsUnderEveryModel() throws IOException {
        Path root = tmp.getRoot().toPath();
        StringBuilder text = new StringBuilder("#Chrom\tPos\tI\n");
        for (int i = 1; i <= 10_000; i++) text.append("chr1\t").append(i).append("\t5\n");
        text.append("chr1\t20000\t3000000000\n");
        Files.writeString(root.resolve("late.gor"), text);
        for (String model : RowModels.names()) {
            try {
                String out = run(root, model, "gor late.gor | calc x I+1 | where Pos > 9999");
                fail(model + " read the value as a different number: " + out);
            } catch (RuntimeException expected) {
                assertFalse(model, String.valueOf(expected.getMessage()).contains("-1294967295"));
            }
        }
    }

    @Test
    public void aTypesLineOnlyHintsAsItDoesToOldGorpipe() throws IOException {
        Path root = tmp.getRoot().toPath();
        Files.writeString(root.resolve("int.gor"),
                "##types:S,I,I\n#Chrom\tPos\tI\nchr1\t1\t3000000000\nchr1\t2\t5\n");
        Files.writeString(root.resolve("text.gor"), "##types:S,I,S\n#Chrom\tPos\tA\nchr1\t1\t5\n");
        Files.writeString(root.resolve("long.gor"), "##types:S,I,L\n#Chrom\tPos\tA\nchr1\t1\t2000000000\n");
        for (String model : RowModels.names()) {
            // Too large for the int the line says: a long, so I+1 is the number it should be.
            assertEquals(model, "Chrom\tPos\tI\tx\nchr1\t1\t3000000000\t3000000001\nchr1\t2\t5\t6\n",
                    run(root, model, "gor int.gor | calc x I+1"));
            // Numbers in a column the line calls text: a number.
            assertEquals(model, "Chrom\tPos\tA\tx\nchr1\t1\t5\t6\n", run(root, model, "gor text.gor | calc x A+1"));
            // An int in a column the line calls a long: an int, whose sum wraps as old gorpipe's does.
            assertEquals(model, "Chrom\tPos\tA\tx\nchr1\t1\t2000000000\t-294967296\n",
                    run(root, model, "gor long.gor | calc x A+A"));
        }
    }

    private static String run(Path root, String model, String q) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (SimpleContext ctx = new SimpleContext(root, 1, "typed")) {
            ctx.setRowModel(RowModels.require(model));
            new ScriptExecutor(ctx).run(q, new StdoutSink(new PrintStream(bytes, true, StandardCharsets.UTF_8)));
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }
}
