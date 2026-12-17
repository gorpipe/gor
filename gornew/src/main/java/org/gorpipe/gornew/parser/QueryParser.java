package org.gorpipe.gornew.parser;

import org.gorpipe.gornew.sources.StandardChromosomes;

import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.sources.NorFileDataSource;
import org.gorpipe.gornew.functions.MatchFn;
import org.gorpipe.gornew.logical.AggFn;
import org.gorpipe.gornew.logical.AggSpec;
import org.gorpipe.gornew.logical.BinaryExpr;
import org.gorpipe.gornew.logical.BinaryOp;
import org.gorpipe.gornew.logical.BinMode;
import org.gorpipe.gornew.logical.Calc;
import org.gorpipe.gornew.logical.Column;
import org.gorpipe.gornew.logical.ColumnSpecs;
import org.gorpipe.gornew.logical.GroupWindow;
import org.gorpipe.gornew.logical.Limit;
import org.gorpipe.gornew.logical.Literal;
import org.gorpipe.gornew.logical.LogicalExpr;
import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.logical.Join;
import org.gorpipe.gornew.logical.LeftJoin;
import org.gorpipe.gornew.logical.AtExtrema;
import org.gorpipe.gornew.logical.VarJoin;
import org.gorpipe.gornew.logical.SegJoin;
import org.gorpipe.gornew.logical.Merge;
import org.gorpipe.gornew.logical.Projection;
import org.gorpipe.gornew.logical.Scan;
import org.gorpipe.gornew.logical.Selection;
import org.gorpipe.gornew.logical.Sort;
import org.gorpipe.gornew.logical.SortCol;
import org.gorpipe.gornew.logical.OldCommand;
import org.gorpipe.gornew.logical.Write;
import org.gorpipe.gornew.parser.Tokenizer.Token;
import org.gorpipe.gornew.parser.Tokenizer.Type;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

@SuppressWarnings("ClassEscapesDefinedScope")
public final class QueryParser {

    private final ExecutionContext ctx;
    private final OldCommandResolver oldCommands;

    public QueryParser(ExecutionContext ctx) {
        this(ctx, null);
    }

    /**
     * @param oldCommands asks old gorpipe for the header of a command gornew does not implement;
     *                    without it such a command's header is taken to be its input's
     */
    public QueryParser(ExecutionContext ctx, OldCommandResolver oldCommands) {
        this.ctx = ctx;
        this.oldCommands = oldCommands;
    }

    public LogicalPlan parse(String query) {
        List<String> stages = splitOnPipe(query);
        if (stages.isEmpty()) throw new IllegalArgumentException("Empty query");

        LogicalPlan plan = parseSource(stages.get(0));
        for (int i = 1; i < stages.size(); i++) {
            plan = parseStep(plan, stages.get(i));
        }
        return oldWhereTypesDiffer(inferUndeclaredTypes(plan));
    }

    /**
     * The CALC and WHERE steps built natively while the query was parsed, by their expression,
     * with the arguments old gorpipe is given if the types show gornew would answer otherwise.
     */
    private final Map<LogicalExpr, String[]> provisional = new java.util.IdentityHashMap<>();

    /**
     * Hands each provisional CALC or WHERE to old gorpipe if, now that the types of every source
     * are known, gornew would not evaluate its expression as old gorpipe does. Done from the
     * sources down, so a step sees the types its input finally has.
     */
    private LogicalPlan oldWhereTypesDiffer(LogicalPlan plan) {
        if (provisional.isEmpty() && provisionalReplaces.isEmpty() && provisionalMaps.isEmpty()
                && provisionalSplits.isEmpty()) return plan;
        List<LogicalPlan> kids = plan.children();
        List<LogicalPlan> done = new ArrayList<>(kids.size());
        boolean changed = false;
        for (LogicalPlan k : kids) {
            LogicalPlan d = oldWhereTypesDiffer(k);
            changed |= d != k;
            done.add(d);
        }
        LogicalPlan p = changed ? org.gorpipe.gornew.logical.LogicalPlanRewriter.withChildren(plan, done) : plan;
        if (p instanceof org.gorpipe.gornew.logical.Replace r && provisionalReplaces.containsKey(r.exprs())) {
            boolean alike;
            try {
                alike = replacesAlike(r, provisionalReplaces.get(r.exprs()));
            } catch (RuntimeException e2) {
                alike = false;
            }
            return alike ? p : oldCommand(r.input(), "replace", replaceArgs.get(r.exprs()), OldCommand.Why.TYPES_DIFFER);
        }
        if (p instanceof org.gorpipe.gornew.logical.Split sp && provisionalSplits.containsKey(sp.columns())) {
            // A column that was text until its type was inferred is split as old gorpipe splits
            // the text it read, not as gornew renders the number it holds.
            Schema in = sp.input().schema();
            for (String c : sp.columns()) {
                if (in.field(in.indexOf(c)).type() != org.gorpipe.gornew.api.DataType.STRING) {
                    return oldCommand(sp.input(), "split", provisionalSplits.get(sp.columns()), OldCommand.Why.TYPES_DIFFER);
                }
            }
            return p;
        }
        LogicalPlan mapInput = p instanceof org.gorpipe.gornew.logical.MapLookup m ? m.input()
                : p instanceof org.gorpipe.gornew.logical.InSet is ? is.input() : null;
        Object mapTable = p instanceof org.gorpipe.gornew.logical.MapLookup m ? m.table()
                : p instanceof org.gorpipe.gornew.logical.InSet is ? is.table() : null;
        if (mapTable != null && provisionalMaps.containsKey(mapTable)) {
            // Old gorpipe matches a key cell as written; gornew only as text it holds as text.
            Schema in = mapInput.schema();
            List<String> keyCols = p instanceof org.gorpipe.gornew.logical.MapLookup m ? m.keyCols()
                    : ((org.gorpipe.gornew.logical.InSet) p).keyCols();
            for (String k : keyCols) {
                int i = in.indexOf(k);
                if (i < 0 || in.field(i).type() != org.gorpipe.gornew.api.DataType.STRING) {
                    String[] old = provisionalMaps.get(mapTable);
                    return oldCommand(mapInput, old[0], old[1], OldCommand.Why.TYPES_DIFFER);
                }
            }
            return p;
        }
        LogicalExpr e = p instanceof Calc c ? c.expr() : p instanceof Selection s ? s.predicate()
                : p instanceof org.gorpipe.gornew.logical.ThrowIf t ? t.predicate() : null;
        String[] old = e == null ? null : provisional.get(e);
        if (old == null) return p;
        LogicalPlan input = p.children().get(0);
        boolean same;
        try {
            // Old gorpipe works a CALC out as a number or text, never as a condition, and a WHERE
            // only as a condition.
            boolean condition = e.resolveType(input.schema()) == org.gorpipe.gornew.api.DataType.BOOLEAN;
            same = NativeExpressions.supported(e, input.schema())
                    && condition == !(p instanceof Calc);
        } catch (RuntimeException e2) {
            same = false;
        }
        return same ? p : oldCommand(input, old[0], old[1], OldCommand.Why.TYPES_DIFFER);
    }

    /** How many rows the old engine looks at to infer types, and so how many are looked at here. */
    private static final int TYPE_SAMPLE_ROWS =
            Integer.getInteger("gor.gorfiltering.max_rows_buffered", 10000);

    /**
     * Works out the types of any source that declares none, if some step reads its columns.
     *
     * Done here, once the whole query is known, rather than by the optimizer: what a query answers
     * cannot depend on whether it was optimized. Only a source whose columns some step actually
     * reads is sampled, so a query that only passes rows along — a TOP, a SELECT — reads nothing
     * ahead; and a source that declares its types is taken at its word.
     */
    private LogicalPlan inferUndeclaredTypes(LogicalPlan plan) {
        org.gorpipe.gornew.flow.PlanFlow flow;
        try {
            flow = org.gorpipe.gornew.flow.ColumnFlowAnalyzer.analyze(plan);
        } catch (IllegalArgumentException invalid) {
            // A plan whose shape is wrong — a MERGE of different schemas — is reported where it
            // always was, when it is planned; there is nothing to infer for it here.
            return plan;
        }
        // Every untyped source has the same columns worked out, not only the one a step reads
        // them from: the sides of a MERGE must agree on their types, and a column read as a
        // number on one side is the same column on the other.
        Set<String> wanted = new LinkedHashSet<>();
        for (Set<String> w : flow.assumedFromSources().values()) wanted.addAll(w);
        if (wanted.isEmpty()) return plan;
        LogicalPlan out = plan;
        for (LogicalPlan step : flow.steps()) {
            if (!(step instanceof Scan scan) || scan.source().declaresTypes()) continue;
            DataSource typed = scan.source() instanceof org.gorpipe.gornew.adapters.PartitionedGenomicDataSource
                    ? withDeclaredTypes(scan.source(), scan.path()) : scan.source();
            if (!typed.declaresTypes()) {
                typed = org.gorpipe.gornew.sources.InferredTypesDataSource.of(
                        scan.source(), wanted, TYPE_SAMPLE_ROWS);
            }
            if (typed != scan.source()) {
                out = org.gorpipe.gornew.logical.LogicalPlanRewriter.replace(out, scan,
                        new Scan(scan.path(), typed, scan.projection(), scan.pushedFilter(),
                                scan.pushedLimit()));
            }
        }
        return out;
    }

    private LogicalPlan parseSource(String stage) {
        String s = stage.trim();
        String lower = s.toLowerCase();
        if (lower.startsWith("gorrows ") || lower.equals("gorrows")) return new Scan(s, gorrows(s));
        if (lower.startsWith("norrows ") || lower.equals("norrows")) return new Scan(s, norrows(s));
        String cmd;
        if (lower.startsWith("pgor ") || lower.equals("pgor")) cmd = "pgor";
        else if (lower.startsWith("partgor ") || lower.equals("partgor")) cmd = "partgor";
        else if (lower.startsWith("gor ") || lower.equals("gor")) cmd = "gor";
        else if (lower.startsWith("nor ") || lower.equals("nor")) cmd = "nor";
        else throw new IllegalArgumentException("Query must start with 'gor <path>', got: " + s);

        String rest = s.substring(cmd.length()).trim();
        if (rest.isEmpty()) throw new IllegalArgumentException("Missing path after '" + cmd + "'");

        if (cmd.equals("nor")) {
            NorFile own = norFileReadNatively(rest);
            if (own != null) return new Scan(own.path(), new NorFileDataSource(own.source()));
        }
        if (oldCommands != null && (cmd.equals("gor") || cmd.equals("nor")) && sourceNeedsOld(cmd, rest)) {
            boolean nor = cmd.equals("nor");
            DataSource old = oldCommands.openSource(s, nor);
            if (old != null) return new Scan(rest, nor ? new NorFileDataSource(old) : old);
        }
        SourceOptions opts = extractSourceOptions(rest);
        rest = opts.path();

        DataSource src;
        // A relative path is a path in the project. ctx.open resolves it itself; the sources
        // opened directly here are handed it resolved.
        String inProject = inProject(rest);
        boolean isLocalGord = !rest.contains("://") && rest.toLowerCase().endsWith(".gord")
                && java.nio.file.Files.exists(java.nio.file.Paths.get(inProject));
        if (isLocalGord && (cmd.equals("partgor") || !opts.tags().isEmpty())) {
            // A tag filter needs the dictionary read natively; without one, plain "gor x.gord"
            // keeps going through the adapter, which merges the entries in genomic order.
            src = new org.gorpipe.gornew.adapters.GordDictionaryDataSource(
                    java.nio.file.Paths.get(inProject), opts.tags());
        } else if ((cmd.equals("pgor") || cmd.equals("partgor")) && !rest.startsWith("[")) {
            src = partitionedOrNative(inProject);
        } else if (cmd.equals("nor")) {
            src = new NorFileDataSource(ctx.open(rest));
        } else {
            src = ctx.open(rest);
        }
        if (opts.range() != null) {
            GenomicRange r = opts.range();
            src = new org.gorpipe.gornew.adapters.RangeBoundedDataSource(src, r.chrom(), r.start(), r.stop());
        }
        LogicalPlan plan = new Scan(rest, src);
        org.gorpipe.gornew.macros.Macro macro = org.gorpipe.gornew.macros.MacroRegistry.get(cmd);
        if (macro != null) plan = macro.apply(plan);
        return plan;
    }

    /** {@code gorrows -p chr:start-stop [-step n] [-segment s]}, as old gorpipe reads it. */
    private static DataSource gorrows(String stage) {
        String[] args = stage.trim().split("\\s+");
        String range = optionValue(args, "-p");
        if (range == null) {
            throw new IllegalArgumentException("Position option '-p' is required, e.g.: gorrows -p chr1:1-1000");
        }
        int colon = range.lastIndexOf(':');
        int dash = colon < 0 ? -1 : range.indexOf('-', colon + 1);
        if (colon <= 0 || dash < 0 || dash == range.length() - 1) {
            throw new IllegalArgumentException("Error stop_position is required in the position option value '"
                    + range + "', e.g.: gorrows -p chromosome:start_position-stop_position");
        }
        int start = Integer.parseInt(range.substring(colon + 1, dash).replace(",", ""));
        int stop = Integer.parseInt(range.substring(dash + 1).replace(",", ""));
        if (start < 0) throw new IllegalArgumentException("start_position must be 0 or more: " + start);
        if (stop <= start) throw new IllegalArgumentException("stop_position must be above start_position: " + range);
        int step = intOption(args, "-step", 1, 1);
        int segment = intOption(args, "-segment", -1, 1);
        return org.gorpipe.gornew.sources.CountingRowsDataSource.gorrows(
                range.substring(0, colon), start, stop, step, segment);
    }

