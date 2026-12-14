package org.gorpipe.compat;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Runs the corpus against a GOR implementation that is an external program: a
 * new engine, or this repository's own gorpipe command line.
 *
 * The program is described by a command template whose placeholders are filled
 * per case: {query} (one argument, whatever it contains), {root} (the case's
 * project root), {cache} (a cache directory inside it) and, in a separate
 * template used only when the case has an engine config file, {config}. For
 * gorpipe:
 *
 *   -Dcompat.engine=command
 *   -Dcompat.engine.command="/path/gorpipe {query} -gorroot {root} -cachedir {cache}"
 *   -Dcompat.engine.config="-config {config}"
 *   -Dcompat.engine.dialect=gorpipe
 *
 * The result is the program's stdout when it exits 0 and an error, with the
 * message the dialect extracts, otherwise. Only differences that are a matter of
 * how the program prints, not what it computes, are absorbed, each by a rule
 * named here:
 *
 *  - NOR position columns (gorpipe): the command line prints NOR results
 *    without ChromNOR and PosNOR and marks the header with '#'. The result is
 *    flagged, and the expected output loses those two columns before comparing
 *    (inEngineForm), rather than the result gaining them back: a NOR query over
 *    a GOR source puts the real chromosome in ChromNOR, which cannot be
 *    reconstructed.
 *  - Error banner (gorpipe): an error is printed to stderr as a
 *    "==== ... Error ====" banner, the message, a blank line and context; the
 *    message is what lies between the banner and the blank line.
 *  - PARTGOR debug lines (gorpipe): "splitSize N" lines that PARTGOR prints with
 *    System.out (FINDINGS 2.27) are not output.
 *
 * Everything else is compared as printed: empty rows and trailing empty columns
 * are data. The program runs with a minimal environment, so an engine that logs
 * its configuration cannot print the caller's secrets (ENGKNOW-4387), and its
 * stderr is used only to extract an error message.
 */
public final class CommandEngine implements Engine {

    public enum Dialect { GORPIPE, PLAIN }

    /** The only variables the program inherits. */
    static final Set<String> PASSED_ENV = Set.of("PATH", "JAVA_HOME", "HOME", "LANG", "LC_ALL", "TMPDIR", "USER");

    private static final Pattern BANNER = Pattern.compile("^==== .* ====$");
    private static final Pattern PARTGOR_DEBUG = Pattern.compile("^(splitSize|targetGroupSize2?) .*$");

    private final String command;
    private final String configTemplate;
    private final Dialect dialect;
    private final int timeoutSeconds;

    public CommandEngine(String command, String configTemplate, Dialect dialect, int timeoutSeconds) {
        this.command = command;
        this.configTemplate = configTemplate == null ? "" : configTemplate;
        this.dialect = dialect;
        this.timeoutSeconds = timeoutSeconds;
    }

    static CommandEngine fromSystemProperties() {
        String command = System.getProperty("compat.engine.command");
        if (command == null || command.isBlank()) {
            throw new IllegalArgumentException("compat.engine=command needs compat.engine.command, "
                    + "a template such as \"/path/engine {query} -gorroot {root} -cachedir {cache}\"");
        }
        Dialect dialect = Dialect.valueOf(System.getProperty("compat.engine.dialect", "plain")
                .trim().toUpperCase(java.util.Locale.ROOT));
        int timeout = Integer.getInteger(CaseRunner.TIMEOUT_PROPERTY, 20);
        return new CommandEngine(command, System.getProperty("compat.engine.config", ""), dialect, timeout);
    }

    /** Fills a template. {query} stays one argument even when it contains spaces. */
    static List<String> arguments(String command, String configTemplate, String query,
                                  Path root, Path cache, Path config) {
        List<String> args = new ArrayList<>(fill(command, query, root, cache, config));
        if (config != null && !configTemplate.isBlank()) {
            args.addAll(fill(configTemplate, query, root, cache, config));
        }
        return args;
    }

    private static List<String> fill(String template, String query, Path root, Path cache, Path config) {
        List<String> out = new ArrayList<>();
        for (String token : template.trim().split("\\s+")) {
            if (token.equals("{query}")) {
                out.add(query);
                continue;
            }
            String t = token.replace("{root}", root.toAbsolutePath().toString())
                    .replace("{cache}", cache.toAbsolutePath().toString());
            if (config != null) {
                t = t.replace("{config}", config.toAbsolutePath().toString());
            }
            out.add(t);
        }
        return out;
    }

    ProcessBuilder processFor(List<String> args, Path workingDir) {
        ProcessBuilder pb = new ProcessBuilder(args).directory(workingDir.toFile());
        Map<String, String> env = pb.environment();
        env.keySet().removeIf(k -> !PASSED_ENV.contains(k));
        return pb;
    }

