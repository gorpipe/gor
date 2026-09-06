package org.gorpipe.gornew.parser;

import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.sources.NorFileDataSource;
import org.gorpipe.gornew.logical.AggFn;
import org.gorpipe.gornew.logical.AggSpec;
import org.gorpipe.gornew.logical.BinaryExpr;
import org.gorpipe.gornew.logical.BinaryOp;
import org.gorpipe.gornew.logical.BinMode;
import org.gorpipe.gornew.logical.Calc;
import org.gorpipe.gornew.logical.Column;
import org.gorpipe.gornew.logical.GroupWindow;
import org.gorpipe.gornew.logical.Limit;
import org.gorpipe.gornew.logical.Literal;
import org.gorpipe.gornew.logical.LogicalExpr;
import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.logical.Join;
import org.gorpipe.gornew.logical.LeftJoin;
import org.gorpipe.gornew.logical.AtExtrema;
import org.gorpipe.gornew.logical.VarJoin;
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
import java.util.List;

@SuppressWarnings("ClassEscapesDefinedScope")
public final class QueryParser {

    private final ExecutionContext ctx;

    public QueryParser(ExecutionContext ctx) {
        this.ctx = ctx;
    }

    public LogicalPlan parse(String query) {
        List<String> stages = splitOnPipe(query);
        if (stages.isEmpty()) throw new IllegalArgumentException("Empty query");

        LogicalPlan plan = parseSource(stages.get(0));
        for (int i = 1; i < stages.size(); i++) {
            plan = parseStep(plan, stages.get(i));
        }
        return plan;
    }

