package org.gorpipe.gornew.script;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.execution.StdoutSink;
import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.planner.OldEngine;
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

    /** Materialized CREATE results carry a column header plus a ##types pragma. */
    private static final int HEADER_LINES = 2;

    private final ExecutionContext base;
    private final Optimizer optimizer = Optimizer.defaults();
    /** The planner every run uses, or null for the one of the run's old gorpipe session. */
    private final QueryPlanner planner;

    /** Runs old gorpipe's commands too, when old gorpipe is on the classpath. */
    public ScriptExecutor(ExecutionContext base) {
        this(base, null);
    }

    /** Plans with {@code planner}; old gorpipe still describes old commands while parsing. */
    public ScriptExecutor(ExecutionContext base, QueryPlanner planner) {
        this.base    = base;
        this.planner = planner;
    }

    public void run(String scriptSource, StdoutSink sink) {
        runCounting(scriptSource, sink);
    }

    /**
     * Same as {@link #run}, reporting how many rows the main statement produced.
     *
     * Each run has its own old gorpipe session, if it uses old gorpipe at all, closed once the
     * results have been read.
     */
    public long runCounting(String scriptSource, StdoutSink sink) {
        scriptSource = applyVariables(scriptSource, base);
        Script script = ScriptParser.parse(scriptSource, base.projectRoot());
        ScriptContext ctx = new ScriptContext(base);
        List<Path> tempFiles = new ArrayList<>();
        try (OldEngine.Session old = OldEngine.sessionFor(base)) {
            QueryPlanner runPlanner = planner != null ? planner : OldEngine.planner(old);
            for (Statement s : script.creates()) {
                Path tmp = materialize(s, ctx, old, runPlanner);
                tempFiles.add(tmp);
            }
            Statement main = script.main();
            LogicalPlan logical = OldEngine.parser(ctx, old).parse(main.body());
            LogicalPlan optimized = optimizer.optimize(logical);
            PhysicalPlan physical = PgorExpansion.plan(optimized, runPlanner);
            sink.withNorHeader(StdoutSink.norContext(logical));
            try (CloseableBatchIterator it = physical.execute(ctx)) {
                return sink.drainCounting(physical.schema(), it);
            }
        } finally {
            Path cacheDirPath = ctx.cacheDir();
            for (Path p : tempFiles) {
                // Do not delete cache files — only delete ephemeral temp files
                if (cacheDirPath != null && p.startsWith(cacheDirPath)) continue;
                try { Files.deleteIfExists(p); } catch (IOException ignored) {}
            }
        }
    }

    /**
     * Prints each statement's plans — logical, optimized, column flow and physical — without
     * running the script, as {@code --explain} does.
     *
     * A CREATE is registered as a file holding only its header, of the schema it was planned to,
     * so that what follows it is planned against it as in a run: an old command given a CREATE,
     * written {@code <(...)} or {@code [name]}, reads the header of the file it was written to,
     * and with nothing registered under the name it looked for a file of that name and failed.
     */
    public void explain(String scriptSource, java.io.PrintStream out) {
        scriptSource = applyVariables(scriptSource, base);
        Script script = ScriptParser.parse(scriptSource, base.projectRoot());
        ScriptContext ctx = new ScriptContext(base);
        List<Path> tempFiles = new ArrayList<>();
        try (OldEngine.Session old = OldEngine.sessionFor(base)) {
            QueryPlanner runPlanner = planner != null ? planner : OldEngine.planner(old);
            List<String> planned = new ArrayList<>();
            List<String> unplanned = new ArrayList<>();
            for (Statement s : script.statements()) {
                out.println(s.isCreate() ? "-- CREATE " + s.name() + " --" : "-- MAIN --");
                String body = s.isCreate() ? applyVariables(s.body(), ctx) : s.body();
                String blocked = firstNamed(body, unplanned);
                if (blocked != null) {
                    out.println("-- not planned: it reads " + blocked + ", which was not planned --");
                    if (s.isCreate()) unplanned.add(s.name());
                    continue;
                }
                LogicalPlan logical;
                LogicalPlan optimized;
                PhysicalPlan physical;
                try {
                    logical = OldEngine.parser(ctx, old).parse(body);
                    optimized = optimizer.optimize(logical);
                    physical = runPlanner.plan(optimized);
                } catch (RuntimeException e) {
                    // A command that reads a CREATE's rows while it is planned (old CSVSEL its tag
                    // table, say) finds only the header explain registered for it: say so, rather
                    // than run the CREATE or fail the whole explain.
                    String read = firstNamed(body, planned);
                    if (read == null) throw e;
                    out.println("-- not planned: " + e.getMessage() + " (which may be because planning it"
                            + " reads the rows of " + read + ", and --explain does not run it) --");
                    if (s.isCreate()) unplanned.add(s.name());
                    continue;
                }
                out.print(logical.explainTree());
                out.println("-- optimized --");
                out.print(optimized.explainTree());
                out.println("-- column flow --");
                out.print(org.gorpipe.gornew.flow.ColumnFlowAnalyzer.analyze(optimized).describe());
                out.println("-- physical --");
                out.print(physical.explainTree());
                if (s.isCreate()) {
                    tempFiles.add(registerHeaderOnly(s, ctx, physical.schema()));
                    planned.add(s.name());
                }
            }
        } finally {
            for (Path p : tempFiles) {
                try { Files.deleteIfExists(p); } catch (IOException ignored) {}
            }
        }
    }

    /** The first of {@code names} the statement reads as {@code [name]}, or null. */
    private static String firstNamed(String body, List<String> names) {
        for (String n : names) if (body.contains("[" + n + "]")) return n;
        return null;
    }

    /** Registers the CREATE {@code s} as a file of its header only, of {@code schema}. */
    private static Path registerHeaderOnly(Statement s, ScriptContext ctx, Schema schema) {
        Path tmp;
        try {
            tmp = Files.createTempFile("gornew-explain-" + s.name().replace("#", "") + "-", extension(schema));
        } catch (IOException e) {
            throw new RuntimeException("Failed to create temp for " + s.name(), e);
        }
        tmp.toFile().deleteOnExit();
        try (BufferedWriter w = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
            writeHeader(w, schema);
        } catch (IOException e) {
            throw new RuntimeException("Failed to write the header of " + s.name() + " to " + tmp, e);
        }
        ctx.register(s.name(), new TsvFileDataSource(tmp, schema, HEADER_LINES));
        return tmp;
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
            if (e.getValue() != null) src = src.replace("#" + e.getKey() + "#", e.getValue());
        }
        return src;
    }

    private Path materialize(Statement s, ScriptContext ctx, OldEngine.Session old, QueryPlanner planner) {
        // Apply variable substitution to the body for cache key computation
        String body = applyVariables(s.body(), ctx);

        Path cacheDir = ctx.cacheDir();
        if (cacheDir != null) {
            String hash = sha256(body);
            Path cacheFile = Files.exists(cacheDir.resolve(hash + ".tsv"))
                    ? cacheDir.resolve(hash + ".tsv") : cacheDir.resolve(hash + ".gor");
            if (Files.exists(cacheFile)) {
                // Cache hit: register existing file and return
                org.gorpipe.gornew.sources.NativeSchemaInference.SchemaResult cacheResult;
                try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(
                        Files.newInputStream(cacheFile), StandardCharsets.UTF_8))) {
                    cacheResult = org.gorpipe.gornew.sources.NativeSchemaInference.readSchema(r,
                            cacheFile.getFileName().toString().endsWith(".gor"));
                } catch (IOException e) {
                    throw new RuntimeException("Failed to read schema from cache file " + cacheFile, e);
                }
                ctx.register(s.name(), new TsvFileDataSource(cacheFile, cacheResult.schema(), cacheResult.headerLines()));
                return cacheFile;
            }
            // Cache miss: materialize to cache file
            try {
                Files.createDirectories(cacheDir);
            } catch (IOException e) {
                throw new RuntimeException("Failed to create cache dir " + cacheDir, e);
            }
            LogicalPlan logical = OldEngine.parser(ctx, old).parse(body);
            LogicalPlan optimized = optimizer.optimize(logical);
            PhysicalPlan physical = PgorExpansion.plan(optimized, planner);
            Schema schema = physical.schema();
            cacheFile = cacheDir.resolve(hash + extension(schema));
            // Materialize to a sibling temp file and rename into place, so a failure partway
            // through cannot leave a truncated file that later runs treat as a valid cache hit.
            Path partial;
            try {
                partial = Files.createTempFile(cacheDir, hash + "-", ".partial");
            } catch (IOException e) {
                throw new RuntimeException("Failed to create temp cache file in " + cacheDir, e);
            }
            try {
                writeTsv(partial, schema, physical, ctx);
                try {
                    Files.move(partial, cacheFile,
                            java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException e) {
                    throw new RuntimeException("Failed to publish cache file " + cacheFile, e);
                }
            } catch (RuntimeException e) {
                try { Files.deleteIfExists(partial); } catch (IOException ignored) {}
                throw e;
            }
            ctx.register(s.name(), new TsvFileDataSource(cacheFile, schema, HEADER_LINES));
            return cacheFile;
        }

        // No cache dir: use original tempfile behavior
        LogicalPlan logical = OldEngine.parser(ctx, old).parse(body);
        LogicalPlan optimized = optimizer.optimize(logical);
        PhysicalPlan physical = PgorExpansion.plan(optimized, planner);
        Schema schema = physical.schema();
        Path tmp;
        try {
            tmp = Files.createTempFile("gornew-create-" + s.name().replace("#", "") + "-", extension(schema));
        } catch (IOException e) {
            throw new RuntimeException("Failed to create temp for " + s.name(), e);
        }
        tmp.toFile().deleteOnExit();
        writeTsv(tmp, schema, physical, ctx);
        ctx.register(s.name(), new TsvFileDataSource(tmp, schema, HEADER_LINES));
        return tmp;
    }

    /**
     * A CREATE of rows in genomic order is written as a .gor file, any other as .tsv: old gorpipe,
     * handed the file by an old command, reads a .gor file as genomic and would look for its
     * Chrom and Pos in a NOR query's first two columns.
     */
    private static String extension(Schema schema) {
        return schema.genomicOrdered() ? ".gor" : ".tsv";
    }

    private static String sha256(String text) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(64);
            for (byte b : hash) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        }
    }

    /** The {@link #HEADER_LINES} lines a materialized CREATE starts with. */
    private static void writeHeader(BufferedWriter w, Schema schema) throws IOException {
        // Declare the types, above the header. Without the pragma a cache hit re-infers
        // everything as STRING and the same CREATE yields a different schema on its second run
        // than on its first; below the header, old gorpipe would read the pragma as a data row.
        w.write("##types:");
        for (int i = 0; i < schema.size(); i++) {
            if (i > 0) w.write(',');
            w.write(org.gorpipe.gornew.sources.NativeSchemaInference.typeCode(schema.field(i).type()));
        }
        w.write('\n');
        w.write('#');
        for (int i = 0; i < schema.size(); i++) {
            if (i > 0) w.write('\t');
            w.write(schema.field(i).name());
        }
        w.write('\n');
    }

    private static void writeTsv(Path tmp, Schema schema, PhysicalPlan plan, ExecutionContext ctx) {
        try (BufferedWriter w = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8);
             CloseableBatchIterator it = plan.execute(ctx)) {
            writeHeader(w, schema);
            // Values are appended into one reused row builder, and each batch is released once
            // written — a materialized CREATE is a drain like any other.
            StringBuilder line = new StringBuilder();
            while (it.hasNext()) {
                try (RecordBatch b = it.next()) {
                    int ncols = b.schema().size();
                    for (int r = 0; r < b.rowCount(); r++) {
                        line.setLength(0);
                        for (int c = 0; c < ncols; c++) {
                            if (c > 0) line.append('\t');
                            ColumnVector v = b.column(c);
                            if (!v.isNull(r)) v.appendTo(line, r);
                        }
                        line.append('\n');
                        w.append(line);
                    }
                }
            }
        } catch (IOException e) {
            throw new RuntimeException("Failed to materialize CREATE to " + tmp, e);
        }
    }
}