    @Override
    public CompatResult run(String query, Path projectRoot, Path configFile) {
        Path cache = projectRoot.resolve(CompatExecutor.CACHE_DIR);
        try {
            Files.createDirectories(cache);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        List<String> args = arguments(command, configTemplate, query, projectRoot, cache, configFile);
        Process process;
        try {
            process = processFor(args, projectRoot).start();
        } catch (IOException e) {
            return CompatResult.error("ENGINE NOT STARTED: " + e.getMessage());
        }
        try {
            process.getOutputStream().close();
        } catch (IOException ignored) {
            // The program reads nothing; a closed stdin only tells it so.
        }
        CompletableFuture<String> out = CompletableFuture.supplyAsync(() -> drain(process.getInputStream()));
        CompletableFuture<String> err = CompletableFuture.supplyAsync(() -> drain(process.getErrorStream()));
        try {
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                return CompatResult.error("TIMEOUT: query did not finish within " + timeoutSeconds + "s");
            }
            return parse(process.exitValue(), out.get(), err.get(), dialect);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            return CompatResult.error("INTERRUPTED while running the case");
        } catch (Exception e) {
            return CompatResult.error("ENGINE OUTPUT UNREADABLE: " + e);
        }
    }

    private static String drain(InputStream in) {
        try (in) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The result a program's exit code and output stand for, under the dialect's rules. */
    static CompatResult parse(int exitCode, String stdout, String stderr, Dialect dialect) {
        if (exitCode != 0) {
            return CompatResult.error(errorMessage(stdout, stderr, dialect));
        }
        List<String> lines = lines(stdout);
        if (dialect == Dialect.GORPIPE) {
            while (!lines.isEmpty() && PARTGOR_DEBUG.matcher(lines.get(0)).matches()) {
                lines.remove(0);
            }
        }
        if (lines.isEmpty()) {
            return CompatResult.error("ENGINE PRINTED NOTHING (exit 0)");
        }
        String header = lines.get(0);
        boolean norStripped = false;
        if (dialect == Dialect.GORPIPE && header.startsWith("#")) {
            header = header.substring(1);
            norStripped = true;
        }
        return CompatResult.ok(header, lines.subList(1, lines.size()), norStripped);
    }

    /** Output lines; only the newline that ends the last line is not a line of its own. */
    private static List<String> lines(String text) {
        if (text.isEmpty()) {
            return new ArrayList<>();
        }
        String body = text.endsWith("\n") ? text.substring(0, text.length() - 1) : text;
        return new ArrayList<>(Arrays.asList(body.split("\n", -1)));
    }

    private static String errorMessage(String stdout, String stderr, Dialect dialect) {
        if (dialect == Dialect.GORPIPE) {
            for (String stream : new String[]{stderr, stdout}) {
                List<String> lines = lines(stream);
                for (int i = 0; i < lines.size(); i++) {
                    if (BANNER.matcher(lines.get(i)).matches()) {
                        List<String> message = new ArrayList<>();
                        for (int j = i + 1; j < lines.size(); j++) {
                            String l = lines.get(j);
                            if (l.startsWith("GOR Version:") || l.startsWith("Request ID:")) {
                                break;
                            }
                            message.add(l);
                        }
                        while (!message.isEmpty() && message.get(message.size() - 1).isBlank()) {
                            message.remove(message.size() - 1);
                        }
                        return String.join("\n", message);
                    }
                }
            }
        }
        return stderr.strip();
    }

    /**
     * Whether an engine's error text carries an expected error message (rule:
     * error decoration). The gorpipe command line wraps the engine's message:
     * "Command X in pipe step #N has some issues:" before it, the context again
     * after it, and for an internal crash "Unexpected error ..." and a stack
     * trace, with the exception class printed without the "class " the in-process
     * message has. Every non-blank line of the expected message must appear, in
     * order, within a line of the engine's text; the engine may only add lines.
     */
    static boolean errorMatches(String expected, String actual) {
        List<String> actualLines = lines(actual);
        int i = 0;
        for (String raw : lines(expected)) {
            String want = raw.strip();
            if (want.startsWith("class ")) {
                want = want.substring("class ".length());
            }
            if (want.isEmpty()) {
                continue;
            }
            boolean found = false;
            while (i < actualLines.size()) {
                if (actualLines.get(i++).strip().contains(want)) {
                    found = true;
                    break;
                }
            }
            if (!found) {
                return false;
            }
        }
        return true;
    }

    /** Whether the engine under test is the gorpipe command line (error decoration applies). */
    static boolean decoratesErrors() {
        return CaseRunner.ENGINE instanceof CommandEngine
                && ((CommandEngine) CaseRunner.ENGINE).dialect == Dialect.GORPIPE;
    }

    /**
     * The expected output in the form this engine prints it: without ChromNOR and
     * PosNOR when the engine dropped them. A recorded error is left as it is.
     */
    static String inEngineForm(String expected, CompatResult result) {
        if (!result.norPositionColumnsDropped || !expected.startsWith("ChromNOR\tPosNOR\t")) {
            return expected;
        }
        StringBuilder sb = new StringBuilder();
        for (String line : lines(expected)) {
            String[] parts = line.split("\t", 3);
            sb.append(parts.length == 3 ? parts[2] : "").append('\n');
        }
        return sb.toString();
    }
}
