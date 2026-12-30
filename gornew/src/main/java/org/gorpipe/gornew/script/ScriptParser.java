package org.gorpipe.gornew.script;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class ScriptParser {

    private static final Pattern CREATE = Pattern.compile(
            "(?is)^\\s*create\\s+(#?[A-Za-z_][A-Za-z_0-9]*#?)\\s*=\\s*(.*)$");

    private ScriptParser() {}

    public static Script parse(String source) {
        return parse(source, java.nio.file.Paths.get("."));
    }

    public static Script parse(String source, java.nio.file.Path projectRoot) {
        // Expand DEF aliases before any other processing.
        source = expandDefs(source);
        // PARTGOR expands into one CREATE per tag partition. This has to run before inline
        // subqueries become anonymous CREATEs, because the nested query text must still be
        // intact for #{tags} substitution.
        source = PartGorExpansion.expand(source, projectRoot);
        // Rewrite inline <(...) subqueries into anonymous CREATE blocks, yielding a list of creates plus a rewritten main.
        Rewrite rewrite = extractInlineSubqueries(source);
        List<String> rawStatements = splitStatements(rewrite.mainSource);
        List<Statement> out = new ArrayList<>();

        for (Statement anon : rewrite.anonymousCreates) {
            out.add(anon);
        }
        for (int i = 0; i < rawStatements.size(); i++) {
            String stmt = rawStatements.get(i).trim();
            if (stmt.isEmpty()) continue;
            Matcher m = CREATE.matcher(stmt);
            if (m.matches()) {
                out.add(Statement.create(m.group(1), m.group(2).trim()));
            } else {
                out.add(Statement.main(stmt));
            }
        }
        return new Script(out);
    }

    static String expandDefs(String source) {
        java.util.regex.Pattern defPat = java.util.regex.Pattern.compile("(?im)^\\s*DEF\\s+(\\S+)\\s*=\\s*(.+?)\\s*;");
        java.util.Map<String, String> defs = new java.util.LinkedHashMap<>();
        StringBuilder sb = new StringBuilder(source);
        for (int pass = 0; pass < 10; pass++) {
            java.util.regex.Matcher m = defPat.matcher(sb.toString());
            StringBuilder after = new StringBuilder();
            int last = 0;
            boolean found = false;
            while (m.find()) {
                found = true;
                defs.put(m.group(1), m.group(2));
                after.append(sb, last, m.start());
                last = m.end();
            }
            if (!found) break;
            after.append(sb.substring(last));
            sb = after;
        }
        String result = sb.toString();
        for (java.util.Map.Entry<String, String> e : defs.entrySet()) {
            result = result.replace(e.getKey(), e.getValue());
        }
        return result;
    }

    static List<String> splitStatements(String src) {
        List<String> parts = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        int depth = 0;
        int bracket = 0;
        boolean inStr = false;
        for (int i = 0; i < src.length(); i++) {
            char c = src.charAt(i);
            if (c == '\'') inStr = !inStr;
            if (!inStr) {
                if (c == '(') depth++;
                else if (c == ')') depth--;
                else if (c == '[') bracket++;
                else if (c == ']') bracket--;
                if (c == ';' && depth == 0 && bracket == 0) {
                    parts.add(cur.toString());
                    cur.setLength(0);
                    continue;
                }
            }
            cur.append(c);
        }
        if (!cur.isEmpty()) parts.add(cur.toString());
        return parts;
    }

    record Rewrite(String mainSource, List<Statement> anonymousCreates) {}

    static Rewrite extractInlineSubqueries(String src) {
        List<Statement> creates = new ArrayList<>();
        StringBuilder out = new StringBuilder();
        int i = 0;
        int anonCount = 0;
        while (i < src.length()) {
            if (opensSubquery(src, i)) {
                int end = findMatchingParen(src, i + 1);
                if (end < 0) throw new IllegalArgumentException("Unmatched <( at " + i);
                String inner = src.substring(i + 2, end);
                Rewrite nested = extractInlineSubqueries(inner);
                creates.addAll(nested.anonymousCreates);
                String name = "__anon" + (anonCount++) + "__";
                while (containsName(creates, name) || nested.mainSource.contains("[" + name + "]")) {
                    name = "__anon" + (anonCount++) + "__";
                }
                creates.add(Statement.create(name, nested.mainSource.trim()));
                out.append('[').append(name).append(']');
                i = end + 1;
            } else {
                out.append(src.charAt(i));
                i++;
            }
        }
        return new Rewrite(out.toString(), creates);
    }

    /**
     * The commands a nested query can begin with, as old gorpipe's input sources. A {@code <(} is
     * a subquery only when one of these follows it: closed, as old gorpipe closes it, by a plain
     * {@code )}, it would otherwise take an expression such as {@code Pos <(Count+1)} for one.
     */
    private static final java.util.Set<String> NESTED_SOURCES = java.util.Set.of(
            "gor", "nor", "pgor", "partgor", "parallel", "gorrows", "norrows",
            "cmd", "gorcmd", "norcmd", "sql", "gorsql", "norsql");

    /** Whether a nested query opens at {@code i}: {@code <(} at a token start, then a source command. */
    static boolean opensSubquery(String src, int i) {
        int n = src.length();
        if (i + 1 >= n || src.charAt(i) != '<' || src.charAt(i + 1) != '(') return false;
        if (i > 0) {
            char before = src.charAt(i - 1);
            if (!Character.isWhitespace(before) && before != '(' && before != ',' && before != '=') return false;
        }
        int p = i + 2;
        while (p < n && Character.isWhitespace(src.charAt(p))) p++;
        int q = p;
        while (q < n && Character.isLetter(src.charAt(q))) q++;
        if (q == p || q < n && !Character.isWhitespace(src.charAt(q)) && src.charAt(q) != ')') return false;
        return NESTED_SOURCES.contains(src.substring(p, q).toLowerCase(java.util.Locale.ROOT));
    }

    private static int findMatchingParen(String s, int openIdx) {
        int depth = 0;
        boolean inStr = false;
        for (int i = openIdx; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\'') inStr = !inStr;
            if (inStr) continue;
            if (c == '(') depth++;
            else if (c == ')') {
                depth--;
                if (depth == 0) return i;
            }
        }
        return -1;
    }

    private static boolean containsName(List<Statement> list, String name) {
        for (Statement s : list) if (name.equals(s.name())) return true;
        return false;
    }
}
