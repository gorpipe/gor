package org.gorpipe.compat;

import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Surface coverage, derived from the corpus rather than declared.
 *
 * Attribution is textual: the query is split on the pipe and the first token of
 * each stage is resolved against the registry. It will over-attribute
 * occasionally (a command name inside a string literal) and under-attribute where
 * a flag arrives indirectly. It is a ledger of what the corpus reaches, not proof
 * that code ran — JaCoCo remains the check on execution.
 */
public final class CoverageReport {

    private final List<CompatCase> cases;
    private final SurfaceInventory inventory;
    private final Set<String> coveredCommands = new TreeSet<>();
    private final Set<String> coveredFlags = new TreeSet<>();
    private final Set<String> coveredFunctions = new TreeSet<>();
    private final Set<String> coveredInputSources = new TreeSet<>();
    private final Set<String> coveredMacros = new TreeSet<>();
    private final Set<String> specCommands = new TreeSet<>();
    private final Set<String> specFunctions = new TreeSet<>();
    private final Set<String> coveredInputSourceFlags = new TreeSet<>();
    private final Set<String> coveredNorCommands = new TreeSet<>();
    private final int excluded;

    private CoverageReport(List<CompatCase> cases, SurfaceInventory inventory) {
        this.cases = cases;
        this.inventory = inventory;
        this.excluded = countExclusions();
        attribute();
    }

    public static CoverageReport of(List<CompatCase> cases, SurfaceInventory inventory) {
        return new CoverageReport(cases, inventory);
    }

    private void attribute() {
        for (CompatCase c : cases) {
            String upper = c.query.toUpperCase(Locale.ROOT);
            // A command covered in GOR is not thereby covered in NOR: the contexts
            // differ in which commands are allowed and in what they take.
            boolean isNorQuery = c.query.trim().toLowerCase(Locale.ROOT).startsWith("nor ");
            boolean isSpec = "spec".equals(c.tier);

            for (String trimmed : stages(c.query)) {
                String first = trimmed.split("\\s+")[0].toUpperCase(Locale.ROOT);

                // A name can belong to more than one registry, so each is checked
                // rather than matched exclusively: CMD is both a pipe command and
                // an input source.
                SurfaceInventory.CommandSurface asSource = inventory.inputSources().get(first);
                if (asSource != null) {
                    coveredInputSources.add(first);
                    for (String flag : asSource.allFlags()) {
                        if (mentionsFlag(trimmed, flag)) {
                            coveredInputSourceFlags.add(first + " " + flag);
                        }
                    }
                }
                if (inventory.macros().containsKey(first)) {
                    coveredMacros.add(first);
                }

                SurfaceInventory.CommandSurface surface = inventory.commands().get(first);
                if (surface == null) {
                    continue;
                }
                coveredCommands.add(first);
                if (isSpec) {
                    specCommands.add(first);
                }
                if (isNorQuery) {
                    coveredNorCommands.add(first);
                }
                for (String flag : surface.allFlags()) {
                    if (mentionsFlag(trimmed, flag)) {
                        coveredFlags.add(first + " " + flag);
                    }
                }
            }

            for (String fn : inventory.functionNames()) {
                if (callsFunction(upper, fn.toUpperCase(Locale.ROOT))) {
                    coveredFunctions.add(fn);
                    if (isSpec) {
                        specFunctions.add(fn);
                    }
                }
            }
        }
    }

    private static final java.util.regex.Pattern STATEMENT_HEAD =
            java.util.regex.Pattern.compile("(?i)^(create|def)\\s+\\S+\\s*=\\s*");

    /**
     * The pipe stages of a query, each starting at its command word: statements
     * of a script are split on ';', the "create x =" or "def x =" head is
     * dropped, and a nested query "<(...)" starts stages of its own.
     */
    static List<String> stages(String query) {
        List<String> out = new ArrayList<>();
        for (String statement : query.split(";")) {
            String body = STATEMENT_HEAD.matcher(statement.trim()).replaceFirst("");
            for (String stage : body.split("\\||<\\(")) {
                String trimmed = stage.trim();
                if (!trimmed.isEmpty()) {
                    out.add(trimmed);
                }
            }
        }
        return out;
    }

    /** Commands with at least one spec case: correctness, not just change, is checked. */
    public Set<String> specCommands() {
        return java.util.Collections.unmodifiableSet(specCommands);
    }

    /**
     * Spec-covered commands that count toward the reachable total: a spec case
     * may use an excluded command (WRITE to set up a fixture), which must not
     * stand in for a reachable one.
     */
    public long specReachableCommands() {
        Set<String> excludedCmds = excludedElements("cmd.");
        return specCommands.stream().filter(name -> !excludedCmds.contains(name)).count();
    }

