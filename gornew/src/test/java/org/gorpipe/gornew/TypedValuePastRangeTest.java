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
 * A value past the range its {@code ##types} line declares is never read as a different number.
 *
 * Arithmetic over a dense INT column took its operands as longs and cut the result back to an
 * int, so 3000000000 + 1 in a column declared INT came out as -1294967295 under the heap and
 * Arrow models, while the line model failed on it. Every model now fails.
 */
public class TypedValuePastRangeTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void arithmeticOnAnIntPastRangeFailsUnderEveryModel() throws IOException {
        Path root = tmp.getRoot().toPath();
        Files.writeString(root.resolve("typed.gor"),
                "##types:S,I,I\n#Chrom\tPos\tI\nchr1\t1\t3000000000\nchr1\t2\t5\n");
        for (String model : RowModels.names()) {
            try {
                String out = run(root, model, "gor typed.gor | calc x I+1");
                fail(model + " read the value as a different number: " + out);
            } catch (RuntimeException expected) {
                assertFalse(model, String.valueOf(expected.getMessage()).contains("-1294967295"));
            }
            assertEquals(model, "Chrom\tPos\tI\tx\nchr1\t2\t5\t6\n",
                    run(root, model, "gor typed.gor | where Pos = 2 | calc x I+1"));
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
