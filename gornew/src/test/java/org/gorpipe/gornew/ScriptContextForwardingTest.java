package org.gorpipe.gornew;

import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.script.ScriptContext;
import org.junit.Test;

import java.lang.reflect.Method;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * ScriptContext wraps another ExecutionContext, so it has to forward everything.
 *
 * A default method it forgets is invisible: the default answers plausibly and the script just runs
 * with the wrong setting. That happened — CREATE blocks ignored the selected row model until a
 * benchmark showed both models allocating identically. This test fails when a new default method
 * is added to ExecutionContext and not forwarded here.
 */
public class ScriptContextForwardingTest {

    @Test
    public void forwardsTheRowModel() {
        RowModel model = RowModels.require("arrow");
        try {
            ScriptContext ctx = new ScriptContext(base(model, "-Z tok", 512));
            assertSame(model, ctx.rowModel());
        } finally {
            model.close();
        }
    }

    @Test
    public void forwardsTheSecurityContextAndBatchSize() {
        ScriptContext ctx = new ScriptContext(base(RowModels.defaultModel(), "-Z tok", 512));
        assertEquals("-Z tok", ctx.securityContext());
        assertEquals(512, ctx.defaultBatchSize());
    }

    /**
     * Every method ExecutionContext declares — default or abstract — must be declared on
     * ScriptContext too, or it silently answers for the wrapper instead of the wrapped context.
     */
    @Test
    public void declaresEveryExecutionContextMethod() {
        List<String> missing = new ArrayList<>();
        for (Method m : ExecutionContext.class.getDeclaredMethods()) {
            if (m.isSynthetic()) continue;
            try {
                ScriptContext.class.getDeclaredMethod(m.getName(), m.getParameterTypes());
            } catch (NoSuchMethodException e) {
                missing.add(m.getName());
            }
        }
        assertTrue("ScriptContext does not forward: " + missing, missing.isEmpty());
    }

    private static ExecutionContext base(RowModel model, String securityContext, int batchSize) {
        return new ExecutionContext() {
            public Path projectRoot() { return Paths.get("."); }
            public int parallelism() { return 1; }
            public String queryId() { return "fwd"; }
            public DataSource open(String path) { return null; }
            @Override public RowModel rowModel() { return model; }
            @Override public String securityContext() { return securityContext; }
            @Override public int defaultBatchSize() { return batchSize; }
        };
    }
}