    /** Functions with at least one spec case. */
    public Set<String> specFunctions() {
        return java.util.Collections.unmodifiableSet(specFunctions);
    }

    /** A call of fn, not of a longer name ending in it: SUBSTR( is not STR(. */
    static boolean callsFunction(String upperQuery, String fn) {
        int from = 0;
        while (true) {
            int at = upperQuery.indexOf(fn + "(", from);
            if (at < 0) {
                return false;
            }
            char before = at == 0 ? ' ' : upperQuery.charAt(at - 1);
            if (!Character.isLetterOrDigit(before) && before != '_') {
                return true;
            }
            from = at + 1;
        }
    }

    /** Word-boundary match, so that -s does not count as -snpsnp. */
    private static boolean mentionsFlag(String stage, String flag) {
        return stage.matches(".*(^|\\s)" + java.util.regex.Pattern.quote(flag) + "($|\\s).*");
    }

    /**
     * The elements named in inventory/exclusions.yml, by prefix.
     *
     * A gap on excluded surface is deliberate; a gap anywhere else is a lead. The
     * report separates them because most of what is left is the former, and one
     * combined number reads as far more outstanding work than there is.
     */
    @SuppressWarnings("unchecked")
    private Set<String> excludedElements(String prefix) {
        Set<String> names = new TreeSet<>();
        Path file = CaseLoader.moduleRoot().resolve("inventory/exclusions.yml");
        if (!Files.exists(file)) {
            return names;
        }
        try (InputStream in = Files.newInputStream(file)) {
            Object parsed = new Yaml().load(in);
            if (parsed instanceof List) {
                for (Object item : (List<Object>) parsed) {
                    if (!(item instanceof Map)) {
                        continue;
                    }
                    Object element = ((Map<String, Object>) item).get("element");
                    if (element != null && String.valueOf(element).startsWith(prefix)) {
                        names.add(String.valueOf(element).substring(prefix.length()));
                    }
                }
            }
        } catch (IOException e) {
            return names;
        }
        return names;
    }

    /** Uncovered commands that are uncovered on purpose. */
    public int excludedCommandGaps() {
        Set<String> excluded = excludedElements("cmd.");
        int gaps = 0;
        for (String name : uncoveredCommands()) {
            if (excluded.contains(name)) {
                gaps++;
            }
        }
        return gaps;
    }

    /**
     * The uncovered flags that are nobody's deliberate decision — the worklist.
     *
     * The flag counts alone say how many are left but not which, and the gaps file
     * names only the flags with no curated value. A flag that has a value and still
     * goes unreached leaves no trace anywhere, so it is named here.
     */
    public List<String> reachableFlagGaps() {
        Set<String> excludedCommands = excludedElements("cmd.");
        Set<String> excludedFlags = excludedElements("flag.");
        List<String> open = new ArrayList<>();
        for (SurfaceInventory.CommandSurface c : inventory.commands().values()) {
            if (excludedCommands.contains(c.name)) {
                continue;
            }
            for (String flag : c.allFlags()) {
                String id = c.name + " " + flag;
                if (!coveredFlags.contains(id) && !excludedFlags.contains(id)) {
                    open.add(id);
                }
            }
        }
        Collections.sort(open);
        return open;
    }

    /**
     * Uncovered flags excluded on purpose: either the whole command is excluded,
     * or the flag itself is named as "flag.<COMMAND> <flag>". The second form is
     * for a flag that cannot be covered though its command can — one whose output
     * depends on the clock or the machine, so no stable baseline exists for it.
     */
    private int excludedFlagGaps() {
        Set<String> excludedCommands = excludedElements("cmd.");
        Set<String> excludedFlags = excludedElements("flag.");
        int gaps = 0;
        for (SurfaceInventory.CommandSurface c : inventory.commands().values()) {
            boolean wholeCommand = excludedCommands.contains(c.name);
            for (String flag : c.allFlags()) {
                String id = c.name + " " + flag;
                if (coveredFlags.contains(id)) {
                    continue;
                }
                if (wholeCommand || excludedFlags.contains(id)) {
                    gaps++;
                }
            }
        }
        return gaps;
    }

    @SuppressWarnings("unchecked")
    private int countExclusions() {
        Path file = CaseLoader.moduleRoot().resolve("inventory/exclusions.yml");
        if (!Files.exists(file)) {
            return 0;
        }
        try (InputStream in = Files.newInputStream(file)) {
            Object parsed = new Yaml().load(in);
            return parsed instanceof List ? ((List<Object>) parsed).size() : 0;
        } catch (IOException e) {
            return 0;
        }
    }

