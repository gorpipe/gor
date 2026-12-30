package org.gorpipe.gornew;

import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.logical.OldCommand;
import org.gorpipe.gornew.logical.OldHeader;
import org.gorpipe.gornew.parser.OldCommandResolver;
import org.gorpipe.gornew.parser.QueryParser;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/** Every step the parser hands to old gorpipe says why gornew does not run it itself. */
public class FallbackReasonTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    /** Old gorpipe as far as the parser asks it: every command leaves the header alone. */
    private static final OldCommandResolver SAME_HEADER =
            (command, header, genomic, args) -> new OldHeader(header, header, true);

    @Test
    public void eachStepRunOnOldGorpipeSaysWhy() throws IOException {
        Path root = tmp.getRoot().toPath();
        Files.writeString(root.resolve("in.gor"), "#Chrom\tPos\tN\nchr1\t1\t5\n");
        assertEquals(OldCommand.Why.NOT_NATIVE, why(root, Set.of(), "gor in.gor | verifyorder"));
        assertEquals(OldCommand.Why.FORM_NOT_NATIVE, why(root, Set.of(), "gor in.gor | distinct -x"));
        assertEquals(OldCommand.Why.FORM_NOT_NATIVE, why(root, Set.of(), "gor in.gor | rownum -x 1"));
        assertEquals(OldCommand.Why.AS_OLD, why(root, Set.of("where"), "gor in.gor | where N > 1"));
    }

    @Test
    public void aPlanShowsWhy() throws IOException {
        Path root = tmp.getRoot().toPath();
        Files.writeString(root.resolve("in.gor"), "#Chrom\tPos\tN\nchr1\t1\t5\n");
        try (SimpleContext ctx = new SimpleContext(root, 1, "why")) {
            LogicalPlan plan = new QueryParser(ctx, SAME_HEADER).parse("gor in.gor | verifyorder");
            assertTrue(plan.toString(), plan.toString().contains("no native implementation"));
        }
    }

    private static OldCommand.Why why(Path root, Set<String> asOld, String query) {
        try (SimpleContext ctx = new SimpleContext(root, 1, "why")) {
            ctx.setAsOld(asOld);
            LogicalPlan plan = new QueryParser(ctx, SAME_HEADER).parse(query);
            OldCommand old = find(plan);
            assertNotNull(query + ": " + plan, old);
            return old.why();
        }
    }

    private static OldCommand find(LogicalPlan plan) {
        if (plan instanceof OldCommand o) return o;
        for (LogicalPlan c : plan.children()) {
            OldCommand o = find(c);
            if (o != null) return o;
        }
        return null;
    }
}
