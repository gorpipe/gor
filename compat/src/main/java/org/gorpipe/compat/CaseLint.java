package org.gorpipe.compat;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.HashSet;
import java.util.Set;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Structural checks over the corpus.
 *
 * These run over both tiers. A baseline case that embeds wall-clock time produces
 * a baseline that changes on its own, which would train reviewers to accept diffs
 * without reading them — the failure mode this suite most needs to avoid.
 */
public final class CaseLint {

    /**
     * Constructs whose output depends on machine state. A case using any of these
     * cannot have a stable expectation, so it is rejected rather than left to fail
     * intermittently later.
     */
    private static final String[] NON_DETERMINISTIC = {
            // Clock and randomness.
            "random(", "rand(", "now(", "currentdate", "curdate", "today(",
            "gettime", "systime", "timestamp(", "time(", "date(", "edate(",
            // Machine identity. IP surfaced late, when the machine's address
            // changed between runs and its baseline moved with it — stable within
            // a run and even across two runs on one machine, so only a list can
            // catch it.
            "hostname(", "threadid(", "availcpu(", "ip(", "arch(",
            // JVM and host state. These are stable within a single JVM, which is
            // why the runtime reproducibility probe cannot see them: the probe
            // runs both attempts in one process, while the suite runs in another.
            "maxmem(", "totalmem(", "freemem(", "free(", "openfiles(", "maxfiles(",
            "cpuload(", "syscpuload(",
            // Timing measurements of the host's storage.
            "avgseektimemillis(", "randomaccesstiming(",
            // Depends on files in the project rather than on the query.
            "fileinfo(", "timesignature(",
            // Build and runtime identity. GORVERSION embeds the git SHA, so its
            // output changes on every commit — a baseline that churns with each
            // commit is worse than no baseline, because it teaches reviewers to
            // approve baseline diffs without reading them.
            "gorversion(", "javaversion(", "majorversion(", "minorversion("
    };

    /**
     * Absolute paths into machine-specific locations. ${ROOT} is stripped before
     * matching, so the per-case project root is allowed.
     */
    private static final Pattern ABSOLUTE_PATH =
            Pattern.compile("(?<![\\w$])/(?:Users|home|tmp|var|opt|mnt|private)/");

    private CaseLint() {
    }

    public static List<String> check(List<CompatCase> cases) {
        List<String> violations = new ArrayList<>();
        Map<String, String> bodies = new HashMap<>();

        for (CompatCase c : cases) {
            checkTierInvariants(c, violations);
            checkDeterminism(c, violations);
            checkAbsolutePaths(c, violations);
            checkInputsReferenced(c, violations);
            checkDuplicateBody(c, bodies, violations);
            checkErrorTextIsNotAnEcho(c, violations);
            checkCorrectAnswer(c, violations);
        }
        checkEachSpecFeatureChecksRows(cases, violations);
        return violations;
    }

    /**
     * A correct answer is only meaningful next to the defect it corrects, and a
     * known defect with no correct answer gives the spec profile nothing to judge.
     */
    private static void checkCorrectAnswer(CompatCase c, List<String> violations) {
        boolean hasCorrect = c.correct != null;
        boolean hasDefect = c.knownDefect != null && !c.knownDefect.isBlank();
        if (hasCorrect != hasDefect) {
            violations.add("[" + c.id + "] correct and knownDefect go together: give both or neither");
        }
        if (hasCorrect && "exact".equals(c.correct.mode)
                && (c.correct.expected == null || c.correct.expected.isBlank())) {
            violations.add("[" + c.id + "] an exact correct answer needs at least a header");
        }
    }

    /**
     * Engine messages usually quote the failing step, so an errorContains that
     * the query itself contains matches any failure of that query — including
     * one for an unrelated reason. Such a case checks nothing.
     */
    private static void checkErrorTextIsNotAnEcho(CompatCase c, List<String> violations) {
        if (c.errorContains != null && !c.errorContains.isEmpty()
                && c.query.contains(c.errorContains)) {
            violations.add("[" + c.id + "] errorContains '" + c.errorContains
                    + "' also appears in the query, so the echoed query alone satisfies it;"
                    + " pin a part of the message that explains the error");
        }
    }

    /**
     * Each spec feature (the first two parts of the id, e.g. cmd.join) must have
     * at least one exact case whose expected output holds a data row. Errors and
     * empty results are worth pinning, but a feature checked only by them never
     * shows the engine computing anything correctly.
     */
    private static void checkEachSpecFeatureChecksRows(List<CompatCase> cases,
                                                       List<String> violations) {
        Map<String, Boolean> hasRows = new java.util.TreeMap<>();
        for (CompatCase c : cases) {
            if (!c.isSpec() || c.id == null) {
                continue;
            }
            // The feature is named by the id, not the file: cmd.join.x belongs to
            // cmd.join wherever it is written, and pgor.x to pgor. A file such as
            // empty_input.yml holds edge cases for many commands at once.
            String[] parts = c.id.split("\\.");
            String feature = parts.length >= 3 ? parts[0] + "." + parts[1] : parts[0];
            boolean rows = "exact".equals(c.mode) && c.expected != null
                    && c.expected.strip().split("\n").length >= 2;
            hasRows.merge(feature, rows, Boolean::logicalOr);
        }
        for (Map.Entry<String, Boolean> e : hasRows.entrySet()) {
            if (!e.getValue()) {
                violations.add("[" + e.getKey() + "] every spec case expects an error or an"
                        + " empty result; add one whose expected output has a data row");
            }
        }
    }