    /** {@code norrows n [-offset o] [-step s]}, as old gorpipe reads it. */
    private static DataSource norrows(String stage) {
        String[] args = stage.trim().split("\\s+");
        String n = null;
        for (int i = 1; i < args.length; i++) {
            if (args[i].startsWith("-")) {
                i++;
            } else if (n == null) {
                n = args[i];
            } else {
                throw new IllegalArgumentException("norrows takes one row count, got: " + stage);
            }
        }
        if (n == null) throw new IllegalArgumentException("norrows needs a row count, e.g.: norrows 10");
        int rows = Integer.parseInt(n);
        if (rows < 0) throw new IllegalArgumentException("Norrows number of rows must be 0 or more: " + rows);
        return org.gorpipe.gornew.sources.CountingRowsDataSource.norrows(rows,
                intOption(args, "-offset", 0, 0), intOption(args, "-step", 1, 1));
    }

    private static String optionValue(String[] args, String option) {
        for (int i = 1; i < args.length; i++) {
            if (args[i].equalsIgnoreCase(option)) {
                if (i + 1 >= args.length) throw new IllegalArgumentException("Option " + option + " needs a value");
                return args[i + 1];
            }
        }
        return null;
    }

    private static int intOption(String[] args, String option, int dflt, int min) {
        String v = optionValue(args, option);
        if (v == null) return dflt;
        int n = Integer.parseInt(v);
        if (n < min) throw new IllegalArgumentException("Option " + option + " must be " + min + " or more: " + n);
        return n;
    }

    /**
     * A local path as a path in the project: a relative one is taken from the project root when
     * the file is there, the way {@code ctx.open} takes it. A URL, an absolute path, or one not
     * found in the project is left as it is.
     */
    private String inProject(String path) {
        if (path.contains("://") || ctx.projectRoot() == null) return path;
        java.nio.file.Path p;
        try {
            p = java.nio.file.Paths.get(path);
        } catch (java.nio.file.InvalidPathException notAPath) {
            return path;
        }
        if (p.isAbsolute()) return path;
        java.nio.file.Path candidate = ctx.projectRoot().resolve(p);
        return java.nio.file.Files.exists(candidate) ? candidate.toString() : path;
    }

    /**
     * The source for PGOR and PARTGOR: chromosome-partitioned where that is possible, and the
     * plain native source where it is not.
     *
     * PartitionedGenomicDataSource probes the schema through the old driver, which has no reader
     * for every format gornew can read — Arrow above all. Rather than failing the query, fall back
     * to opening the file the way a plain GOR would: the query runs, just with whatever partitions
     * the source itself offers.
     */
    private DataSource partitionedOrNative(String path) {
        // A local file gornew reads itself, a chromosome at a time: partitioned over that.
        if (!path.contains("://")) {
            DataSource own = null;
            try {
                own = ctx.open(path);
            } catch (RuntimeException notGornews) {
                // Read by old gorpipe below, if it can.
            }
            if (own instanceof org.gorpipe.gornew.api.SupportsRangePushdown ranged
                    && ranged.withRange(StandardChromosomes.HUMAN.get(0), 0, 1) != null) {
                return new org.gorpipe.gornew.adapters.PartitionedGenomicDataSource(path, own);
            }
        }
        DataSource partitioned;
        try {
            partitioned = new org.gorpipe.gornew.adapters.PartitionedGenomicDataSource(path);
        } catch (IllegalArgumentException | IllegalStateException noDriver) {
            return ctx.open(path);
        }
        return partitioned;
    }

    /**
     * The partitioned source read at the types the file itself declares, when it declares any.
     *
     * The partitions are probed through the old driver, which reads every column as text and does
     * not look at a {@code ##types} line. A file that states its types is taken at its word here
     * as it is for a plain GOR, rather than having its types worked out again from its rows.
     */
    private DataSource withDeclaredTypes(DataSource partitioned, String path) {
        if (partitioned.declaresTypes() || path.contains("://")) return partitioned;
        DataSource own;
        try {
            own = ctx.open(path);
        } catch (RuntimeException unreadable) {
            return partitioned;
        }
        if (!own.declaresTypes() || !sameNames(own.schema(), partitioned.schema())) {
            return partitioned;
        }
        return org.gorpipe.gornew.sources.InferredTypesDataSource.retyped(partitioned, own.schema());
    }