    public int commandsCovered() {
        return coveredCommands.size();
    }

    public int flagsCovered() {
        return coveredFlags.size();
    }

    public int functionsCovered() {
        return coveredFunctions.size();
    }

    public int inputSourcesCovered() {
        return coveredInputSources.size();
    }

    public int macrosCovered() {
        return coveredMacros.size();
    }

    public int inputSourceFlagsCovered() {
        return coveredInputSourceFlags.size();
    }

    /** Commands exercised inside a NOR query, as opposed to a GOR one. */
    public int norCommandsCovered() {
        return coveredNorCommands.size();
    }

    public int excludedCount() {
        return excluded;
    }

    public List<String> uncoveredCommands() {
        List<String> uncovered = new ArrayList<>();
        for (String name : inventory.commands().keySet()) {
            if (!coveredCommands.contains(name)) {
                uncovered.add(name);
            }
        }
        return uncovered;
    }

    public String render() {
        long spec = cases.stream().filter(CompatCase::isSpec).count();
        long baseline = cases.stream().filter(CompatCase::isBaseline).count();

        int totalCommands = inventory.commands().size();
        int totalFlags = inventory.totalFlagCount();
        int totalFunctions = inventory.functionNames().size();

        StringBuilder sb = new StringBuilder();
        sb.append("COMPATIBILITY SUITE\n");
        sb.append(String.format(Locale.ROOT, "  SPEC      %5d cases%n", spec));
        sb.append(String.format(Locale.ROOT, "  BASELINE  %5d cases%n", baseline));
        sb.append("  SURFACE\n");
        int commandGaps = totalCommands - commandsCovered();
        int flagGaps = totalFlags - flagsCovered();
        sb.append(String.format(Locale.ROOT,
                "    commands   %4d/%-4d  %d gaps (%d excluded, %d reachable)%n",
                commandsCovered(), totalCommands, commandGaps,
                excludedCommandGaps(), commandGaps - excludedCommandGaps()));
        sb.append(String.format(Locale.ROOT,
                "    flags      %4d/%-4d  %d gaps (%d excluded, %d reachable)%n",
                flagsCovered(), totalFlags, flagGaps,
                excludedFlagGaps(), flagGaps - excludedFlagGaps()));
        List<String> openFlags = reachableFlagGaps();
        if (!openFlags.isEmpty() && openFlags.size() <= 12) {
            sb.append("      open: ").append(String.join(", ", openFlags)).append('\n');
        }
        sb.append(String.format(Locale.ROOT, "    functions  %4d/%-4d  %d gaps%n",
                functionsCovered(), totalFunctions, totalFunctions - functionsCovered()));
        int totalInputSources = inventory.inputSources().size();
        int totalMacros = inventory.macros().size();
        sb.append(String.format(Locale.ROOT, "    inputsrc   %4d/%-4d  %d gaps%n",
                inputSourcesCovered(), totalInputSources,
                totalInputSources - inputSourcesCovered()));
        sb.append(String.format(Locale.ROOT, "    macros     %4d/%-4d  %d gaps%n",
                macrosCovered(), totalMacros, totalMacros - macrosCovered()));
        long norCapable = inventory.commands().values().stream()
                .filter(c -> c.norCommand).count();
        sb.append(String.format(Locale.ROOT, "    nor ctx    %4d/%-4d  %d gaps%n",
                norCommandsCovered(), norCapable, norCapable - norCommandsCovered()));
        int totalSourceFlags = inventory.inputSources().values().stream()
                .mapToInt(c -> c.allFlags().size()).sum();
        sb.append(String.format(Locale.ROOT, "    src flags  %4d/%-4d  %d gaps%n",
                inputSourceFlagsCovered(), totalSourceFlags,
                totalSourceFlags - inputSourceFlagsCovered()));
        // Coverage above counts both tiers. This line counts only spec cases,
        // whose expected output was derived independently of the engine.
        Set<String> excludedCmds = excludedElements("cmd.");
        long reachableCommands = inventory.commands().keySet().stream()
                .filter(name -> !excludedCmds.contains(name)).count();
        sb.append(String.format(Locale.ROOT,
                "  CORRECT   commands %d/%d, functions %d/%d have a spec case%n",
                specReachableCommands(), reachableCommands,
                specFunctions.size(), totalFunctions));
        sb.append(String.format(Locale.ROOT, "  EXCLUDED  %d element(s)"
                + " (see inventory/exclusions.yml)%n", excluded));
        return sb.toString();
    }
}