    private LogicalPlan parseSource(String stage) {
        String s = stage.trim();
        String lower = s.toLowerCase();
        String cmd;
        if (lower.startsWith("pgor ") || lower.equals("pgor")) cmd = "pgor";
        else if (lower.startsWith("partgor ") || lower.equals("partgor")) cmd = "partgor";
        else if (lower.startsWith("gor ") || lower.equals("gor")) cmd = "gor";
        else if (lower.startsWith("nor ") || lower.equals("nor")) cmd = "nor";
        else throw new IllegalArgumentException("Query must start with 'gor <path>', got: " + s);

        String rest = s.substring(cmd.length()).trim();
        if (rest.isEmpty()) throw new IllegalArgumentException("Missing path after '" + cmd + "'");

        SourceOptions opts = extractSourceOptions(rest);
        rest = opts.path();

        DataSource src;
        boolean isLocalGord = !rest.contains("://") && rest.toLowerCase().endsWith(".gord")
                && java.nio.file.Files.exists(java.nio.file.Paths.get(rest));
        if (cmd.equals("partgor") && isLocalGord) {
            src = new org.gorpipe.gornew.adapters.GordDictionaryDataSource(java.nio.file.Paths.get(rest));
        } else if ((cmd.equals("pgor") || cmd.equals("partgor")) && !rest.startsWith("[")) {
            src = new org.gorpipe.gornew.adapters.PartitionedGenomicDataSource(rest);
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

    private record SourceOptions(String path, GenomicRange range) {}

    static SourceOptions extractSourceOptions(String rest) {
        List<String> tokens = tokenizeArgs(rest);
        GenomicRange range = null;
        StringBuilder pathBuilder = new StringBuilder();
        for (int i = 0; i < tokens.size(); i++) {
            String tok = tokens.get(i);
            if (tok.equals("-p")) {
                if (i + 1 >= tokens.size()) {
                    throw new IllegalArgumentException("-p requires a range argument (chrom[:start[-stop]])");
                }
                range = parseRange(tokens.get(i + 1));
                i++;
            } else {
                if (pathBuilder.length() > 0) pathBuilder.append(' ');
                pathBuilder.append(tok);
            }
        }
        String path = pathBuilder.toString().trim();
        if (path.isEmpty()) throw new IllegalArgumentException("Missing path");
        return new SourceOptions(path, range);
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
        return switch (cmd) {
            case "top" -> new Limit(input, Long.parseLong(args));
            case "where" -> new Selection(input, parseExpr(args));
            case "select" -> new Projection(input, parseSelectCols(args));
            case "calc" -> parseCalc(input, args);
            case "group" -> parseGroup(input, args);
            case "merge" -> parseMerge(input, args);
            case "join" -> parseJoin(input, args, false);
            case "leftjoin" -> parseJoin(input, args, true);
            case "varjoin" -> parseVarJoin(input, args);
            case "atmax" -> parseAtExtrema(input, args, true);
            case "atmin" -> parseAtExtrema(input, args, false);
            case "write" -> new Write(input, args.trim());
            case "sort" -> parseSort(input, args);
            default -> new OldCommand(input, cmd, args);
        };
    }

    private LogicalPlan parseCalc(LogicalPlan input, String args) {
        int sp = firstSpace(args);
        if (sp < 0) throw new IllegalArgumentException("calc requires <colName> <expr>");
        String col = args.substring(0, sp).trim();
        String exprText = args.substring(sp + 1).trim();
        return new Calc(input, col, parseExpr(exprText));
    }

    /**
     * {@code sort [<binSize>|CHROM|GENOME] [-c col[:r|:n|:rn][,...]]}, matching old gorpipe. The
     * bin size is required there; gornew also accepts a bare {@code sort}, which means GENOME.
     */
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

    private LogicalPlan parseGroup(LogicalPlan input, String args) {
        String[] parts = args.trim().split("\\s+");
        if (parts.length == 0 || parts[0].isEmpty()) {
            throw new IllegalArgumentException("group requires a bin size");
        }
        BinMode mode;
        int binSize;
        String head = parts[0].toLowerCase();
        if (head.startsWith("chr")) {
            mode = BinMode.CHROM;
            binSize = 0;
        } else if (head.startsWith("gen")) {
            mode = BinMode.GENOME;
            binSize = 0;
        } else {
            mode = BinMode.NUMERIC;
            binSize = Integer.parseInt(parts[0]);
        }
        List<AggSpec> aggs = new ArrayList<>();
        int i = 1;
        while (i < parts.length) {
            String flag = parts[i].toLowerCase();
            if (flag.equals("-count")) {
                aggs.add(AggSpec.count());
                i++;
                continue;
            }
            AggFn fn = switch (flag) {
                case "-sum" -> AggFn.SUM;
                case "-min" -> AggFn.MIN;
                case "-max" -> AggFn.MAX;
                default -> throw new IllegalArgumentException("Unknown group flag: " + parts[i]);
            };
            if (i + 1 >= parts.length) throw new IllegalArgumentException(flag + " requires a column");
            aggs.add(AggSpec.of(fn, parts[i + 1]));
            i += 2;
        }
        return new GroupWindow(input, mode, binSize, aggs);
    }

    private LogicalPlan parseMerge(LogicalPlan input, String args) {
        String path = args.trim();
        if (path.isEmpty()) throw new IllegalArgumentException("merge requires a path");
        DataSource src = ctx.open(path);
        return new Merge(input, new Scan(path, src));
    }

    private LogicalPlan parseJoin(LogicalPlan input, String args, boolean leftOuter) {
        List<String> toks = tokenizeArgs(args);
        String path = null;
        String empty = "";
        for (int i = 0; i < toks.size(); i++) {
            String t = toks.get(i).toLowerCase();
            if (t.equals("-snpsnp") || t.equals("-l")) continue; // recognised flags, no-op for now
            if (t.equals("-e")) {
                if (i + 1 >= toks.size()) throw new IllegalArgumentException("-e requires a value");
                empty = toks.get(++i);
            } else {
                path = toks.get(i);
            }
        }
        if (path == null) throw new IllegalArgumentException((leftOuter ? "leftjoin" : "join") + " requires a path");
        DataSource rightSrc = ctx.open(path);
        LogicalPlan right = new Scan(path, rightSrc);
        return leftOuter ? new LeftJoin(input, right, empty) : new Join(input, right, empty);
    }

    private LogicalPlan parseVarJoin(LogicalPlan input, String args) {
        List<String> toks = tokenizeArgs(args);
        String path = null;
        String empty = "";
        for (int i = 0; i < toks.size(); i++) {
            String t = toks.get(i).toLowerCase();
            if (t.equals("-e")) {
                if (i + 1 >= toks.size()) throw new IllegalArgumentException("-e requires a value");
                empty = toks.get(++i);
            } else {
                path = toks.get(i);
            }
        }
        if (path == null) throw new IllegalArgumentException("varjoin requires a path");
        DataSource rightSrc = ctx.open(path);
        return new VarJoin(input, new Scan(path, rightSrc), empty);
    }

    private LogicalPlan parseAtExtrema(LogicalPlan input, String args, boolean isMax) {
        String[] parts = args.trim().split("\\s+", 2);
        if (parts.length < 2) throw new IllegalArgumentException((isMax ? "atmax" : "atmin") + " requires <binSize> <col>");
        int bin = Integer.parseInt(parts[0]);
        return new AtExtrema(input, bin, parts[1].trim(), isMax);
    }

    private static List<String> parseSelectCols(String args) {
        List<String> out = new ArrayList<>();
        for (String c : args.split(",")) {
            String t = c.trim();
            if (!t.isEmpty()) out.add(t);
        }
        return out;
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
                return new BinaryExpr(Literal.ofLong(0), BinaryOp.SUB, operand);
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
                if (tk.text().contains(".")) return Literal.ofDouble(Double.parseDouble(tk.text()));
                long v = Long.parseLong(tk.text());
                if (v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE) return Literal.ofInt((int) v);
                return Literal.ofLong(v);
            }
            throw new IllegalArgumentException("Unexpected token " + tk.type() + " at pos " + tk.pos());
        }
    }
}
