package org.gorpipe.gornew.script;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.execution.StdoutSink;
import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.planner.QueryPlanner;
import org.gorpipe.gornew.sources.TsvFileDataSource;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public final class ScriptExecutor {

    private final ExecutionContext base;
    private final Optimizer optimizer = Optimizer.defaults();
    private final QueryPlanner planner;

    public ScriptExecutor(ExecutionContext base) {
        this(base, new QueryPlanner());
    }

    public ScriptExecutor(ExecutionContext base, QueryPlanner planner) {
        this.base    = base;
        this.planner = planner;
    }

    public void run(String scriptSource, StdoutSink sink) {
        scriptSource = applyVariables(scriptSource, base);
        Script script = ScriptParser.parse(scriptSource);
        ScriptContext ctx = new ScriptContext(base);
        List<Path> tempFiles = new ArrayList<>();
        try {
            for (Statement s : script.creates()) {
                Path tmp = materialize(s, ctx);
                tempFiles.add(tmp);
            }
            Statement main = script.main();
            LogicalPlan logical = new QueryParser(ctx).parse(main.body());
            LogicalPlan optimized = optimizer.optimize(logical);
            PhysicalPlan physical = PgorExpansion.plan(optimized, planner);
            try (CloseableBatchIterator it = physical.execute(ctx)) {
                sink.drain(physical.schema(), it);
            }
        } finally {
            for (Path p : tempFiles) {
                try { Files.deleteIfExists(p); } catch (IOException ignored) {}
            }
        }
    }

    private static String applyVariables(String src, ExecutionContext ctx) {
        java.util.Map<String, String> vars = null;
        if (ctx instanceof org.gorpipe.gornew.execution.SimpleContext sc) {
            vars = sc.variables();
        } else if (ctx instanceof ScriptContext sctx && sctx.base() instanceof org.gorpipe.gornew.execution.SimpleContext sc) {
            vars = sc.variables();
        }
        if (vars == null || vars.isEmpty()) return src;
        for (java.util.Map.Entry<String, String> e : vars.entrySet()) {
            src = src.replace("#" + e.getKey() + "#", e.getValue());
        }
        return src;
    }

    private Path materialize(Statement s, ScriptContext ctx) {
        LogicalPlan logical = new QueryParser(ctx).parse(s.body());
        LogicalPlan optimized = optimizer.optimize(logical);
        PhysicalPlan physical = PgorExpansion.plan(optimized, planner);
        Schema schema = physical.schema();
        Path tmp;
        try {
            tmp = Files.createTempFile("gornew-create-" + s.name() + "-", ".gor");
        } catch (IOException e) {
            throw new RuntimeException("Failed to create temp for " + s.name(), e);
        }
        tmp.toFile().deleteOnExit();
        writeTsv(tmp, schema, physical, ctx);
        ctx.register(s.name(), new TsvFileDataSource(tmp, schema));
        return tmp;
    }

    private static void writeTsv(Path tmp, Schema schema, PhysicalPlan plan, ExecutionContext ctx) {
        try (BufferedWriter w = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8);
             CloseableBatchIterator it = plan.execute(ctx)) {
            w.write('#');
            for (int i = 0; i < schema.size(); i++) {
                if (i > 0) w.write('\t');
                w.write(schema.field(i).name());
            }
            w.write('\n');
            while (it.hasNext()) {
                RecordBatch b = it.next();
                int ncols = b.schema().size();
                for (int r = 0; r < b.rowCount(); r++) {
                    for (int c = 0; c < ncols; c++) {
                        if (c > 0) w.write('\t');
                        ColumnVector v = b.column(c);
                        if (!v.isNull(r)) w.write(v.getString(r));
                    }
                    w.write('\n');
                }
            }
        } catch (IOException e) {
            throw new RuntimeException("Failed to materialize CREATE to " + tmp, e);
        }
    }
}