    private static void checkTierInvariants(CompatCase c, List<String> violations) {
        if (c.isSpec()) {
            if (c.cites == null || c.cites.isEmpty()) {
                violations.add("[" + c.id + "] spec case has no citation; a spec case must say "
                        + "where its expectation came from");
            }
            if ("exact".equals(c.mode) && (c.expected == null || c.expected.isEmpty())) {
                violations.add("[" + c.id + "] spec case in exact mode has no expected output");
            }
        }
        if (c.isBaseline() && c.expected != null) {
            violations.add("[" + c.id + "] baseline case carries an inline expected block; "
                    + "baseline outputs belong in baselines/");
        }
    }

    /**
     * The non-deterministic construct a query uses, or null when it uses none.
     *
     * Public so that generators can screen a candidate query before emitting it:
     * a case that trips this rule must never reach the corpus, and the rule should
     * be stated in exactly one place.
     */
    public static String nonDeterministicToken(String query) {
        String q = query.toLowerCase(Locale.ROOT).replaceAll("\\s+\\(", "(");
        for (String token : NON_DETERMINISTIC) {
            // A whole name only: LISTZIP( ends in IP( and is not the machine's
            // address, but `calc x ip()` and `x+ip()` are.
            int from = 0;
            int at;
            while ((at = q.indexOf(token, from)) >= 0) {
                char before = at == 0 ? ' ' : q.charAt(at - 1);
                if (!Character.isLetterOrDigit(before) && before != '_') {
                    return token;
                }
                from = at + 1;
            }
        }
        return null;
    }

    private static void checkDeterminism(CompatCase c, List<String> violations) {
        String token = nonDeterministicToken(c.query);
        if (token != null) {
            violations.add("[" + c.id + "] query uses the non-deterministic construct '"
                    + token + "'");
        }
    }

    private static void checkAbsolutePaths(CompatCase c, List<String> violations) {
        Matcher m = ABSOLUTE_PATH.matcher(c.query.replace("${ROOT}", ""));
        if (m.find()) {
            violations.add("[" + c.id + "] query contains an absolute path outside ${ROOT}: "
                    + m.group());
        }
    }

    /**
     * Every declared input must be reachable from the query: named by the query
     * itself, or by the inline content of an input that is reachable. The second
     * route is how a dictionary works: the query names the .gord, and the .gord
     * names its part files.
     */
    private static void checkInputsReferenced(CompatCase c, List<String> violations) {
        Set<CompatInput> reached = new HashSet<>();
        List<String> texts = new ArrayList<>();
        texts.add(c.query);
        boolean grew = true;
        while (grew) {
            grew = false;
            for (CompatInput in : c.inputs) {
                if (reached.contains(in)) {
                    continue;
                }
                if (isIndexOfReached(in, reached)) {
                    reached.add(in);
                    grew = true;
                    continue;
                }
                for (String text : texts) {
                    if (text.contains(in.path)) {
                        reached.add(in);
                        if (in.content != null) {
                            texts.add(in.content);
                        }
                        grew = true;
                        break;
                    }
                }
            }
        }
        for (CompatInput in : c.inputs) {
            if (!reached.contains(in)) {
                violations.add("[" + c.id + "] declares the input '" + in.path
                        + "' which the query never references");
            }
        }
    }

    /** Index files the engine finds beside their data file by naming convention. */
    private static final List<String> INDEX_SUFFIXES =
            List.of(".bai", ".crai", ".tbi", ".csi", ".fai", ".gori");

    private static boolean isIndexOfReached(CompatInput in, Set<CompatInput> reached) {
        for (CompatInput r : reached) {
            for (String suffix : INDEX_SUFFIXES) {
                if (in.path.equals(r.path + suffix)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void checkDuplicateBody(CompatCase c, Map<String, String> bodies,
                                           List<String> violations) {
        StringBuilder key = new StringBuilder();
        key.append(c.query).append(' ').append(c.mode)
                .append(' ').append(c.expected == null ? "" : c.expected);
        for (CompatInput in : c.inputs) {
            key.append(' ').append(in.path).append('=')
                    .append(in.content == null ? in.contentFile : in.content);
        }

        String previous = bodies.put(key.toString(), c.id);
        if (previous != null) {
            violations.add("[" + c.id + "] duplicate body — identical to " + previous);
        }
    }
}
