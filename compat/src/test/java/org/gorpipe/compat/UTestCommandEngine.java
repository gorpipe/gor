package org.gorpipe.compat;

import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;

public class UTestCommandEngine {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void theTemplateKeepsTheQueryOneArgument() {
        List<String> args = CommandEngine.arguments(
                "/bin/gorx {query} -gorroot {root} -cachedir {cache}",
                "-config {config}",
                "gor a.gor | calc x 1", Path.of("/r"), Path.of("/r/c"), null);
        Assert.assertEquals(List.of("/bin/gorx", "gor a.gor | calc x 1", "-gorroot", "/r",
                "-cachedir", "/r/c"), args);
    }

    @Test
    public void configArgumentsAreAddedOnlyWithAConfig() {
        List<String> args = CommandEngine.arguments("gorx {query}", "-config {config}",
                "q", Path.of("/r"), Path.of("/r/c"), Path.of("/r/gor_config.txt"));
        Assert.assertEquals(List.of("gorx", "q", "-config", "/r/gor_config.txt"), args);
    }

    @Test
    public void aGorpipeNorHeaderIsMarkedAsMissingThePositionColumns() {
        CompatResult r = CommandEngine.parse(0, "#RowNum\tx\n0\t1\n1\t1\n", "", CommandEngine.Dialect.GORPIPE);
        Assert.assertFalse(r.failed());
        Assert.assertTrue(r.norPositionColumnsDropped);
        Assert.assertEquals("RowNum\tx", r.header);
        Assert.assertEquals(List.of("0\t1", "1\t1"), r.rows);
    }

    @Test
    public void emptyRowsAndTrailingEmptyColumnsAreKept() {
        CompatResult r = CommandEngine.parse(0, "Chrom\tPos\tV\nchr1\t1\t\n\nchr1\t2\tx\n", "",
                CommandEngine.Dialect.GORPIPE);
        Assert.assertEquals(List.of("chr1\t1\t", "", "chr1\t2\tx"), r.rows);
    }

    @Test
    public void aNonZeroExitIsAnErrorEvenWithAHeaderOnStdout() {
        String stderr = "==== Data Error ====\nError in step: CALC x nosuch(1)\nInvalid String variable name: nosuch.\n"
                + "\nHeader: Chrom\tPos\nRow: All rows.\nGOR Version: 5.12.0\n";
        CompatResult r = CommandEngine.parse(255, "Chrom\tPos\tx\n", stderr, CommandEngine.Dialect.GORPIPE);
        Assert.assertTrue(r.failed());
        // The message runs to the version line; the repeated context it ends with
        // is what errorMatches tolerates.
        Assert.assertTrue(r.errorMessage, r.errorMessage.startsWith(
                "Error in step: CALC x nosuch(1)\nInvalid String variable name: nosuch."));
        Assert.assertFalse(r.errorMessage, r.errorMessage.contains("GOR Version"));
    }

    @Test
    public void anErrorMessageContinuesPastABlankLineUpToTheVersionLine() {
        // "Column X is not in header" is followed by a blank line and the columns.
        String stderr = "==== Data Error ====\nColumn REF is not in header\n\n1: CHROM\n2: POS\n\nGOR Version: 5.12\n";
        CompatResult r = CommandEngine.parse(255, "", stderr, CommandEngine.Dialect.GORPIPE);
        Assert.assertEquals("Column REF is not in header\n\n1: CHROM\n2: POS", r.errorMessage);
    }

    @Test
    public void anErrorMatchesWhenTheEngineOnlyAddsLinesAroundTheMessage() {
        // The command line prefixes "Command X in pipe step #N has some issues:",
        // repeats the context, and for an internal crash prints "Unexpected
        // error" and a stack trace; the engine's own lines must all be there.
        Assert.assertTrue(CommandEngine.errorMatches(
                "CALC: Minimum number of arguments not reached.",
                "Command CALC in pipe step #2 has some issues:\nCALC: Minimum number of arguments not reached."));
        Assert.assertTrue(CommandEngine.errorMatches(
                "class java.lang.NullPointerException: Cannot read field \"pos\"\n",
                "Unexpected error, please report if you see this.\nCannot read field \"pos\" \n"
                        + "java.lang.NullPointerException: Cannot read field \"pos\"\n\tat x.y(Z.java:1)"));
        Assert.assertTrue(CommandEngine.errorMatches("head of empty list",
                "Unexpected error, please report if you see this.\nhead of empty list \n"));
        // A different message, or the same lines out of order, does not match.
        Assert.assertFalse(CommandEngine.errorMatches("Column A is not in header", "Column B is not in header"));
        Assert.assertFalse(CommandEngine.errorMatches("first\nsecond", "second\nfirst"));
    }