    private static boolean sameNames(Schema a, Schema b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            if (!a.field(i).name().equalsIgnoreCase(b.field(i).name())) return false;
        }
        return true;
    }

    private record SourceOptions(String path, GenomicRange range, Set<String> tags) {}

    private record NorFile(String path, DataSource source) {}

    /** The text files a NOR source is read natively from, by their names. */
    private static final List<String> NOR_TEXT = List.of(".gor", ".tsv", ".txt", ".nor");

    /**
     * {@code nor [-h] <file>} read natively, for a local text file — a .gor, .tsv, .txt or .nor —
     * where gornew reads its header as old gorpipe does: the first line after any {@code ##}
     * lines. With -h it is the header whether or not it starts with {@code #}; without, a first
     * line that does not is a row, the columns named col1, col2 and on. Null for anything else:
     * another option, more than one file, an empty file, an empty header, or a row first after
     * {@code ##} lines.
     */
    private NorFile norFileReadNatively(String rest) {
        boolean header = false;
        String path = null;
        for (String t : tokenizeArgs(rest)) {
            if (t.equals("-h")) header = true;
            else if (t.startsWith("-") || path != null) return null;
            else path = t;
        }
        if (path == null || path.startsWith("[") || path.contains("://")) return null;
        String lower = path.toLowerCase(java.util.Locale.ROOT);
        if (NOR_TEXT.stream().noneMatch(lower::endsWith)) return null;
        java.nio.file.Path local;
        try {
            local = java.nio.file.Paths.get(inProject(path));
        } catch (java.nio.file.InvalidPathException notAPath) {
            return null;
        }
        if (!java.nio.file.Files.isRegularFile(local)) return null;
        String first;
        int pragmas = 0;
        try (java.io.BufferedReader r = lenientReader(local)) {
            first = r.readLine();
            while (first != null && first.startsWith("##")) {
                pragmas++;
                first = r.readLine();
            }
        } catch (java.io.IOException | java.io.UncheckedIOException e) {
            return null;
        }
        if (first == null || first.isEmpty()) return null;
        if (header || first.startsWith("#")) return new NorFile(path, new org.gorpipe.gornew.sources.GorFileDataSource(local));
        if (pragmas > 0) return null;
        return new NorFile(path, org.gorpipe.gornew.sources.GorFileDataSource.headerless(local,
                first.split("\t", -1).length));
    }

    /**
     * Whether old gorpipe reads this GOR or NOR source rather than gornew: a dictionary, more than
     * one file, any option but -p, or a NOR file whose first line is no header. Read natively,
     * options and further files were taken for part of the file's name, a dictionary had no
     * Source column, and a NOR file's first row was taken for its header.
     */
    private boolean sourceNeedsOld(String cmd, String rest) {
        List<String> toks = tokenizeArgs(rest);
        String path = null;
        for (int i = 0; i < toks.size(); i++) {
            String t = toks.get(i);
            if (t.equals("-p") && i + 1 < toks.size()) { i++; continue; }
            if (t.startsWith("-")) return true;
            if (path != null) return true;
            path = t;
        }
        if (path == null || path.startsWith("[") || path.contains("://")) return false;
        String lower = path.toLowerCase(java.util.Locale.ROOT);
        if (lower.endsWith(".gord") || lower.endsWith(".nord")) return true;
        if (cmd.equals("nor")) {
            java.nio.file.Path local = java.nio.file.Paths.get(inProject(path));
            if (java.nio.file.Files.isRegularFile(local) && !lower.endsWith(".gorz")) {
                try (java.io.BufferedReader r = lenientReader(local)) {
                    String first = r.readLine();
                    return first != null && !first.startsWith("#");
                } catch (java.io.IOException | java.io.UncheckedIOException e) {
                    return false;
                }
            }
        }
        return false;
    }

    static SourceOptions extractSourceOptions(String rest) {
        List<String> tokens = tokenizeArgs(rest);
        GenomicRange range = null;
        Set<String> tags = new LinkedHashSet<>();
        StringBuilder pathBuilder = new StringBuilder();
        for (int i = 0; i < tokens.size(); i++) {
            String tok = tokens.get(i);
            if (tok.equals("-p")) {
                if (i + 1 >= tokens.size()) {
                    throw new IllegalArgumentException("-p requires a range argument (chrom[:start[-stop]])");
                }
                range = parseRange(tokens.get(i + 1));
                i++;
            } else if (tok.equals("-f")) {
                // Dictionary tag filter, as in old gorpipe.
                if (i + 1 >= tokens.size()) {
                    throw new IllegalArgumentException("-f requires a comma-separated tag list");
                }
                for (String t : tokens.get(i + 1).split(",")) {
                    if (!t.isBlank()) tags.add(t.trim());
                }
                i++;
            } else {
                if (pathBuilder.length() > 0) pathBuilder.append(' ');
                pathBuilder.append(tok);
            }
        }
        String path = pathBuilder.toString().trim();
        if (path.isEmpty()) throw new IllegalArgumentException("Missing path");
        return new SourceOptions(path, range, tags);
    }

    private static List<String> tokenizeArgs(String s) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inSingle = false;
        boolean inDouble = false;
        int parenDepth = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\'' && !inDouble) inSingle = !inSingle;
            else if (c == '"' && !inSingle) inDouble = !inDouble;
            else if (!inSingle && !inDouble && c == '(') parenDepth++;
            else if (!inSingle && !inDouble && c == ')') parenDepth--;
            if (Character.isWhitespace(c) && !inSingle && !inDouble && parenDepth == 0) {
                if (cur.length() > 0) {
                    out.add(cur.toString());
                    cur.setLength(0);
                }
                continue;
            }
            cur.append(c);
        }
        if (cur.length() > 0) out.add(cur.toString());
        return out;
    }

    public record GenomicRange(String chrom, int start, int stop) {}

    public static GenomicRange parseRange(String raw) {
        String range = raw.replace("\"", "").replace(",", "").replace(" ", "");
        if (range.isEmpty()) {
            throw new IllegalArgumentException("Empty range value for -p");
        }
        String[] parts = range.split("[:|\\-]");
        if (parts.length > 3) {
            throw new IllegalArgumentException("Invalid range value '" + raw + "'. Expected chrom, chrom:start, chrom:start- or chrom:start-stop");
        }
        String chrom = parts[0];
        int start = 0;
        int stop = Integer.MAX_VALUE;
        if (parts.length > 1) {
            start = parsePos(parts[1], "start");
            if (!range.endsWith("-")) {
                stop = start;
            }
        }
        if (parts.length > 2) {
            stop = parsePos(parts[2], "stop");
        }
        if (stop < start) {
            throw new IllegalArgumentException("stop position " + stop + " is less than start " + start + " in -p");
        }
        return new GenomicRange(chrom, start, stop);
    }

    private static int parsePos(String s, String label) {
        String sanitized = s.toLowerCase().replace("m", "000000").replace(",", "");
        try {
            return Integer.parseInt(sanitized);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid " + label + " position '" + s + "' in -p");
        }
    }

    private LogicalPlan parseStep(LogicalPlan input, String stage) {
        String s = stage.trim();
        int sp = firstSpace(s);
        String cmd = (sp < 0 ? s : s.substring(0, sp)).toLowerCase();
        String args = sp < 0 ? "" : s.substring(sp + 1).trim();
        if (NATIVE_STEPS.contains(cmd) && org.gorpipe.gornew.api.RunAsOld.covers(ctx.asOld(), cmd)) {
            // Asked to run the old gorpipe original of a native command, to compare the two.
            if (oldCommands == null) {
                throw new IllegalStateException("Cannot run " + cmd.toUpperCase()
                        + " on old gorpipe: old gorpipe is not on the classpath");
            }
            return oldCommand(input, cmd, args, OldCommand.Why.AS_OLD);
        }
        return switch (cmd) {
            case "top" -> new Limit(input, Long.parseLong(args));
            // FIRST is TOP, of one row by default; anything but a count is old gorpipe's to reject.
            case "first" -> args.isEmpty() ? new Limit(input, 1)
                    : args.matches("[0-9]{1,9}") ? new Limit(input, Integer.parseInt(args))
                    : oldCommand(input, cmd, args, OldCommand.Why.FORM_NOT_NATIVE);
            case "where" -> parseWhere(input, args);
            case "select" -> parseSelect(input, args);
            case "calc" -> parseCalc(input, args);
            case "calcifmissing" -> parseCalcs(input, "calcifmissing", args, true);
            case "throwif" -> parseThrowIf(input, args);
            case "map" -> parseMap(input, args, false, false);
            case "multimap" -> parseMap(input, args, true, false);
            case "inset" -> parseMap(input, args, false, true);
            case "split" -> orOld(nativeSplit(input, args), input, cmd, args);
            case "replace" -> parseReplace(input, args);
            case "group" -> parseGroup(input, args);
            case "merge" -> parseMerge(input, args);
            case "join" -> parseJoin(input, args, false);
            case "leftjoin" -> parseJoin(input, args, true);
            case "varjoin" -> parseVarJoin(input, args);
            case "atmax" -> parseAtExtrema(input, args, true);
            case "atmin" -> parseAtExtrema(input, args, false);
            case "write" -> parseWrite(input, args);
            case "sort" -> parseSort(input, args);
            case "rownum" -> orOld(nativeRowNumber(input, args), input, cmd, args);
            // DISTINCT takes no arguments; with any, old gorpipe reports the error.
            case "distinct" -> args.isEmpty() ? new org.gorpipe.gornew.logical.Distinct(input) : oldCommand(input, cmd, args, OldCommand.Why.FORM_NOT_NATIVE);
            case "granno" -> orOld(nativeGranno(input, args), input, cmd, args);
            case "csvsel" -> orOld(nativeCsvSel(input, args), input, cmd, args);
            default -> oldCommand(input, cmd, args, OldCommand.Why.NOT_NATIVE);
        };
    }

    /** The pipe commands gornew runs natively; every one also exists in old gorpipe. */
    static final Set<String> NATIVE_STEPS = Set.of("top", "first", "where", "select", "calc", "calcifmissing",
            "throwif", "map", "multimap", "inset", "split", "replace", "group", "merge", "join", "leftjoin", "varjoin", "atmax", "atmin", "write",
            "sort", "rownum", "granno", "distinct", "csvsel");

    /**
     * The step as old gorpipe runs it, saying why: every step the parser hands to old gorpipe
     * comes through here.
     */
    private LogicalPlan oldCommand(LogicalPlan input, String cmd, String args, OldCommand.Why why) {
        if (oldCommands == null) return new OldCommand(input, cmd, args, why);
        args = bindCreates(args);
        Schema in = input.schema();
        List<String> header = new ArrayList<>(in.size());
        for (int i = 0; i < in.size(); i++) header.add(in.field(i).name());
        return new OldCommand(input, cmd, args,
                oldCommands.resolve(cmd, header, in.genomicOrdered(), args), why);
    }

    private static final java.util.regex.Pattern NAMED = java.util.regex.Pattern.compile("\\[([^\\[\\]\\s]+)]");

    /**
     * An old command is handed the file each CREATE it names was written to. Old gorpipe's
     * session knows nothing of gornew's CREATEs, so "[__anon0__]" (an inline query) or "[#x#]"
     * reached it as a source that does not exist.
     */
    private String bindCreates(String args) {
        if (!(ctx instanceof org.gorpipe.gornew.script.ScriptContext sc) || args.indexOf('[') < 0) return args;
        java.util.regex.Matcher m = NAMED.matcher(args);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String bound = sc.namedFile(m.group(1)).map(p -> p.toAbsolutePath().toString()).orElse(m.group());
            m.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(bound));
        }
        m.appendTail(out);
        return out.toString();
    }

    private LogicalPlan parseCalc(LogicalPlan input, String args) {
        int sp = firstSpace(args);
        if (sp < 0) throw new IllegalArgumentException("calc requires <colName> <expr>");
        if (args.substring(0, sp).indexOf(',') >= 0) return parseCalcs(input, "calc", args, false);
        String col = calcColumnName(args.substring(0, sp).trim(), input.schema());
        String exprText = args.substring(sp + 1).trim();
        LogicalExpr e = nativeExpr(exprText, "calc", args);
        return e != null ? provisionally(new Calc(input, col, e), "calc", args) : oldCommand(input, "calc", args, OldCommand.Why.FORM_NOT_NATIVE);
    }

    /**
     * {@code calc <col>,<col>... <expr>,<expr>...}, and CALCIFMISSING, which adds only the columns
     * the input does not have yet: one native CALC per column added, in order. Old gorpipe works
     * every expression out against the input as it came, so one that reads a column added by the
     * same step is old gorpipe's to refuse, as is a count of expressions that is not the columns',
     * a column named as a number, and what gornew does not split as old gorpipe does. A CALC that
     * the types later show gornew would answer otherwise is handed to old gorpipe alone, as
     * {@code calc <col> <expr>}: its expression reads only the input's columns.
     */
    private LogicalPlan parseCalcs(LogicalPlan input, String cmd, String args, boolean ifMissing) {
        int sp = firstSpace(args);
        if (sp < 0) return oldCommand(input, cmd, args, OldCommand.Why.FORM_NOT_NATIVE);
        String[] names = args.substring(0, sp).split(",", -1);
        List<String> texts = splitReplaceExprs(args.substring(sp + 1).trim());
        if (texts == null || texts.size() != names.length) return oldCommand(input, cmd, args, OldCommand.Why.FORM_NOT_NATIVE);
        Schema in = input.schema();
        List<String> cols = new ArrayList<>();
        List<String> exprTexts = new ArrayList<>();
        for (int k = 0; k < names.length; k++) {
            String name = names[k].trim();
            if (name.isEmpty() || isNumber(name)) return oldCommand(input, cmd, args, OldCommand.Why.FORM_NOT_NATIVE);
            if (ifMissing && hasColumnNamed(in, name)) continue;
            cols.add(name);
            exprTexts.add(texts.get(k));
        }
        if (cols.isEmpty()) return input;
        List<LogicalExpr> exprs = new ArrayList<>(cols.size());
        for (String t : exprTexts) {
            LogicalExpr e;
            try {
                e = parseExpr(t);
            } catch (RuntimeException notGornews) {
                if (oldCommands == null) throw notGornews;
                return oldCommand(input, cmd, args, OldCommand.Why.FORM_NOT_NATIVE);
            }
            if (oldCommands != null && !NativeExpressions.shaped(e)) return oldCommand(input, cmd, args, OldCommand.Why.FORM_NOT_NATIVE);
            for (String c : cols) {
                if (!hasColumnNamed(in, c) && readsColumn(e, c)) return oldCommand(input, cmd, args, OldCommand.Why.FORM_NOT_NATIVE);
            }
            exprs.add(e);
        }
        LogicalPlan plan = input;
        for (int k = 0; k < cols.size(); k++) {
            String one = cols.get(k) + " " + exprTexts.get(k);
            LogicalExpr e = exprs.get(k);
            if (oldCommands != null) provisional.put(e, new String[] {"calc", one});
            plan = provisionally(new Calc(plan, calcColumnName(cols.get(k), plan.schema()), e), "calc", one);
        }
        return plan;
    }

    /** The MAP steps built natively while parsing, by their table: old gorpipe's arguments. */
    private final Map<Object, String[]> provisionalMaps = new java.util.IdentityHashMap<>();

    /**
     * Each native SPLIT's arguments, by its column list — which a rewritten plan's copy of the
     * step keeps — for handing it to old gorpipe if a column it splits is inferred not to be text.
     */
    private final Map<List<String>, String> provisionalSplits = new java.util.IdentityHashMap<>();

    /**
     * {@code map -c <cols> [-m <missing>] [-h] [-n <cols>] [-cis] <file>} — or {@code multimap},
     * the same with a row for each line of a key rather than the lines' values joined — of a
     * local text file —
     * a .gor, .tsv, .txt or .nor, or a CREATE's — on genomic rows, as old gorpipe's MapLookup
     * answers it. The file's header is read as NOR reads it, -h or -n taking the first line for
     * the header whatever it starts with. Everything else is old gorpipe's: its other options,
     * a nested query, NOR rows, a -c column named twice, -n by number, and a file header whose
     * names old gorpipe would not resolve back alike — one that repeats, case ignored, or is not
     * a plain name. Whether every key column is text is checked once the types are known.
     */
    private LogicalPlan parseMap(LogicalPlan input, String args, boolean multi, boolean inset) {
        String cmd = inset ? "inset" : multi ? "multimap" : "map";
        List<String> tokens = splitArgsSimply(bindCreates(args));
        if (tokens == null || !input.schema().genomicOrdered()) return oldCommand(input, cmd, args, OldCommand.Why.FORM_NOT_NATIVE);
        String cSpec = null, missing = null, nSpec = null, file = null;
        boolean header = false, cis = false, column = false, negate = false;
        for (int i = 0; i < tokens.size(); i++) {
            String t = tokens.get(i);
            switch (t) {
                case "-c", "-m", "-n" -> {
                    if (i + 1 == tokens.size()) return oldCommand(input, cmd, args, OldCommand.Why.FORM_NOT_NATIVE);
                    String v = tokens.get(++i);
                    if (t.equals("-c")) cSpec = v;
                    else if (t.equals("-n")) nSpec = v;
                    else missing = v.length() > 1 && v.startsWith("'") && v.endsWith("'") ? v.substring(1, v.length() - 1) : v;
                }
                case "-h" -> header = true;
                case "-cis" -> cis = true;
                // INSET's own: -e, which only MAP's values heed, is taken and has no effect.
                case "-b", "-not", "-e" -> {
                    if (!inset) return oldCommand(input, cmd, args, OldCommand.Why.FORM_NOT_NATIVE);
                    if (t.equals("-b")) column = true;
                    if (t.equals("-not")) negate = true;
                }
                default -> {
                    if (t.startsWith("-") || file != null) return oldCommand(input, cmd, args, OldCommand.Why.FORM_NOT_NATIVE);
                    file = t;
                }
            }
        }
        if (inset && (missing != null || nSpec != null)) return oldCommand(input, cmd, args, OldCommand.Why.FORM_NOT_NATIVE);
        if (cSpec == null || file == null || file.startsWith("<(") || file.contains("://")) {
            return oldCommand(input, cmd, args, OldCommand.Why.FORM_NOT_NATIVE);
        }
        Schema in = input.schema();
        List<String> keys;
        try {
            keys = org.gorpipe.gornew.logical.ColumnSpecs.resolve(cSpec, in);
        } catch (RuntimeException notGornews) {
            return oldCommand(input, cmd, args, OldCommand.Why.FORM_NOT_NATIVE);
        }
        if (keys.size() != cSpec.split("[,;]").length || new java.util.HashSet<>(keys).size() != keys.size()) {
            return oldCommand(input, cmd, args, OldCommand.Why.FORM_NOT_NATIVE);
        }
        String lower = file.toLowerCase(java.util.Locale.ROOT);
        if (NOR_TEXT.stream().noneMatch(lower::endsWith)) return oldCommand(input, cmd, args, OldCommand.Why.FORM_NOT_NATIVE);
        java.nio.file.Path local;
        try {
            local = java.nio.file.Paths.get(inProject(file));
        } catch (java.nio.file.InvalidPathException notAPath) {
            return oldCommand(input, cmd, args, OldCommand.Why.FORM_NOT_NATIVE);
        }
        if (!java.nio.file.Files.isRegularFile(local)) return oldCommand(input, cmd, args, OldCommand.Why.FORM_NOT_NATIVE);
        String first;
        int pragmas = 0;
        try (java.io.BufferedReader r = lenientReader(local)) {
            first = r.readLine();
            while (first != null && first.startsWith("##")) {
                pragmas++;
                first = r.readLine();
            }
        } catch (java.io.IOException | java.io.UncheckedIOException e) {
            return oldCommand(input, cmd, args, OldCommand.Why.FORM_NOT_NATIVE);
        }
        if (first == null) return oldCommand(input, cmd, args, OldCommand.Why.FORM_NOT_NATIVE);
        List<String> fileCols;
        int skip;
        if (header || nSpec != null || first.startsWith("#")) {
            if (first.isEmpty()) return oldCommand(input, cmd, args, OldCommand.Why.FORM_NOT_NATIVE);
            fileCols = List.of((first.startsWith("#") ? first.substring(1) : first).split("\t", -1));
            skip = pragmas + 1;
        } else {
            if (pragmas > 0 || first.isEmpty()) return oldCommand(input, cmd, args, OldCommand.Why.FORM_NOT_NATIVE);
            int n = first.split("\t", -1).length;
            fileCols = new ArrayList<>();
            for (int i = 1; i <= n; i++) fileCols.add("col" + i);
            skip = 0;
        }
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (String c : fileCols) {
            if (!plainColumnName(c) || !seen.add(c.toUpperCase())) return oldCommand(input, cmd, args, OldCommand.Why.FORM_NOT_NATIVE);
        }
        int ic = keys.size();
        if (inset) {
            if (fileCols.size() < ic) return oldCommand(input, cmd, args, OldCommand.Why.FORM_NOT_NATIVE);
            String name = null;
            if (column) {
                // The header old gorpipe gives: inSet, given x until it is new, case ignored.
                java.util.Set<String> used = new java.util.HashSet<>();
                for (var f : in.fields()) used.add(f.name().toUpperCase());
                name = "inSet";
                while (used.contains(name.toUpperCase())) name = name + "x";
            }
            org.gorpipe.gornew.physical.MapTable set =
                    new org.gorpipe.gornew.physical.MapTable(local, skip, ic, new int[0], cis);
            if (oldCommands != null) provisionalMaps.put(set, new String[]{cmd, args});
            return new org.gorpipe.gornew.logical.InSet(input, local.toString(), keys, negate, name, cis, set);
        }
        if (fileCols.size() <= ic) return oldCommand(input, cmd, args, OldCommand.Why.FORM_NOT_NATIVE);
        List<String> names = new ArrayList<>();
        List<Integer> idx = new ArrayList<>();
        if (nSpec != null) {
            for (String n : nSpec.split(",", -1)) {
                int at = -1;
                for (int i = 0; i < fileCols.size(); i++) if (fileCols.get(i).equalsIgnoreCase(n)) at = i;
                if (!plainColumnName(n) || at < 0) return oldCommand(input, cmd, args, OldCommand.Why.FORM_NOT_NATIVE);
                names.add(n);
                idx.add(at);
            }
            if (fileCols.size() - ic < idx.size()) return oldCommand(input, cmd, args, OldCommand.Why.FORM_NOT_NATIVE);
        } else {
            for (int i = ic; i < fileCols.size(); i++) {
                names.add(fileCols.get(i));
                idx.add(i);
            }
        }
        // The header old gorpipe gives: each name with its odd characters made x, and one the
        // header has already, case ignored, given x until it is new.
        java.util.Set<String> used = new java.util.HashSet<>();
        for (var f : in.fields()) used.add(f.name().toUpperCase());
        List<String> outNames = new ArrayList<>(names.size());
        for (String n : names) {
            String o = calcColumnName(n, Schema.of(List.of()));
            while (used.contains(o.toUpperCase())) o = o + "x";
            used.add(o.toUpperCase());
            outNames.add(o);
        }
        int[] outIdx = idx.stream().mapToInt(Integer::intValue).toArray();
        org.gorpipe.gornew.physical.MapTable table =
                new org.gorpipe.gornew.physical.MapTable(local, skip, ic, outIdx, cis, multi);
        org.gorpipe.gornew.logical.MapLookup step = new org.gorpipe.gornew.logical.MapLookup(input,
                local.toString(), keys, outNames, outIdx, missing, cis, table, multi);
        if (oldCommands != null) provisionalMaps.put(table, new String[]{cmd, args});
        return step;
    }

    /**
     * A name old gorpipe resolves back to its own column: not a number, which it takes for a
     * position, and none of the characters its column lists treat specially.
     */
    private static boolean plainColumnName(String name) {
        if (name.isEmpty() || isNumber(name)) return false;
        for (int i = 0; i < name.length(); i++) {
            if (",;-*#$[]'\" \t".indexOf(name.charAt(i)) >= 0) return false;
        }
        return true;
    }

    /** Whether the schema has a column of this name, case ignored, as CALCIFMISSING looks. */
    private static boolean hasColumnNamed(Schema s, String name) {
        for (var f : s.fields()) if (f.name().equalsIgnoreCase(name)) return true;
        return false;
    }

    /** Whether old gorpipe takes the text for a number, which it refuses as a column's name. */
    private static boolean isNumber(String s) {
        try {
            Double.parseDouble(s.trim());
            return true;
        } catch (NumberFormatException notANumber) {
            return false;
        }
    }

    /**
     * {@code throwif [-retriable] [-m <message>] <condition>}. What gornew does not split as old
     * gorpipe does — double quotes or braces outside single quotes, unbalanced quotes or
     * parentheses, an option without its value — is old gorpipe's.
     */
    private LogicalPlan parseThrowIf(LogicalPlan input, String args) {
        List<String> tokens = splitArgsSimply(args);
        if (tokens == null) return oldCommand(input, "throwif", args, OldCommand.Why.FORM_NOT_NATIVE);
        String message = null;
        boolean retriable = false;
        List<String> cond = new ArrayList<>();
        for (int i = 0; i < tokens.size(); i++) {
            String t = tokens.get(i);
            if (t.equals("-retriable")) {
                retriable = true;
            } else if (t.equals("-m")) {
                if (i + 1 == tokens.size()) return oldCommand(input, "throwif", args, OldCommand.Why.FORM_NOT_NATIVE);
                String m = tokens.get(++i);
                message = m.length() > 1 && m.startsWith("'") && m.endsWith("'") ? m.substring(1, m.length() - 1) : m;
            } else {
                cond.add(t);
            }
        }
        if (cond.isEmpty()) return oldCommand(input, "throwif", args, OldCommand.Why.FORM_NOT_NATIVE);
        String source = String.join(" ", cond);
        LogicalExpr e = nativeExpr(source, "throwif", args);
        if (e == null) return oldCommand(input, "throwif", args, OldCommand.Why.FORM_NOT_NATIVE);
        return provisionally(new org.gorpipe.gornew.logical.ThrowIf(input, e, message, retriable, source),
                "throwif", args);
    }

    /**
     * A command's arguments split on spaces, as old gorpipe splits them, for the arguments gornew
     * splits alike: a single-quoted value or a parenthesis is kept whole. Null for anything else.
     */
    static List<String> splitArgsSimply(String args) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean quoted = false;
        int depth = 0;
        for (int i = 0; i < args.length(); i++) {
            char c = args.charAt(i);
            if (c == '\\') return null;
            if (c == '\'') {
                quoted = !quoted;
            } else if (!quoted) {
                if (c == '"' || c == '{' || c == '}' || c == '[' || c == ']') return null;
                if (c == '(') depth++;
                if (c == ')' && --depth < 0) return null;
                if (Character.isWhitespace(c) && depth == 0) {
                    if (!cur.isEmpty()) out.add(cur.toString());
                    cur.setLength(0);
                    continue;
                }
            }
            cur.append(c);
        }
        if (quoted || depth != 0) return null;
        if (!cur.isEmpty()) out.add(cur.toString());
        return out;
    }

    /** The placeholder {@code #rc} is parsed as, before it is the column replaced. */
    private static final String REPLACED = "__replaced_column__";

    /**
     * {@code replace <columns> <expr>[,<expr>...]}: one expression for every column, or one for
     * each; {@code #rc} is the column being replaced. Chrom and Pos are never replaced, as old
     * gorpipe leaves them out of the columns. Old gorpipe reads {@code #rc} as text, so an
     * expression that reads it is gornew's only for a column of text — checked once the types
     * are known. What gornew does not read as old gorpipe does is old gorpipe's: double quotes
     * outside a quoted value, a column list it does not resolve, or a count of expressions that
     * is neither one nor the columns'.
     */
    private LogicalPlan parseReplace(LogicalPlan input, String args) {
        int sp = firstSpace(args);
        if (sp < 0) return oldCommand(input, "replace", args, OldCommand.Why.FORM_NOT_NATIVE);
        String spec = args.substring(0, sp).trim();
        String formula = args.substring(sp + 1).trim();
        List<String> texts = splitReplaceExprs(formula);
        if (texts == null) return oldCommand(input, "replace", args, OldCommand.Why.FORM_NOT_NATIVE);
        Schema in = input.schema();
        List<String> columns = new ArrayList<>();
        try {
            for (String c : org.gorpipe.gornew.logical.ColumnSpecs.resolve(spec, in)) {
                int i = in.indexOf(c);
                if (i >= 2) columns.add(in.field(i).name());
            }
        } catch (RuntimeException notGornews) {
            return oldCommand(input, "replace", args, OldCommand.Why.FORM_NOT_NATIVE);
        }
        if (columns.isEmpty() || (texts.size() != 1 && texts.size() != columns.size())) {
            return oldCommand(input, "replace", args, OldCommand.Why.FORM_NOT_NATIVE);
        }
        List<LogicalExpr> parsed = new ArrayList<>(texts.size());
        for (String t : texts) {
            String withPlaceholder = replacedColumnAsPlaceholder(t);
            LogicalExpr e;
            try {
                e = parseExpr(withPlaceholder);
            } catch (RuntimeException notGornews) {
                if (oldCommands == null) throw notGornews;
                return oldCommand(input, "replace", args, OldCommand.Why.FORM_NOT_NATIVE);
            }
            if (oldCommands != null && !NativeExpressions.shaped(e)) return oldCommand(input, "replace", args, OldCommand.Why.FORM_NOT_NATIVE);
            parsed.add(e);
        }
        List<LogicalExpr> exprs = new ArrayList<>(columns.size());
        boolean[] readsReplaced = new boolean[columns.size()];
        for (int k = 0; k < columns.size(); k++) {
            LogicalExpr e = parsed.get(parsed.size() == 1 ? 0 : k);
            readsReplaced[k] = readsColumn(e, REPLACED);
            exprs.add(renameColumn(e, REPLACED, columns.get(k)));
        }
        org.gorpipe.gornew.logical.Replace step = new org.gorpipe.gornew.logical.Replace(input, columns, exprs);
        if (oldCommands != null) {
            provisionalReplaces.put(step.exprs(), readsReplaced);
            replaceArgs.put(step.exprs(), args);
        }
        return provisionally(step, "replace", args);
    }

    /** The REPLACE steps built natively while parsing, by their expressions: which read #rc. */
    private final Map<List<LogicalExpr>, boolean[]> provisionalReplaces = new java.util.IdentityHashMap<>();

    private final Map<List<LogicalExpr>, String> replaceArgs = new java.util.IdentityHashMap<>();

    /** Whether gornew answers this REPLACE, its input's types known, as old gorpipe does. */
    private static boolean replacesAlike(org.gorpipe.gornew.logical.Replace r, boolean[] readsReplaced) {
        Schema in = r.input().schema();
        for (int k = 0; k < r.columns().size(); k++) {
            LogicalExpr e = r.exprs().get(k);
            if (!NativeExpressions.supported(e, in)) return false;
            if (e.resolveType(in) == org.gorpipe.gornew.api.DataType.BOOLEAN) return false;
            if (readsReplaced[k] && in.field(in.indexOf(r.columns().get(k))).type()
                    != org.gorpipe.gornew.api.DataType.STRING) return false;
        }
        return true;
    }

    /**
     * REPLACE's expressions, split on the commas between them; null where the formula has what
     * gornew does not split as old gorpipe does: double quotes outside single ones, a backslash,
     * brackets or unbalanced parentheses.
     */
    static List<String> splitReplaceExprs(String formula) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean quoted = false;
        int depth = 0;
        for (int i = 0; i < formula.length(); i++) {
            char c = formula.charAt(i);
            if (c == '\\') return null;
            if (c == '\'') quoted = !quoted;
            else if (!quoted) {
                if (c == '"' || c == '[' || c == ']' || c == '{' || c == '}') return null;
                if (c == '(') depth++;
                if (c == ')' && --depth < 0) return null;
                if (c == ',' && depth == 0) {
                    out.add(cur.toString().trim());
                    cur.setLength(0);
                    continue;
                }
            }
            cur.append(c);
        }
        if (quoted || depth != 0) return null;
        out.add(cur.toString().trim());
        for (String e : out) if (e.isEmpty()) return null;
        return out;
    }

    /** The expression with {@code #rc} (or {@code $rc}) outside quotes as {@link #REPLACED}. */
    private static String replacedColumnAsPlaceholder(String expr) {
        StringBuilder sb = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < expr.length(); i++) {
            char c = expr.charAt(i);
            if (c == '\'') quoted = !quoted;
            if (!quoted && (c == '#' || c == '$') && expr.regionMatches(true, i + 1, "rc", 0, 2)
                    && (i + 3 == expr.length() || !(Character.isLetterOrDigit(expr.charAt(i + 3))
                        || expr.charAt(i + 3) == '_'))) {
                sb.append(' ').append(REPLACED).append(' ');
                i += 2;
                continue;
            }
            sb.append(c);
        }
        return sb.toString();
    }

    private static boolean readsColumn(LogicalExpr e, String name) {
        List<String> read = new ArrayList<>();
        org.gorpipe.gornew.logical.Expressions.collectColumns(e, read);
        return read.stream().anyMatch(name::equalsIgnoreCase);
    }

    private static LogicalExpr renameColumn(LogicalExpr e, String from, String to) {
        return switch (e) {
            case org.gorpipe.gornew.logical.Column c -> c.name().equalsIgnoreCase(from)
                    ? new org.gorpipe.gornew.logical.Column(to) : c;
            case Literal l -> l;
            case org.gorpipe.gornew.logical.BinaryExpr b -> new org.gorpipe.gornew.logical.BinaryExpr(
                    renameColumn(b.left(), from, to), b.op(), renameColumn(b.right(), from, to));
            case org.gorpipe.gornew.logical.FunctionCall f -> new org.gorpipe.gornew.logical.FunctionCall(
                    f.name(), f.args().stream().map(a -> renameColumn(a, from, to)).toList());
        };
    }

    /** Old gorpipe's {@code gor.iterators.allowDuplicateColumns}: rename a duplicate, not refuse it. */
    static final String ALLOW_DUPLICATE_COLUMNS = "gor.iterators.allowDuplicateColumns";

    /**
     * The name a CALC gives its column, as old gorpipe's header check gives it: each of
     * {@code \ / * + - ' $ ; ,} becomes {@code x}, and a name the input has already, in any case,
     * is refused when the step is planned ({@link Calc#schema}) — or, where old gorpipe is told to
     * allow duplicate columns, has {@code x} added until it is new.
     */
    static String calcColumnName(String name, Schema input) {
        StringBuilder sb = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            sb.append("\\/*+-'$;,".indexOf(c) >= 0 ? 'x' : c);
        }
        String col = sb.toString();
        if (Boolean.parseBoolean(System.getProperty(ALLOW_DUPLICATE_COLUMNS, "false"))) {
            while (input.indexOf(col) >= 0) col = col + "x";
        }
        return col;
    }

    private LogicalPlan parseWhere(LogicalPlan input, String args) {
        LogicalExpr e = nativeExpr(args, "where", args);
        return e != null ? provisionally(new Selection(input, e), "where", args) : oldCommand(input, "where", args, OldCommand.Why.FORM_NOT_NATIVE);
    }

    /**
     * A step built natively for now, or old gorpipe's when its output cannot even be worked out
     * from the types known while parsing — a function given text where it takes a number, before
     * the text is known to be numbers. Such a step would stop the types of the sources being
     * worked out at all, for every other step of the query too.
     */
    private LogicalPlan provisionally(LogicalPlan step, String cmd, String args) {
        if (oldCommands == null) return step;
        try {
            step.schema();
            return step;
        } catch (RuntimeException unresolved) {
            return oldCommand(step.children().get(0), cmd, args, OldCommand.Why.TYPES_UNKNOWN);
        }
    }

    /**
     * The expression as gornew evaluates it, or null when old gorpipe is here to evaluate what
     * gornew does not as it does (see {@link NativeExpressions}). Without old gorpipe the
     * expression is gornew's, or refused as gornew refuses it. One that may be gornew's is so only
     * provisionally, until the types of the sources are known.
     */
    private LogicalExpr nativeExpr(String text, String cmd, String args) {
        if (oldCommands == null) return parseExpr(text);
        LogicalExpr e;
        try {
            e = parseExpr(text);
        } catch (RuntimeException notGornews) {
            return null;
        }
        if (!NativeExpressions.shaped(e)) return null;
        provisional.put(e, new String[] {cmd, args});
        return e;
    }

    /**
     * {@code sort [<binSize>|CHROM|GENOME] [-c col[:r|:n|:rn][,...]]}, matching old gorpipe. The
     * bin size is required there; gornew also accepts a bare {@code sort}, which means GENOME.
     */
    private static boolean groupNeedsOld(List<String> parts) {
        for (int i = 1; i < parts.size(); i++) {
            String t = parts.get(i).toLowerCase(java.util.Locale.ROOT);
            String next = i + 1 < parts.size() ? parts.get(i + 1) : null;
            if (t.equals("-ordered") || t.equals("-notruncate")) return true;
            if (t.equals("-steps") && !"1".equals(next)) return true;
            if (t.equals("-len")) {
                try {
                    if (next == null || Integer.parseInt(next) < 10) return true;
                } catch (NumberFormatException e) {
                    return true;
                }
            }
        }
        return false;
    }

    private LogicalPlan parseSort(LogicalPlan input, String args) {
        String trimmed = args.trim();
        if (trimmed.isEmpty()) return new Sort(input);

        String[] parts = trimmed.split("\\s+");
        BinMode mode = BinMode.GENOME;
        int window = 0;
        int i = 0;
        if (!parts[0].startsWith("-")) {
            String head = parts[0].toLowerCase();
            if (head.startsWith("gen")) {
                mode = BinMode.GENOME;
            } else if (head.startsWith("chr")) {
                // Old gorpipe treats CHROM as a 500Mbp window, wide enough for any chromosome.
                mode = BinMode.CHROM;
                window = 500_000_000;
            } else {
                try {
                    window = Integer.parseInt(parts[0]);
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException(
                            "sort expects a bin size, CHROM or GENOME, got '" + parts[0] + "'");
                }
                if (window < 1) throw new IllegalArgumentException("sort bin size must be at least 1");
                mode = BinMode.NUMERIC;
            }
            i = 1;
        }

        List<SortCol> cols = new ArrayList<>();
        while (i < parts.length) {
            if (!parts[i].equalsIgnoreCase("-c")) {
                throw new IllegalArgumentException("Unknown sort option: " + parts[i]);
            }
            if (i + 1 >= parts.length) throw new IllegalArgumentException("-c requires a column list");
            for (String spec : parts[i + 1].split(",")) {
                if (!spec.isBlank()) cols.add(SortCol.parse(spec));
            }
            i += 2;
        }
        return new Sort(input, mode, window, cols);
    }

    /**
     * {@code group <binSize|CHROM|GEN> [-gc c] [-ic c] [-fc c] [-sc c] [-ac c] [flags]}, matching
     * old gorpipe. Aggregates are bare flags there — {@code -count -cdist -min -med -max -dis -set
     * -lis -avg -std -sum} — and the columns they apply to come from the column-list options.
     *
     * gornew's own older spelling, {@code -sum <col>}, still works: a value directly after an
     * aggregate flag is taken as its column when no column-list option was given.
     */
    /**
     * GROUP. Run natively but for what gornew does not do as old gorpipe does: -ordered (a group
     * for each run of rows with the same key, rather than for each key in a bin), -steps (sliding
     * bins), -notruncate (a list longer than -len fails the query), and a -len old gorpipe
     * rejects. (-h is passed over: old gorpipe's GROUP -h writes
     * the input's header over rows of the group's columns.) Those run on old gorpipe through its adapter.
     */
    private LogicalPlan parseGroup(LogicalPlan input, String args) {
        List<String> parts = tokenizeArgs(args.trim());
        if (parts.isEmpty()) {
            throw new IllegalArgumentException("group requires a bin size");
        }
        if (oldCommands != null && groupNeedsOld(parts)) return oldCommand(input, "group", args, OldCommand.Why.FORM_NOT_NATIVE);
        // GROUP on NOR rows takes no bin and groups them all; gornew's groups genomic rows only.
        if (oldCommands != null && !input.schema().genomicOrdered()) return oldCommand(input, "group", args, OldCommand.Why.FORM_NOT_NATIVE);
        BinMode mode;
        int binSize;
        String head = parts.get(0).toLowerCase();
        if (head.startsWith("chr")) {
            mode = BinMode.CHROM;
            binSize = 0;
        } else if (head.startsWith("gen")) {
            mode = BinMode.GENOME;
            binSize = 0;
        } else {
            mode = BinMode.NUMERIC;
            binSize = Integer.parseInt(parts.get(0));
        }

        Schema in = input.schema();
        Set<AggFn> flags = new LinkedHashSet<>();
        List<String> gcCols = new ArrayList<>();
        List<String> icCols = new ArrayList<>();
        List<String> fcCols = new ArrayList<>();
        List<String> acCols = new ArrayList<>();
        List<AggSpec> legacy = new ArrayList<>();
        int setLen = 10000;
        String sep = ",";
        boolean useCount = false;
        boolean useCdist = false;

        int i = 1;
        while (i < parts.size()) {
            String flag = parts.get(i).toLowerCase();
            String next = i + 1 < parts.size() ? parts.get(i + 1) : null;
            boolean nextIsValue = next != null && !next.startsWith("-");
            switch (flag) {
                case "-gc", "-ic", "-fc", "-sc", "-ac" -> {
                    if (next == null) throw new IllegalArgumentException(flag + " requires a column list");
                    List<String> resolved = ColumnSpecs.resolve(next, in);
                    switch (flag) {
                        case "-gc" -> gcCols.addAll(resolved);
                        case "-ic" -> icCols.addAll(resolved);
                        case "-fc" -> fcCols.addAll(resolved);
                        // -sc is old gorpipe's alias for -ac.
                        default -> acCols.addAll(resolved);
                    }
                    i += 2;
                }
                case "-len" -> {
                    if (next == null) throw new IllegalArgumentException("-len requires a value");
                    setLen = Integer.parseInt(next);
                    i += 2;
                }
                case "-s" -> {
                    if (next == null) throw new IllegalArgumentException("-s requires a separator");
                    sep = stripQuotes(next);
                    i += 2;
                }
                case "-count" -> { useCount = true; i++; }
                case "-cdist" -> { useCdist = true; i++; }
                case "-ordered", "-notruncate", "-h" -> i++;
                case "-steps" -> {
                    if (next == null) throw new IllegalArgumentException("-steps requires a value");
                    // Sliding windows are not implemented; only the default of one step is valid.
                    if (!next.equals("1")) {
                        throw new IllegalArgumentException("group -steps is not supported by gornew yet");
                    }
                    i += 2;
                }
                default -> {
                    AggFn fn = aggFlag(flag);
                    if (fn == null) throw new IllegalArgumentException("Unknown group flag: " + parts.get(i));
                    if (nextIsValue) {
                        // gornew's legacy "-sum <col>" spelling: the column kind comes from the
                        // schema rather than from an -ic/-fc option.
                        String col = ColumnSpecs.resolve(next, in).get(0);
                        AggSpec.ColKind kind = in.field(in.indexOf(col)).type() == DataType.INT
                                ? AggSpec.ColKind.INT
                                : AggSpec.ColKind.FLOAT;
                        legacy.add(AggSpec.of(fn, col, kind));
                        i += 2;
                    } else {
                        flags.add(fn);
                        i++;
                    }
                }
            }
        }

        for (String g : gcCols) {
            if (icCols.contains(g) || fcCols.contains(g) || acCols.contains(g)) {
                throw new IllegalArgumentException("Grouping column " + g + " is selected for aggregation.");
            }
        }
        // Old gorpipe's precedence: a column named more than once counts as the narrowest kind.
        acCols.removeIf(c -> icCols.contains(c) || fcCols.contains(c));
        icCols.removeIf(fcCols::contains);

        List<AggSpec> aggs = new ArrayList<>();
        if (useCount) aggs.add(AggSpec.count());
        if (useCdist) aggs.add(AggSpec.cdist());
        if (!flags.isEmpty() && icCols.isEmpty() && fcCols.isEmpty() && acCols.isEmpty()) {
            throw new IllegalArgumentException("No columns selected for aggregation. Use -gc, -sc, "
                    + "-ic, or -fc to specify which columns should be aggregated.");
        }
        // Aggregates are emitted per column in schema order, then per function in old's fixed order.
        for (int c = 0; c < in.size(); c++) {
            String name = in.field(c).name();
            AggSpec.ColKind kind;
            if (icCols.contains(name)) kind = AggSpec.ColKind.INT;
            else if (fcCols.contains(name)) kind = AggSpec.ColKind.FLOAT;
            else if (acCols.contains(name)) kind = AggSpec.ColKind.ANY;
            else continue;
            for (AggFn fn : AggFn.EMIT_ORDER) {
                if (!flags.contains(fn)) continue;
                if (fn.numericOnly() && kind == AggSpec.ColKind.ANY) continue;
                aggs.add(AggSpec.of(fn, name, kind));
            }
        }
        aggs.addAll(legacy);

        return new GroupWindow(input, mode, binSize, aggs, gcCols, setLen, sep);
    }

    private static AggFn aggFlag(String flag) {
        return switch (flag) {
            case "-min" -> AggFn.MIN;
            case "-med" -> AggFn.MED;
            case "-max" -> AggFn.MAX;
            case "-set" -> AggFn.SET;
            case "-lis" -> AggFn.LIS;
            case "-dis" -> AggFn.DIS;
            case "-avg" -> AggFn.AVG;
            case "-std" -> AggFn.STD;
            case "-sum" -> AggFn.SUM;
            default -> null;
        };
    }

    private static String stripQuotes(String s) {
        if (s.length() >= 2 && (s.charAt(0) == '\'' || s.charAt(0) == '"')
                && s.charAt(s.length() - 1) == s.charAt(0)) {
            return s.substring(1, s.length() - 1);
        }
        return s;
    }

    /**
     * MERGE. gornew implements its options -s, -i, -u, -e and -c. A MERGE old gorpipe reads in a
     * way gornew does not runs on old gorpipe through its adapter: a -c column given by number,
     * range or wildcard, one not among the merged columns, or one the right side does not have at
     * the same place as the left, since old gorpipe compares whatever the right side has there;
     * an input that is not genomically ordered (NOR), or one of more than a thousand columns.
     *
     * Rows at the same position go left first, or in the order of the -c columns: unlike old
     * gorpipe, which orders them by the rest of their text without -c.
     */
    private LogicalPlan parseMerge(LogicalPlan input, String args) {
        if (args.trim().isEmpty()) throw new IllegalArgumentException("merge requires a path");
        LogicalPlan plan = nativeMerge(input, args);
        if (plan != null) return plan;
        if (oldCommands == null) {
            throw new IllegalArgumentException("MERGE " + args
                    + ": this merge is not implemented natively, and old gorpipe is not on the classpath");
        }
        return oldCommand(input, "merge", args, OldCommand.Why.FORM_NOT_NATIVE);
    }

    /** MERGE as gornew runs it, or null when it is to run on old gorpipe. */
    private LogicalPlan nativeMerge(LogicalPlan input, String args) {
        if (!input.schema().genomicOrdered()) return null;
        List<String> toks = tokenizeArgs(args.trim());
        String path = null;
        String cols = null;
        String empty = null;
        Set<String> flags = new HashSet<>();
        for (int i = 0; i < toks.size(); i++) {
            String t = toks.get(i);
            if (t.equals("-c") || t.equals("-e")) {
                if (i + 1 >= toks.size() || (t.equals("-c") ? cols : empty) != null) return null;
                if (t.equals("-c")) cols = toks.get(++i);
                else empty = toks.get(++i);
            } else if (t.equals("-s") || t.equals("-i") || t.equals("-u")) {
                if (!flags.add(t)) return null;
            } else if (t.startsWith("-") || path != null) {
                return null;
            } else {
                path = t;
            }
        }
        if (path == null || (empty != null && hasQuoting(empty))) return null;
        DataSource src = ctx.open(path);
        LogicalPlan right = new Scan(path, src);
        Schema ls = input.schema();
        Schema rs = right.schema();
        // Old gorpipe matches only the first thousand columns' names.
        if (ls.size() > 1000 || rs.size() > 1000 || !rs.genomicOrdered()) return null;
        List<SortCol> tie = new ArrayList<>();
        if (cols != null) {
            for (String spec : cols.split(",", -1)) {
                SortCol c = SortCol.parse(spec);
                String name = c.name();
                if (name.isEmpty() || !name.matches("[A-Za-z_][A-Za-z0-9_]*")) return null;
                int at = -1;
                for (int k = 0; k < ls.size(); k++) {
                    if (ls.field(k).name().equalsIgnoreCase(name)) {
                        if (at >= 0) return null;
                        at = k;
                    }
                }
                if (at < 2 || at >= rs.size() || !rs.field(at).name().equalsIgnoreCase(name)) return null;
                tie.add(new SortCol(ls.field(at).name(), c.reverse(), c.numeric()));
            }
        }
        Merge merge = new Merge(input, right, tie, flags.contains("-i"), flags.contains("-s"),
                empty == null ? "" : empty);
        // The -c columns are compared in the merged rows, so each must be one of them, by name,
        // and come from the same column of both sides.
        if (!tie.isEmpty()) {
            Schema out = merge.schema();
            int[] la = merge.leftLayout();
            int[] ra = merge.rightLayout();
            for (SortCol c : tie) {
                int j = out.indexOf(c.name());
                int at = ls.indexOf(c.name());
                if (j < 0 || la[j] != at || ra[j] != at) return null;
            }
        }
        return merge;
    }

    /**
     * JOIN and LEFTJOIN. gornew implements the point-on-point join, {@code -snpsnp}, of a file:
     * JOIN's inner form, and its outer form — LEFTJOIN, or JOIN {@code -l} — with {@code -e} for
     * what a left row without a match is given. Every other form — another kind of join, or any
     * other option — runs on old gorpipe through its adapter, so it answers, or fails, as old
     * gorpipe does; read natively, such an option was taken for the file's name.
     */
    /**
     * WRITE runs on old gorpipe when it is here, so the file and its side files (.meta with its
     * line count, MD5 and range; the index; a link file) are old gorpipe's own. Natively run are
     * a .arrow file, which old gorpipe does not write, and, without old gorpipe, one file with no
     * options, which has no .meta. Read natively, options
     * were taken for part of the file's name.
     */
    private LogicalPlan parseWrite(LogicalPlan input, String args) {
        List<String> toks = tokenizeArgs(args.trim());
        boolean plain = toks.size() == 1 && !toks.get(0).startsWith("-");
        // Arrow is gornew's own; old gorpipe does not write it.
        if (plain && (oldCommands == null || stripQuotes(toks.get(0)).toLowerCase(java.util.Locale.ROOT).endsWith(".arrow"))) {
            return new Write(input, stripQuotes(toks.get(0)));
        }
        if (oldCommands == null) {
            throw new IllegalArgumentException("WRITE " + args
                    + ": these options are not implemented natively, and old gorpipe is not on the classpath");
        }
        return oldCommand(input, "write", args, OldCommand.Why.FORM_NOT_NATIVE);
    }

    private LogicalPlan parseJoin(LogicalPlan input, String args, boolean leftOuter) {
        LogicalPlan plan = nativeJoin(input, args, leftOuter);
        if (plan == null) plan = nativeSegJoin(input, args, leftOuter);
        if (plan != null) return plan;
        String name = leftOuter ? "leftjoin" : "join";
        if (oldCommands == null) {
            throw new IllegalArgumentException(name.toUpperCase(java.util.Locale.ROOT) + " " + args
                    + ": these options are not implemented natively, and old gorpipe is not on the classpath");
        }
        return oldCommand(input, name, args, OldCommand.Why.FORM_NOT_NATIVE);
    }

    /** The native join, or null if the arguments ask for anything it does not do. */
    private LogicalPlan nativeJoin(LogicalPlan input, String args, boolean leftOuter) {
        List<String> toks = tokenizeArgs(args);
        String path = null;
        String empty = null;
        boolean snpsnp = false;
        boolean left = leftOuter;
        for (int i = 0; i < toks.size(); i++) {
            String raw = toks.get(i);
            String t = raw.toLowerCase(java.util.Locale.ROOT);
            if (t.equals("-snpsnp")) {
                if (snpsnp) return null;
                snpsnp = true;
            } else if (t.equals("-l") && !leftOuter) {
                if (left) return null;
                left = true;
            } else if (t.equals("-e")) {
                if (empty != null || i + 1 >= toks.size()) return null;
                empty = toks.get(++i);
                if (empty.startsWith("'") || empty.startsWith("\"")) return null;
            } else if (t.startsWith("-") || path != null) {
                return null;
            } else {
                path = raw;
            }
        }
        // Old gorpipe asks for the kind of join, and -e only fills the rows of an outer join.
        if (!snpsnp || path == null || (empty != null && !left)) return null;
        DataSource rightSrc = ctx.open(path);
        LogicalPlan right = new Scan(path, rightSrc);
        if (!right.schema().genomicOrdered()) return null;
        String fill = empty == null ? "" : empty;
        return left ? new LeftJoin(input, right, fill) : new Join(input, right, fill);
    }

    private static final Set<String> SEGJOIN_TYPES = Set.of("-snpsnp", "-snpseg", "-segseg", "-segsnp", "-varseg");
    private static final Set<String> SEGJOIN_FLAGS = Set.of("-r", "-l", "-i", "-ic", "-n", "-xcis");
    private static final Set<String> SEGJOIN_VALUES = Set.of("-f", "-e", "-xl", "-xr", "-maxseg", "-rprefix",
            "-ref", "-refl");
    /** A nested query, which old gorpipe reads as a source rather than a file. */
    private static final java.util.regex.Pattern NESTED = java.util.regex.Pattern.compile("\\[__anon\\d+__]");

    /**
     * JOIN of positions, segments and variants as gornew runs it ({@link SegJoin}), or null when
     * it is to run on old gorpipe: options gornew does not implement — -ir, -t, -c, -m, -o, -s,
     * -p, -lstop, -rstop, -segvar, -refr, -stdin — and any use of these that old gorpipe rejects,
     * so that it says why.
     */
    private LogicalPlan nativeSegJoin(LogicalPlan input, String args, boolean leftOuter) {
        Set<String> flags = new HashSet<>();
        Map<String, String> values = new HashMap<>();
        String type = null;
        String path = null;
        List<String> toks = tokenizeArgs(args);
        for (int i = 0; i < toks.size(); i++) {
            String t = toks.get(i);
            if (SEGJOIN_TYPES.contains(t)) {
                if (type != null) return null;
                type = t;
            } else if (SEGJOIN_FLAGS.contains(t)) {
                if (!flags.add(t)) return null;
            } else if (SEGJOIN_VALUES.contains(t)) {
                if (i + 1 >= toks.size() || values.containsKey(t)) return null;
                values.put(t, toks.get(++i));
            } else if (t.startsWith("-") || path != null) {
                return null;
            } else {
                path = t;
            }
        }
        if (leftOuter && !flags.add("-l")) return null;
        // A nested query not made a CREATE, as outside a script, is old gorpipe's to read.
        if (type == null || path == null || path.startsWith("<(") || !input.schema().genomicOrdered()) return null;
        boolean l = flags.contains("-l");
        boolean i = flags.contains("-i");
        boolean n = flags.contains("-n");
        boolean ic = flags.contains("-ic");
        if ((i && (l || n)) || (n && l) || (ic && (l || i || n))) return null;
        if (values.containsKey("-xl") != values.containsKey("-xr")) return null;
        if (!type.equals("-varseg") && (values.containsKey("-ref") || values.containsKey("-refl"))) return null;

        SegJoin.Kind leftKind = switch (type) {
            case "-snpsnp", "-snpseg" -> SegJoin.Kind.SNP;
            case "-varseg" -> SegJoin.Kind.VAR;
            default -> SegJoin.Kind.SEG;
        };
        SegJoin.Kind rightKind = type.equals("-snpsnp") || type.equals("-segsnp") ? SegJoin.Kind.SNP : SegJoin.Kind.SEG;
        int fuzz = nonNegative(values.getOrDefault("-f", "0"));
        // Without -maxseg old gorpipe reads a segment file through to find its longest segment,
        // so none is missed; a nested query it takes to have none longer than three million.
        int maxSeg = values.containsKey("-maxseg") ? nonNegative(values.get("-maxseg"))
                : rightKind == SegJoin.Kind.SNP ? 1
                : NESTED.matcher(path).matches() ? 3_000_000 : 1_000_000_000;
        if (fuzz < 0 || maxSeg < 0) return null;
        String empty = values.getOrDefault("-e", "");
        String prefix = values.getOrDefault("-rprefix", "");
        if (hasQuoting(empty) || hasQuoting(prefix)) return null;

        DataSource rightSrc = ctx.open(path);
        LogicalPlan right = new Scan(path, rightSrc);
        Schema ls = input.schema();
        Schema rs = right.schema();
        if (!rs.genomicOrdered()) return null;
        if ((leftKind != SegJoin.Kind.SNP && ls.size() < 3) || (rightKind == SegJoin.Kind.SEG && rs.size() < 3)) return null;
        String lRef = null;
        if (leftKind == SegJoin.Kind.VAR) {
            lRef = variantColumn(ls, values, "-refl", "-ref", "REF", "REFERENCE");
            if (lRef == null) return null;
        }
        List<String> leftEq = List.of();
        List<String> rightEq = List.of();
        if (values.containsKey("-xl")) {
            if (hasQuoting(values.get("-xl")) || hasQuoting(values.get("-xr"))) return null;
            leftEq = org.gorpipe.gornew.logical.ColumnSpecs.resolve(values.get("-xl"), ls);
            rightEq = org.gorpipe.gornew.logical.ColumnSpecs.resolve(values.get("-xr"), rs);
            if (leftEq.size() != rightEq.size()) return null;
        }
        VarJoin.Mode mode = n ? VarJoin.Mode.EXCLUDE
                : i ? VarJoin.Mode.INCLUDE
                : ic ? VarJoin.Mode.COUNT
                : l ? VarJoin.Mode.LEFT
                : VarJoin.Mode.JOIN;
        SegJoin plan = new SegJoin(input, right, new SegJoin.Options(leftKind, rightKind, mode,
                flags.contains("-r"), lRef, fuzz, maxSeg, empty, prefix, leftEq, rightEq,
                flags.contains("-xcis")));
        // -r leaving no right column to write is old gorpipe's to answer.
        if ((mode == VarJoin.Mode.JOIN || mode == VarJoin.Mode.LEFT) && plan.schema().size() == ls.size()) return null;
        return plan;
    }

    /**
     * VARJOIN. gornew implements old gorpipe's VARJOIN with the options that choose what goes out
     * (-r, -l, -e, -i, -n, -ic, -rprefix), how variants are compared (-norm, -nonorm, -span,
     * -maxseg, -as) and which columns are the Ref and Alt (-ref, -alt, -refl, -altl, -refr,
     * -altr). Any other option — -ir, -xl, -xr, -xcis, -p, -s, -stdin — or a use of these that
     * old gorpipe rejects or reads in a way gornew does not, runs on old gorpipe through its
     * adapter, so it answers, or fails, as old gorpipe does.
     */
    private LogicalPlan parseVarJoin(LogicalPlan input, String args) {
        LogicalPlan plan = nativeVarJoin(input, args);
        if (plan != null) return plan;
        if (oldCommands == null) {
            throw new IllegalArgumentException("VARJOIN " + args
                    + ": these options are not implemented natively, and old gorpipe is not on the classpath");
        }
        return oldCommand(input, "varjoin", args, OldCommand.Why.FORM_NOT_NATIVE);
    }

    private static final Set<String> VARJOIN_FLAGS = Set.of("-l", "-i", "-n", "-ic", "-ir", "-r", "-norm",
            "-nonorm", "-xcis");
    private static final Set<String> VARJOIN_VALUES = Set.of("-e", "-rprefix", "-span", "-maxseg", "-as",
            "-ref", "-alt", "-refl", "-altl", "-refr", "-altr", "-xl", "-xr");

    /** VARJOIN as gornew runs it, or null when it is to run on old gorpipe. */
    private LogicalPlan nativeVarJoin(LogicalPlan input, String args) {
        Set<String> flags = new HashSet<>();
        Map<String, String> values = new HashMap<>();
        String path = null;
        List<String> toks = tokenizeArgs(args);
        for (int i = 0; i < toks.size(); i++) {
            String t = toks.get(i);
            if (VARJOIN_FLAGS.contains(t)) {
                if (!flags.add(t)) return null;
            } else if (VARJOIN_VALUES.contains(t)) {
                if (i + 1 >= toks.size() || values.containsKey(t)) return null;
                values.put(t, toks.get(++i));
            } else if (t.startsWith("-") || path != null) {
                return null;
            } else {
                path = t;
            }
        }
        if (path == null || !input.schema().genomicOrdered()) return null;
        boolean ic = flags.contains("-ic");
        boolean ir = flags.contains("-ir");
        if (ic && (flags.contains("-l") || flags.contains("-n") || flags.contains("-i"))) return null;
        if (ir && (ic || flags.contains("-l") || flags.contains("-n") || flags.contains("-i"))) return null;
        // -xl and -xr come together, or old gorpipe says why not.
        if (values.containsKey("-xl") != values.containsKey("-xr")) return null;

        // Old gorpipe joins on equivalent alleles unless -norm, or gor.varjointype, says to join
        // only variants written the same way.
        String type = System.getProperty("gor.varjointype", "nonorm").toLowerCase();
        boolean exact = flags.contains("-norm") || type.equals("norm");
        if (flags.contains("-nonorm")) exact = false;
        int maxSeg = nonNegative(values.getOrDefault("-maxseg", "1000"));
        int fuzz = nonNegative(values.getOrDefault("-span", "100"));
        int allShare = values.containsKey("-as") ? nonNegative(values.get("-as")) : -1;
        if (maxSeg < 0 || fuzz < 0 || fuzz > 1_000_000 || (values.containsKey("-as") && allShare < 0)) return null;
        if (exact) fuzz = 0;
        String empty = values.getOrDefault("-e", "");
        String prefix = values.getOrDefault("-rprefix", "");
        if (hasQuoting(empty) || hasQuoting(prefix)) return null;

        DataSource rightSrc = ctx.open(path);
        LogicalPlan right = new Scan(path, rightSrc);
        Schema ls = input.schema();
        Schema rs = right.schema();
        if (ls.size() < 4 || rs.size() < 4 || !rs.genomicOrdered()) return null;
        String lRef = variantColumn(ls, values, "-refl", "-ref", "REF", "REFERENCE");
        String lAlt = variantColumn(ls, values, "-altl", "-alt", "ALT", "CALL", "ALLELE");
        String rRef = variantColumn(rs, values, "-refr", "-ref", "REF", "REFERENCE");
        String rAlt = variantColumn(rs, values, "-altr", "-alt", "ALT", "CALL", "ALLELE");
        if (lRef == null || lAlt == null || rRef == null || rAlt == null) return null;

        List<String> leftEq = List.of();
        List<String> rightEq = List.of();
        if (values.containsKey("-xl")) {
            if (hasQuoting(values.get("-xl")) || hasQuoting(values.get("-xr"))) return null;
            leftEq = org.gorpipe.gornew.logical.ColumnSpecs.resolve(values.get("-xl"), ls);
            rightEq = org.gorpipe.gornew.logical.ColumnSpecs.resolve(values.get("-xr"), rs);
        }

        VarJoin.Mode mode = flags.contains("-n") ? VarJoin.Mode.EXCLUDE
                : flags.contains("-i") ? VarJoin.Mode.INCLUDE
                : ic ? VarJoin.Mode.COUNT
                : ir ? VarJoin.Mode.INVERSE
                : flags.contains("-l") ? VarJoin.Mode.LEFT
                : VarJoin.Mode.JOIN;
        VarJoin plan = new VarJoin(input, right, new VarJoin.Options(mode, flags.contains("-r"),
                lRef, lAlt, rRef, rAlt, exact, fuzz, maxSeg, allShare, empty, prefix, leftEq, rightEq,
                flags.contains("-xcis")));
        // -r with nothing but Chrom, Pos, Ref and Alt on the right writes an empty column in old
        // gorpipe; that is left to it.
        if ((mode == VarJoin.Mode.JOIN || mode == VarJoin.Mode.LEFT) && plan.rightOutput(rs).length == 0) return null;
        // The right rows -ir writes come in the order the left rows find them, which old gorpipe
        // puts right by sorting them over a thousand positions — unless they are joined exactly.
        if (ir && !exact) return new Sort(plan, BinMode.NUMERIC, 1000, List.of());
        return plan;
    }

    /** A whole non-negative number, or -1. */
    private static int nonNegative(String s) {
        if (!s.matches("\\d{1,9}")) return -1;
        return Integer.parseInt(s);
    }

    /** Whether old gorpipe would take quotes or braces off the value. */
    private static boolean hasQuoting(String s) {
        for (int i = 0; i < s.length(); i++) {
            if ("'\"{}".indexOf(s.charAt(i)) >= 0) return true;
        }
        return false;
    }

    /**
     * A side's Ref or Alt column, by name, as old gorpipe finds it: the one-sided option, else the
     * two-sided one, else the first column with one of the usual names, else the third (Ref) or
     * fourth (Alt) column. Null when old gorpipe would refuse the header — two columns with the
     * usual names — or when the option names a column gornew does not resolve as surely as old
     * gorpipe does: not exactly one column of that name.
     */
    private static String variantColumn(Schema s, Map<String, String> values, String sideOption,
                                        String bothOption, String... usual) {
        String named = values.containsKey(sideOption) ? values.get(sideOption) : values.get(bothOption);
        if (named != null) return uniqueColumn(s, named);
        int count = 0;
        for (int i = 0; i < s.size(); i++) {
            for (String u : usual) if (s.field(i).name().toUpperCase().equals(u)) count++;
        }
        if (count > 1) return null;
        for (String u : usual) {
            for (int i = 0; i < s.size(); i++) {
                if (s.field(i).name().toUpperCase().equals(u)) return uniqueColumn(s, s.field(i).name());
            }
        }
        return uniqueColumn(s, s.field(usual[0].equals("REF") ? 2 : 3).name());
    }

    private static String uniqueColumn(Schema s, String name) {
        if (name.isEmpty() || name.chars().allMatch(Character::isDigit)) return null;
        int found = -1;
        for (int i = 0; i < s.size(); i++) {
            if (s.field(i).name().equalsIgnoreCase(name)) {
                if (found >= 0) return null;
                found = i;
            }
        }
        return found < 0 ? null : s.field(found).name();
    }

    /**
     * ATMAX and ATMIN. gornew implements a numeric, CHROM or GENOME bin with -last, -s and -gc,
     * and hands -ordered and NOR input to old gorpipe through its adapter.
     */
    /** The step as gornew runs it, or, when it is null, the old gorpipe command. */
    private LogicalPlan orOld(LogicalPlan plan, LogicalPlan input, String cmd, String args) {
        if (plan != null) return plan;
        if (oldCommands == null) {
            throw new IllegalArgumentException(cmd.toUpperCase() + " " + args
                    + ": this form is not implemented natively, and old gorpipe is not on the classpath");
        }
        return oldCommand(input, cmd, args, OldCommand.Why.FORM_NOT_NATIVE);
    }

    /**
     * SPLIT {@code cols [-s sep] [-e empty]} as gornew runs it, or null when old gorpipe is to run
     * it: on NOR rows; with Chrom or Pos among the columns, a column that is not text, a column
     * named twice or not by name; with a separator holding a tab, which could match across cells,
     * or one that is not a valid pattern, so that old gorpipe reports the error; and with
     * anything else among the arguments.
     */
    private LogicalPlan nativeSplit(LogicalPlan input, String args) {
        List<String> toks = splitArgsSimply(args.trim());
        Schema in = input.schema();
        if (toks == null || !in.genomicOrdered()) return null;
        String spec = null;
        String separator = ",";
        String empty = "";
        for (int i = 0; i < toks.size(); i++) {
            String t = toks.get(i);
            if (t.equals("-s") || t.equals("-e")) {
                if (i + 1 == toks.size()) return null;
                String v = unquoted(toks.get(++i));
                if (t.equals("-s")) separator = v;
                else empty = v;
            } else if (t.startsWith("-") || spec != null) {
                return null;
            } else {
                spec = t;
            }
        }
        if (spec == null || separator.isEmpty() || separator.indexOf('\t') >= 0) return null;
        try {
            java.util.regex.Pattern.compile(separator);
        } catch (java.util.regex.PatternSyntaxException e) {
            return null;
        }
        List<String> cols;
        try {
            cols = org.gorpipe.gornew.logical.ColumnSpecs.resolve(spec, in);
        } catch (RuntimeException notGornews) {
            return null;
        }
        if (cols.isEmpty() || cols.size() != spec.split(",").length
                || new java.util.HashSet<>(cols).size() != cols.size()) {
            return null;
        }
        for (String c : cols) {
            int i = in.indexOf(c);
            if (i < 2 || in.field(i).type() != org.gorpipe.gornew.api.DataType.STRING) return null;
        }
        org.gorpipe.gornew.logical.Split step = new org.gorpipe.gornew.logical.Split(input, cols, separator, empty);
        if (oldCommands != null) provisionalSplits.put(step.columns(), args);
        return step;
    }

    /** An option's value without the one pair of single quotes old gorpipe takes off it. */
    private static String unquoted(String v) {
        return v.length() > 1 && v.startsWith("'") && v.endsWith("'") ? v.substring(1, v.length() - 1) : v;
    }

    /**
     * CSVSEL {@code [-gc cols] (-vs size | -s sep) [-u unknown] [-tag name [-hide values]] [-nopar]
     * buckets tags} as gornew runs it, or null when old gorpipe is to run it: with {@code -vcf},
     * {@code -dose} or {@code -threshold}; on NOR rows; with a file that is not a local text file
     * or a CREATE's, or one whose columns are not old gorpipe's two and one; with no {@code bucket}
     * or {@code values} column; with Chrom or Pos among the {@code -gc} columns, or an output
     * column named twice; and with anything old gorpipe reports as an error, so that it does.
     * {@code -nopar} only says how old gorpipe works the values out, not what they are.
     */
    private LogicalPlan nativeCsvSel(LogicalPlan input, String args) {
        List<String> tokens = splitArgsSimply(bindCreates(args));
        Schema in = input.schema();
        if (tokens == null || !in.genomicOrdered()) return null;
        String gc = null, vs = null, sepText = null, uv = "3", tag = null, hideText = null;
        List<String> files = new ArrayList<>();
        for (int i = 0; i < tokens.size(); i++) {
            String t = tokens.get(i);
            switch (t) {
                case "-gc", "-vs", "-s", "-u", "-tag", "-hide" -> {
                    if (i + 1 == tokens.size()) return null;
                    String v = tokens.get(++i);
                    switch (t) {
                        case "-gc" -> gc = v;
                        case "-vs" -> vs = v;
                        case "-s" -> sepText = v;
                        case "-u" -> uv = v;
                        case "-tag" -> tag = v;
                        default -> hideText = v;
                    }
                }
                case "-nopar" -> { }
                default -> {
                    if (t.startsWith("-")) return null;
                    files.add(t);
                }
            }
        }
        if (files.size() != 2 || (vs == null) == (sepText == null)) return null;
        if (hideText != null && tag == null) return null;
        int valSize = 0;
        char sep = 0;
        if (vs != null) {
            if (!vs.matches("[0-9]{1,6}")) return null;
            valSize = Integer.parseInt(vs);
            if (valSize < 1) return null;
        } else {
            String unquoted = sepText.length() >= 2 && (sepText.startsWith("'") && sepText.endsWith("'")
                    || sepText.startsWith("\"") && sepText.endsWith("\"")
                    || sepText.startsWith("{") && sepText.endsWith("}"))
                    ? sepText.substring(1, sepText.length() - 1) : sepText;
            if (unquoted.length() != 1 || unquoted.charAt(0) == '\t') return null;
            sep = unquoted.charAt(0);
        }
        String unknown = uv.isEmpty() ? null : valSize > 0 ? paddedUnknown(uv, valSize) : uv;
        List<String> groupCols = List.of();
        if (gc != null) {
            try {
                groupCols = ColumnSpecs.resolve(gc, in).stream().distinct().toList();
            } catch (RuntimeException unresolved) {
                return null;
            }
            for (String g : groupCols) if (in.indexOf(g) < 2) return null;
        }
        String bucketCol = firstNamedIgnoringCase(in, "bucket");
        String valuesCol = firstNamedIgnoringCase(in, "values");
        if (bucketCol == null || valuesCol == null) return null;
        if (tag != null && !plainColumnName(tag)) return null;
        java.util.Set<String> names = new java.util.HashSet<>();
        List<String> outNames = new ArrayList<>(List.of(in.field(0).name(), in.field(1).name()));
        outNames.addAll(groupCols);
        if (tag != null) {
            outNames.add(tag);
            outNames.add(org.gorpipe.gornew.logical.CsvSel.VALUE);
        } else {
            outNames.add(org.gorpipe.gornew.logical.CsvSel.VALUES);
        }
        for (String n : outNames) if (!names.add(n.toUpperCase(java.util.Locale.ROOT))) return null;
        java.util.Set<String> hide = null;
        if (hideText != null) {
            hide = new java.util.HashSet<>();
            for (String h : hideText.split(",")) hide.add(h.replace("'", ""));
        }
        java.nio.file.Path[] local = new java.nio.file.Path[2];
        int[][] layout = new int[2][];
        for (int f = 0; f < 2; f++) {
            String file = files.get(f);
            String lower = file.toLowerCase(java.util.Locale.ROOT);
            if (file.startsWith("<(") || file.startsWith("[") || file.contains("://")
                    || NOR_TEXT.stream().noneMatch(lower::endsWith)) {
                return null;
            }
            try {
                local[f] = java.nio.file.Paths.get(inProject(file));
            } catch (java.nio.file.InvalidPathException notAPath) {
                return null;
            }
            layout[f] = norLayout(local[f]);
            if (layout[f] == null || layout[f][0] != (f == 0 ? 2 : 1)) return null;
        }
        org.gorpipe.gornew.physical.CsvSelTable table = org.gorpipe.gornew.physical.CsvSelTable.read(
                local[0], layout[0][1], local[1], layout[1][1]);
        if (table == null) return null;
        return new org.gorpipe.gornew.logical.CsvSel(input, groupCols, bucketCol, valuesCol, valSize, sep, unknown,
                tag, hide, table, local[0].toString(), local[1].toString());
    }

    /**
     * Old gorpipe's unknown value for values of a fixed size: the {@code -u} text, then the
     * numbers {@code x - x/10} for x from one past its length, cut to the size.
     */
    static String paddedUnknown(String uv, int valSize) {
        StringBuilder sb = new StringBuilder(uv);
        for (int x = uv.length() + 1; x < 1000 && sb.length() < valSize; x++) sb.append(x - x / 10);
        return sb.length() > valSize ? sb.substring(0, valSize) : sb.toString();
    }

    /** The first column of this name, case ignored, as old gorpipe finds a column by name. */
    private static String firstNamedIgnoringCase(Schema s, String name) {
        for (var f : s.fields()) if (f.name().equalsIgnoreCase(name)) return f.name();
        return null;
    }

    /**
     * How NOR reads a local text file: its column count and the lines before its rows — any
     * {@code ##} lines and a {@code #} header; without one the first line is a row, its columns
     * counted. Null for a file that is not there or cannot be read, an empty one, an empty header,
     * or {@code ##} lines with no header after them.
     */
    private static int[] norLayout(java.nio.file.Path file) {
        if (!java.nio.file.Files.isRegularFile(file)) return null;
        String first;
        int pragmas = 0;
        try (java.io.BufferedReader r = lenientReader(file)) {
            first = r.readLine();
            while (first != null && first.startsWith("##")) {
                pragmas++;
                first = r.readLine();
            }
        } catch (java.io.IOException | java.io.UncheckedIOException e) {
            return null;
        }
        if (first == null || first.isEmpty()) return null;
        if (first.startsWith("#")) {
            if (first.length() == 1) return null;
            return new int[]{first.substring(1).split("\t", -1).length, pragmas + 1};
        }
        if (pragmas > 0) return null;
        return new int[]{first.split("\t", -1).length, 0};
    }

    /**
     * ROWNUM {@code [-gc cols]} as gornew runs it, or null when old gorpipe is to run it: with
     * anything else among its arguments, or columns it cannot find, so that old gorpipe reports
     * the error.
     */
    private LogicalPlan nativeRowNumber(LogicalPlan input, String args) {
        List<String> toks = tokenizeArgs(args.trim());
        List<String> gc = List.of();
        if (toks.size() == 2 && toks.get(0).equals("-gc")) {
            try {
                gc = ColumnSpecs.resolve(toks.get(1), input.schema()).stream().distinct().toList();
            } catch (RuntimeException unresolved) {
                return null;
            }
        } else if (!toks.isEmpty()) {
            return null;
        }
        return new org.gorpipe.gornew.logical.RowNumber(input, gc);
    }

    private static final Set<String> GRANNO_FLAGS = Set.of("-count", "-cdist", "-min", "-med", "-max", "-dis",
            "-set", "-lis", "-avg", "-std", "-sum");
    private static final Set<String> GRANNO_VALUED = Set.of("-gc", "-ac", "-sc", "-ic", "-fc", "-len", "-s");

    /**
     * GRANNO {@code <binSize>|CHROM|GENOME} with its aggregates as gornew runs it, or null when old
     * gorpipe is to run it: on NOR rows, with -range, -ordered or -h, with an option given twice,
     * and wherever old gorpipe would report an error — no aggregate, a -len out of its range, a
     * column it cannot find.
     */
    private LogicalPlan nativeGranno(LogicalPlan input, String args) {
        Schema in = input.schema();
        if (!in.genomicOrdered()) return null;
        List<String> toks = tokenizeArgs(args.trim());
        List<String> positional = new ArrayList<>();
        Set<String> flags = new HashSet<>();
        Map<String, String> valued = new HashMap<>();
        for (int i = 0; i < toks.size(); i++) {
            String t = toks.get(i);
            if (GRANNO_FLAGS.contains(t)) {
                if (!flags.add(t)) return null;
            } else if (GRANNO_VALUED.contains(t)) {
                if (i + 1 >= toks.size() || valued.put(t, toks.get(++i)) != null) return null;
            } else if (t.startsWith("-")) {
                return null;
            } else {
                positional.add(t);
            }
        }
        if (positional.size() != 1) return null;
        String bins = positional.get(0).toUpperCase(java.util.Locale.ROOT);
        BinMode mode;
        int binSize = 0;
        if (bins.startsWith("CHR")) {
            mode = BinMode.CHROM;
        } else if (bins.startsWith("GEN")) {
            mode = BinMode.GENOME;
        } else if (bins.matches("\\d{1,9}") && Integer.parseInt(bins) >= 1) {
            mode = BinMode.NUMERIC;
            binSize = Integer.parseInt(bins);
        } else {
            return null;
        }
        int setLen = 10000;
        if (valued.containsKey("-len")) {
            String len = valued.get("-len");
            if (!len.matches("\\d{1,7}")) return null;
            setLen = Integer.parseInt(len);
            if (setLen < 10 || setLen > 1000000) return null;
        }
        String sep = valued.containsKey("-s") ? stripQuotes(valued.get("-s")) : ",";
        List<String> gc;
        List<String> ac;
        List<String> ic;
        List<String> fc;
        try {
            gc = columnsOf(valued.get("-gc"), in);
            ac = columnsOf(valued.containsKey("-ac") ? valued.get("-ac") : valued.get("-sc"), in);
            ic = columnsOf(valued.get("-ic"), in);
            fc = columnsOf(valued.get("-fc"), in);
        } catch (RuntimeException unresolved) {
            return null;
        }
        // Old gorpipe's precedence: a column named more than once counts as the narrowest kind,
        // and one both grouped by and aggregated is aggregated.
        gc.removeIf(c -> ic.contains(c) || fc.contains(c) || ac.contains(c));
        ac.removeIf(c -> ic.contains(c) || fc.contains(c));
        ic.removeIf(fc::contains);
        List<AggSpec> aggs = new ArrayList<>();
        if (flags.contains("-count")) aggs.add(AggSpec.count());
        if (flags.contains("-cdist")) aggs.add(AggSpec.cdist());
        for (int c = 0; c < in.size(); c++) {
            String name = in.field(c).name();
            AggSpec.ColKind kind;
            if (ic.contains(name)) kind = AggSpec.ColKind.INT;
            else if (fc.contains(name)) kind = AggSpec.ColKind.FLOAT;
            else if (ac.contains(name)) kind = AggSpec.ColKind.ANY;
            else continue;
            for (AggFn fn : AggFn.EMIT_ORDER) {
                if (!flags.contains("-" + fn.prefix())) continue;
                if (fn.numericOnly() && kind == AggSpec.ColKind.ANY) continue;
                aggs.add(AggSpec.of(fn, name, kind));
            }
        }
        if (aggs.isEmpty()) return null;
        return new org.gorpipe.gornew.logical.Granno(input, mode, binSize, aggs, gc, setLen, sep);
    }

    /** The columns a spec names, each once, in the order named; none for no spec. */
    private static List<String> columnsOf(String spec, Schema in) {
        if (spec == null) return new ArrayList<>();
        return new ArrayList<>(ColumnSpecs.resolve(spec, in).stream().distinct().toList());
    }

    private LogicalPlan parseAtExtrema(LogicalPlan input, String args, boolean isMax) {
        String cmd = isMax ? "atmax" : "atmin";
        LogicalPlan plan = nativeAtExtrema(input, args, isMax);
        if (plan != null) return plan;
        if (oldCommands == null) {
            throw new IllegalArgumentException(cmd.toUpperCase() + " " + args
                    + ": this form is not implemented natively, and old gorpipe is not on the classpath");
        }
        return oldCommand(input, cmd, args, OldCommand.Why.FORM_NOT_NATIVE);
    }

    /**
     * ATMAX/ATMIN {@code <binSize>|CHROM|GENOME <column> [-last] [-s] [-gc cols]} as gornew runs
     * it, or null when it is to run on old gorpipe: with -ordered, on input that is not
     * genomically ordered (NOR), or with a column old gorpipe would read otherwise.
     */
    private LogicalPlan nativeAtExtrema(LogicalPlan input, String args, boolean isMax) {
        Schema in = input.schema();
        if (!in.genomicOrdered()) return null;
        List<String> toks = tokenizeArgs(args.trim());
        List<String> positional = new ArrayList<>();
        Set<String> flags = new HashSet<>();
        String gc = null;
        for (int i = 0; i < toks.size(); i++) {
            String t = toks.get(i);
            if (t.equals("-last") || t.equals("-s")) {
                if (!flags.add(t)) return null;
            } else if (t.equals("-gc")) {
                if (gc != null || i + 1 >= toks.size()) return null;
                gc = toks.get(++i);
            } else if (t.startsWith("-")) {
                return null;
            } else {
                positional.add(t);
            }
        }
        if (positional.size() != 2) return null;
        String bins = positional.get(0).toUpperCase(java.util.Locale.ROOT);
        BinMode mode;
        int binSize = 0;
        if (bins.startsWith("CHR")) {
            mode = BinMode.CHROM;
        } else if (bins.startsWith("GEN")) {
            mode = BinMode.GENOME;
        } else if (bins.matches("\\d{1,9}") && Integer.parseInt(bins) >= 1) {
            mode = BinMode.NUMERIC;
            binSize = Integer.parseInt(bins);
        } else {
            return null;
        }
        String column = positional.get(1);
        if (!column.matches("[A-Za-z_][A-Za-z0-9_]*") || in.indexOf(column) < 0) return null;
        List<String> groupCols = new ArrayList<>();
        if (gc != null) {
            if (hasQuoting(gc)) return null;
            for (String g : org.gorpipe.gornew.logical.ColumnSpecs.resolve(gc, in)) {
                if (!groupCols.contains(g)) groupCols.add(g);
            }
        }
        return new AtExtrema(input, mode, binSize, in.field(in.indexOf(column)).name(), isMax,
                flags.contains("-last"), flags.contains("-s"), groupCols);
    }

    /**
     * SELECT's columns: names, 1-based numbers, {@code from-to} ranges of either (an open
     * {@code 3-} runs to the last column) and {@code prefix*} wildcards, as old gorpipe takes them.
     */
    /** SELECT of columns runs natively; its options (-s, -t, -sort, -append) are old gorpipe's. */
    private LogicalPlan parseSelect(LogicalPlan input, String args) {
        boolean options = false;
        for (String t : args.trim().split("[,\\s]+")) options |= t.startsWith("-");
        if (!options) return new Projection(input, parseSelectCols(args, input.schema()));
        if (oldCommands == null) {
            throw new IllegalArgumentException("SELECT " + args
                    + ": these options are not implemented natively, and old gorpipe is not on the classpath");
        }
        return oldCommand(input, "select", args, OldCommand.Why.FORM_NOT_NATIVE);
    }

    private static List<String> parseSelectCols(String args, org.gorpipe.gornew.api.Schema schema) {
        List<String> entries = new ArrayList<>();
        for (String c : args.split("[,\\s]+")) {
            if (!c.isEmpty()) entries.add(c);
        }
        if (entries.isEmpty()) throw new IllegalArgumentException("SELECT needs at least one column");
        return org.gorpipe.gornew.logical.ColumnSpecs.resolve(String.join(",", entries), schema);
    }

    /**
     * The filter of a LISTFILTER, as quoted in it. Old gorpipe takes text in the filter in double
     * quotes, the filter itself being in single quotes; they are read as single quotes here.
     */
    public static LogicalExpr parseItemFilter(String filter) {
        if (filter.indexOf('\'') >= 0) throw new IllegalArgumentException("Quote in a list filter: " + filter);
        ExprParser p = new ExprParser(Tokenizer.tokenize(filter.replace('"', '\'')));
        LogicalExpr e = p.parseOr();
        p.expect(Type.EOF);
        return e;
    }

    LogicalExpr parseExpr(String s) {
        List<Token> tokens = Tokenizer.tokenize(s);
        ExprParser p = new ExprParser(tokens);
        LogicalExpr e = p.parseOr();
        p.expect(Type.EOF);
        return e;
    }

    private static int firstSpace(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isWhitespace(s.charAt(i))) return i;
        }
        return -1;
    }

    static List<String> splitOnPipe(String q) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inStr = false;
        int depth = 0;
        for (int i = 0; i < q.length(); i++) {
            char c = q.charAt(i);
            if (c == '\'') inStr = !inStr;
            if (!inStr && c == '(') depth++;
            if (!inStr && c == ')') depth--;
            if (!inStr && depth == 0 && c == '|') {
                out.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        if (!cur.isEmpty()) out.add(cur.toString());
        return out;
    }

    private static final class ExprParser {
        final List<Token> tokens;
        int pos;

        ExprParser(List<Token> tokens) {
            this.tokens = tokens;
        }

        Token peek() {
            return tokens.get(pos);
        }

        Token advance() {
            return tokens.get(pos++);
        }

        boolean match(Type t) {
            if (peek().type() == t) {
                advance();
                return true;
            }
            return false;
        }

        Token expect(Type t) {
            if (peek().type() != t) {
                throw new IllegalArgumentException("Expected " + t + " but got " + peek().type() + " at pos " + peek().pos());
            }
            return advance();
        }

        LogicalExpr parseOr() {
            LogicalExpr left = parseAnd();
            while (peek().type() == Type.OR) {
                advance();
                LogicalExpr right = parseAnd();
                left = new BinaryExpr(left, BinaryOp.OR, right);
            }
            return left;
        }

        LogicalExpr parseAnd() {
            LogicalExpr left = parseCompare();
            while (peek().type() == Type.AND) {
                advance();
                LogicalExpr right = parseCompare();
                left = new BinaryExpr(left, BinaryOp.AND, right);
            }
            return left;
        }

        LogicalExpr parseCompare() {
            LogicalExpr left = parseAddSub();
            if (peek().type() == Type.IDENT && peek().text().equalsIgnoreCase("in")
                    && pos + 1 < tokens.size() && tokens.get(pos + 1).type() == Type.LPAREN) {
                return parseIn(left);
            }
            String match = peek().type() == Type.TILDE ? MatchFn.TILDE
                    : peek().type() != Type.IDENT ? null
                    : peek().text().equalsIgnoreCase("like") ? MatchFn.LIKE
                    : peek().text().equalsIgnoreCase("rlike") ? MatchFn.RLIKE : null;
            if (match != null) {
                // Old gorpipe takes only a quoted pattern; anything else is not parsed here, and the
                // step is old gorpipe's.
                advance();
                Token pattern = advance();
                if (pattern.type() != Type.STRING) {
                    throw new IllegalArgumentException("A pattern in quotes expected at " + pattern.pos());
                }
                return new org.gorpipe.gornew.logical.FunctionCall(match,
                        java.util.List.of(left, Literal.ofString(pattern.text())));
            }
            Type t = peek().type();
            BinaryOp op = switch (t) {
                case EQ -> BinaryOp.EQ;
                case NE -> BinaryOp.NE;
                case LT -> BinaryOp.LT;
                case LE -> BinaryOp.LE;
                case GT -> BinaryOp.GT;
                case GE -> BinaryOp.GE;
                default -> null;
            };
            if (op == null) return left;
            advance();
            LogicalExpr right = parseAddSub();
            return new BinaryExpr(left, op, right);
        }

        /**
         * {@code x IN ('a', 'b', ...)}: old gorpipe takes only quoted values in the list, so
         * anything else is not parsed here, and the step is old gorpipe's.
         */
        LogicalExpr parseIn(LogicalExpr left) {
            advance();
            expect(Type.LPAREN);
            java.util.List<LogicalExpr> args = new java.util.ArrayList<>();
            args.add(left);
            do {
                args.add(Literal.ofString(expect(Type.STRING).text()));
            } while (match(Type.COMMA));
            expect(Type.RPAREN);
            return new org.gorpipe.gornew.logical.FunctionCall(
                    org.gorpipe.gornew.functions.InFn.NAME, args);
        }

        LogicalExpr parseAddSub() {
            LogicalExpr left = parseMulDiv();
            while (peek().type() == Type.PLUS || peek().type() == Type.MINUS) {
                BinaryOp op = peek().type() == Type.PLUS ? BinaryOp.ADD : BinaryOp.SUB;
                advance();
                left = new BinaryExpr(left, op, parseMulDiv());
            }
            return left;
        }

        LogicalExpr parseMulDiv() {
            LogicalExpr left = parseUnary();
            while (peek().type() == Type.STAR || peek().type() == Type.SLASH || peek().type() == Type.PERCENT) {
                BinaryOp op = switch (peek().type()) {
                    case STAR -> BinaryOp.MUL;
                    case SLASH -> BinaryOp.DIV;
                    default -> BinaryOp.MOD;
                };
                advance();
                left = new BinaryExpr(left, op, parseUnary());
            }
            return left;
        }

        LogicalExpr parseUnary() {
            if (peek().type() == Type.MINUS) {
                advance();
                LogicalExpr operand = parsePrimary();
                // Negation, as old gorpipe's: -0.0 for 0.0, which 0 - x is not, and of the
                // operand's own type, a whole number staying an int.
                if (operand instanceof Literal l && l.value() instanceof Number v) {
                    switch (l.type()) {
                        case INT -> { return Literal.ofInt(-v.intValue()); }
                        case LONG -> { return Literal.ofLong(-v.longValue()); }
                        case DOUBLE -> { return Literal.ofDouble(-v.doubleValue()); }
                        default -> { }
                    }
                }
                return new BinaryExpr(Literal.ofInt(-1), BinaryOp.MUL, operand);
            }
            return parsePrimary();
        }

        LogicalExpr parsePrimary() {
            Token tk = peek();
            if (tk.type() == Type.LPAREN) {
                advance();
                LogicalExpr e = parseOr();
                expect(Type.RPAREN);
                return e;
            }
            if (tk.type() == Type.IDENT) {
                advance();
                if (peek().type() == Type.LPAREN) {
                    advance();
                    java.util.List<LogicalExpr> args = new java.util.ArrayList<>();
                    if (peek().type() != Type.RPAREN) {
                        args.add(parseOr());
                        while (peek().type() == Type.COMMA) {
                            advance();
                            args.add(parseOr());
                        }
                    }
                    expect(Type.RPAREN);
                    return new org.gorpipe.gornew.logical.FunctionCall(tk.text(), args);
                }
                return new Column(tk.text());
            }
            if (tk.type() == Type.STRING) {
                advance();
                return Literal.ofString(tk.text());
            }
            if (tk.type() == Type.NUMBER) {
                advance();
                String t = tk.text();
                if (t.contains(".") || t.contains("e") || t.contains("E")) {
                    return Literal.ofDouble(Double.parseDouble(t));
                }
                long v = Long.parseLong(t);
                if (v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE) return Literal.ofInt((int) v);
                return Literal.ofLong(v);
            }
            throw new IllegalArgumentException("Unexpected token " + tk.type() + " at pos " + tk.pos());
        }
    }

    /**
     * A file's lines as old gorpipe reads them: a byte that is not UTF-8 is U+FFFD. The JDK's own
     * buffered reader fails on one instead, and with it every look at the file's first lines.
     */
    private static java.io.BufferedReader lenientReader(java.nio.file.Path file) throws java.io.IOException {
        return new java.io.BufferedReader(new java.io.InputStreamReader(java.nio.file.Files.newInputStream(file),
                java.nio.charset.StandardCharsets.UTF_8));
    }
}
