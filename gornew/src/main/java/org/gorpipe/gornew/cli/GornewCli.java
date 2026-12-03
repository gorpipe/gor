package org.gorpipe.gornew.cli;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.execution.QueryIdMdc;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.execution.StdoutSink;
import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.planner.OldEngine;
import org.gorpipe.gornew.script.Script;
import org.gorpipe.gornew.script.ScriptContext;
import org.gorpipe.gornew.script.ScriptExecutor;
import org.gorpipe.gornew.script.ScriptParser;
import org.gorpipe.gornew.script.Statement;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;

@Command(name = "gornew", mixinStandardHelpOptions = true, version = "0.1",
        description = "GORpipe new engine (Grove-style) — executes GOR-pipe queries.")
public final class GornewCli implements Callable<Integer> {

    private static final Logger LOGGER = LoggerFactory.getLogger(GornewCli.class);

    @Parameters(index = "0", description = "Query string to execute")
    private String query;

    @Option(names = {"--project", "-p"}, description = "Project root directory (defaults to CWD)")
    private Path projectRoot;

    @Option(names = {"--parallelism"}, description = "Thread pool size for multi-partition execution")
    private int parallelism = Runtime.getRuntime().availableProcessors();

    @Option(names = {"--explain"}, description = "Print plan trees instead of executing")
    private boolean explain;

    @Option(names = "--var", description = "Script variable: name=value")
    private List<String> vars = new ArrayList<>();

    @Option(names = "--cache", description = "Directory for CREATE result cache")
    private java.nio.file.Path cacheDir = null;

    @Option(names = "--batch-size",
            description = "Rows per batch (default ${DEFAULT-VALUE}, or the gornew.batch.size property)")
    private int batchSize = org.gorpipe.gornew.api.Batches.rows();

    @Option(names = "--as-old", split = ",",
            description = "Native commands to run on old gorpipe instead, to compare (or 'all')")
    private java.util.List<String> asOld = null;

    @Option(names = "--row-model",
            description = "In-memory row model to execute under; ${COMPLETION-CANDIDATES} are what this build offers")
    private String rowModel = null;

    @Override
    public Integer call() {
        String queryId = QueryIdMdc.newQueryId();
        Path root = projectRoot != null ? projectRoot : Paths.get(".").toAbsolutePath().normalize();
        try (AutoCloseable ignored = QueryIdMdc.set(queryId);
             SimpleContext ctx = new SimpleContext(root, parallelism, queryId)) {
            ctx.setBatchSize(batchSize);
            if (asOld != null) ctx.setAsOld(org.gorpipe.gornew.api.RunAsOld.parse(String.join(",", asOld)));
            for (String v : vars) {
                int eq = v.indexOf('=');
                if (eq < 0) throw new IllegalArgumentException("--var requires name=value, got: " + v);
                ctx.setVariable(v.substring(0, eq), v.substring(eq + 1));
            }
            if (cacheDir != null) ctx.setCacheDir(cacheDir);
            if (rowModel != null) {
                ctx.setRowModel(org.gorpipe.gornew.api.RowModels.require(rowModel));
            }
            LOGGER.info("Query received: {} (row model {})", query, ctx.rowModel().name());

            Script script = ScriptParser.parse(query);

            if (explain) {
                explainScript(script, ctx);
                return 0;
            }

            new ScriptExecutor(ctx).run(query, new StdoutSink()
                    .withRenderKernel(ctx.rowModel()
                            .kernel(org.gorpipe.gornew.api.kernels.RenderKernel.class)
                            .orElseGet(org.gorpipe.gornew.api.kernels.Kernels::genericRender)));
            LOGGER.info("Query complete.");
            return 0;
        } catch (Exception e) {
            LOGGER.error("Query failed: {}", e.getMessage(), e);
            System.err.println("gornew: " + e.getMessage());
            return 1;
        }
    }

    private void explainScript(Script script, SimpleContext ctx) {
        try (OldEngine.Session old = OldEngine.sessionFor(ctx)) {
            for (Statement s : script.statements()) {
                explainStatement(s, ctx, old);
            }
        }
    }

    private static void explainStatement(Statement s, SimpleContext ctx, OldEngine.Session old) {
        System.out.println(s.isCreate() ? "-- CREATE " + s.name() + " --" : "-- MAIN --");
        LogicalPlan logical = OldEngine.parser(ctx, old).parse(s.body());
        LogicalPlan optimized = Optimizer.defaults().optimize(logical);
        PhysicalPlan physical = OldEngine.planner(old).plan(optimized);
        System.out.print(logical.explainTree());
        System.out.println("-- optimized --");
        System.out.print(optimized.explainTree());
        System.out.println("-- column flow --");
        System.out.print(org.gorpipe.gornew.flow.ColumnFlowAnalyzer.analyze(optimized).describe());
        System.out.println("-- physical --");
        System.out.print(physical.explainTree());
    }

    public static void main(String[] args) {
        int exit = new CommandLine(new GornewCli()).execute(args);
        System.exit(exit);
    }
}