    @Test
    public void partgorDebugLinesAreNotOutput() {
        // PARTGOR prints "splitSize N" with System.out.println while planning
        // (FINDINGS 2.27); it is not part of the result.
        CompatResult r = CommandEngine.parse(0, "splitSize 3\nChrom\tPos\nchr1\t1\n", "",
                CommandEngine.Dialect.GORPIPE);
        Assert.assertEquals("Chrom\tPos", r.header);
        Assert.assertEquals(List.of("chr1\t1"), r.rows);
    }

    @Test
    public void aPlainEngineIsTakenAsItPrints() {
        CompatResult r = CommandEngine.parse(0, "#RowNum\tx\n0\t1\n", "", CommandEngine.Dialect.PLAIN);
        Assert.assertEquals("#RowNum\tx", r.header);
        Assert.assertFalse(r.norPositionColumnsDropped);
        CompatResult e = CommandEngine.parse(3, "", "boom\n", CommandEngine.Dialect.PLAIN);
        Assert.assertEquals("boom", e.errorMessage);
    }

    @Test
    public void expectedOutputLosesThePositionColumnsTheEngineDropped() {
        CompatResult cli = CommandEngine.parse(0, "#RowNum\tx\n0\t1\n", "", CommandEngine.Dialect.GORPIPE);
        Assert.assertEquals("RowNum\tx\n0\t1\n",
                CommandEngine.inEngineForm("ChromNOR\tPosNOR\tRowNum\tx\nchrN\t0\t0\t1\n", cli));
        // A GOR result is left alone, and so is an expected error.
        CompatResult gor = CommandEngine.parse(0, "Chrom\tPos\nchr1\t1\n", "", CommandEngine.Dialect.GORPIPE);
        Assert.assertEquals("Chrom\tPos\nchr1\t1\n", CommandEngine.inEngineForm("Chrom\tPos\nchr1\t1\n", gor));
        Assert.assertEquals("ERROR: x\n", CommandEngine.inEngineForm("ERROR: x\n", cli));
    }

    @Test
    public void runsAnExternalProgramAndTimesOut() throws Exception {
        Path script = tmp.getRoot().toPath().resolve("engine.sh");
        Files.writeString(script, "#!/bin/sh\nif [ \"$1\" = slow ]; then sleep 30; fi\nprintf 'Chrom\\tPos\\nchr1\\t1\\n'\n");
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
        CommandEngine engine = new CommandEngine(script + " {query}", "", CommandEngine.Dialect.GORPIPE, 2);
        Path root = tmp.newFolder("root").toPath();

        CompatResult ok = engine.run("fast", root, null);
        Assert.assertEquals(List.of("chr1\t1"), ok.rows);
        CompatResult slow = engine.run("slow", root, null);
        Assert.assertTrue(slow.errorMessage, slow.errorMessage.startsWith("TIMEOUT"));
    }

    @Test
    public void theChildDoesNotInheritTheEnvironment() throws Exception {
        // ConfigManager can print the whole environment (ENGKNOW-4387); the engine
        // under test gets only what it needs to start.
        Path script = tmp.getRoot().toPath().resolve("env.sh");
        Files.writeString(script, "#!/bin/sh\nprintf 'Chrom\\tPos\\tE\\nchr1\\t1\\t%s\\n' \"${COMPAT_SECRET_PROBE:-unset}\"\n");
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
        CommandEngine engine = new CommandEngine(script + " {query}", "", CommandEngine.Dialect.GORPIPE, 5);
        ProcessBuilder pb = engine.processFor(List.of("x"), tmp.getRoot().toPath());
        pb.environment().forEach((k, v) -> Assert.assertTrue(k, CommandEngine.PASSED_ENV.contains(k)));
    }
}
