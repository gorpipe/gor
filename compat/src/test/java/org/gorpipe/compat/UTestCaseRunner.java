package org.gorpipe.compat;

import org.junit.Assert;
import org.junit.Test;

public class UTestCaseRunner {

    private static CompatCase specCase(String id, String mode, String query, String expected) {
        CompatCase c = new CompatCase();
        c.id = id;
        c.tier = "spec";
        c.mode = mode;
        c.source = "review";
        c.query = query;
        c.expected = expected;
        c.cites.add("documentation/src/command/CALC.rst");
        return c;
    }

    @Test
    public void exactMatchPasses() {
        CaseRunner.assertSpec(specCase("cmd.calc.t1", "exact", "norrows 1 | calc X 1+1",
                "ChromNOR\tPosNOR\tRowNum\tX\nchrN\t0\t0\t2\n"));
    }

    @Test
    public void exactMismatchFailsAndNamesTheCase() {
        CompatCase c = specCase("cmd.calc.t2", "exact", "norrows 1 | calc X 1+1",
                "ChromNOR\tPosNOR\tRowNum\tX\nchrN\t0\t0\t999\n");
        try {
            CaseRunner.assertSpec(c);
            Assert.fail("expected an AssertionError for a wrong golden");
        } catch (AssertionError expected) {
            Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("cmd.calc.t2"));
            Assert.assertTrue("failure must report the retained fixture directory",
                    expected.getMessage().contains("fixtures retained at"));
        }
    }

    @Test
    public void errorModePassesWhenQueryFails() {
        CaseRunner.assertSpec(specCase("cmd.calc.t3", "error", "norrows 1 | calc X", null));
    }

    @Test
    public void errorModeFailsWhenQuerySucceeds() {
        CompatCase c = specCase("cmd.calc.t4", "error", "norrows 1", null);
        try {
            CaseRunner.assertSpec(c);
            Assert.fail("expected an AssertionError — the query did not fail");
        } catch (AssertionError expected) {
            Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("cmd.calc.t4"));
        }
    }

    @Test
    public void errorContainsIsCheckedWhenPresent() {
        CompatCase c = specCase("syntax.unknown.t1", "error", "norrows 1 | nosuchcommand", null);
        c.errorContains = "NOSUCHCOMMAND";
        CaseRunner.assertSpec(c);

        CompatCase wrong = specCase("syntax.unknown.t2", "error", "norrows 1 | nosuchcommand", null);
        wrong.errorContains = "this text is not in the message";
        try {
            CaseRunner.assertSpec(wrong);
            Assert.fail("expected an AssertionError for a non-matching errorContains");
        } catch (AssertionError expected) {
            Assert.assertTrue(expected.getMessage(),
                    expected.getMessage().contains("this text is not in the message"));
        }
    }

    private static CompatCase pinnedDefect() {
        // The engine adds 1+1 correctly; pretend it is a defect pinned as "3"
        // with the correct answer recorded alongside.
        CompatCase c = specCase("fn.x.pinned_defect", "exact", "norrows 1 | calc X 1+1",
                "ChromNOR\tPosNOR\tRowNum\tX\nchrN\t0\t0\t3\n");
        c.knownDefect = "2.18";
        c.correct = new CompatCase.Correct();
        c.correct.mode = "exact";
        c.correct.expected = "ChromNOR\tPosNOR\tRowNum\tX\nchrN\t0\t0\t2\n";
        return c;
    }

    /**
     * Runs the body under a profile and puts back whatever was set before: the
     * suite itself may be running under -Dcompat.profile=spec, and clearing the
     * property would switch every later test in this JVM back to the default.
     */
    private static void withProfile(String profile, Runnable body) {
        String previous = System.getProperty(CaseRunner.PROFILE_PROPERTY);
        System.setProperty(CaseRunner.PROFILE_PROPERTY, profile);
        try {
            body.run();
        } finally {
            if (previous == null) {
                System.clearProperty(CaseRunner.PROFILE_PROPERTY);
            } else {
                System.setProperty(CaseRunner.PROFILE_PROPERTY, previous);
            }
        }
    }

    @Test
    public void theJavaProfileJudgesByThePinnedExpectation() {
        withProfile("java", () -> {
            try {
                CaseRunner.assertSpec(pinnedDefect());
                Assert.fail("the java profile should compare with the pinned 3");
            } catch (AssertionError expected) {
                Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("output mismatch"));
            }
        });
    }

    @Test
    public void theSpecProfileJudgesByTheCorrectAnswer() {
        withProfile("spec", () -> CaseRunner.assertSpec(pinnedDefect()));
    }

    @Test
    public void aProfileSetForTheWholeRunSurvivesTheProfileTests() {
        String before = System.getProperty(CaseRunner.PROFILE_PROPERTY);
        withProfile("spec", () -> { });
        withProfile("java", () -> { });
        Assert.assertEquals(before, System.getProperty(CaseRunner.PROFILE_PROPERTY));
    }

    @Test
    public void theSpecProfileUsesTheCorrectMode() {
        CompatCase c = specCase("fn.x.crash", "error", "norrows 1 | calc X nosuchfunction(1)", null);
        c.knownDefect = "2.20";
        c.correct = new CompatCase.Correct();
        c.correct.mode = "error";
        c.correct.errorContains = "nosuchfunction";
        withProfile("spec", () -> CaseRunner.assertSpec(c));
    }

    @Test
    public void inputFixturesAreMaterialisedUnderRoot() {
        CompatCase c = specCase("cmd.gor.t1", "exact", "gor ${ROOT}/basic.gor",
                "Chrom\tPos\tVal\nchr1\t1\t10\n");
        CompatInput in = new CompatInput();
        in.path = "basic.gor";
        in.content = "Chrom\tPos\tVal\nchr1\t1\t10\n";
        c.inputs.add(in);

        CaseRunner.assertSpec(c);
    }

    @Test
    public void binaryContentFileIsCopiedByteForByte() {
        // BAM, CRAM, .gorz and bgzipped VCF are binary. Copying them through a
        // String decode would corrupt them, so the case could only ever fail on
        // a broken file and never on the engine.
        CompatCase c = specCase("is.gor.bam_rows", "exact",
                "gor ${ROOT}/reads.bam | select 1-4",
                "Chromo\tPos\tEnd\tQName\n"
                        + "chr1\t101\t104\tr1\n"
                        + "chr1\t201\t205\tr2\n"
                        + "chr2\t151\t153\tr3\n");
        for (String name : new String[]{"reads.bam", "reads.bam.bai"}) {
            CompatInput in = new CompatInput();
            in.path = name;
            in.contentFile = "formats/" + name;
            c.inputs.add(in);
        }

        CaseRunner.assertSpec(c);
    }

    @Test
    public void outputIsCanonicalisedSoTheTempRootNeverLeaksIn() {
        // The project root is a fresh temp directory per run, so any output that
        // echoes a path — engine error messages routinely do — would differ on
        // every run and could never be pinned to a baseline.
        CompatCase c = specCase("cmd.bucketsplit.t1", "exact",
                "gor ${ROOT}/left.gor | BUCKETSPLIT -b 100 ${ROOT}/right.gor", null);
        CompatInput left = new CompatInput();
        left.path = "left.gor";
        left.content = "Chrom\tPos\tVal\nchr1\t1\t10\n";
        c.inputs.add(left);
        CompatInput right = new CompatInput();
        right.path = "right.gor";
        right.content = "Chrom\tPos\tGene\nchr1\t1\tBRCA1\n";
        c.inputs.add(right);

        CompatResult first = CaseRunner.run(c);
        CompatResult second = CaseRunner.run(c);

        Assert.assertTrue("expected this query to fail", first.failed());
        Assert.assertFalse("temp root leaked into the output: " + first.errorMessage,
                first.errorMessage.contains("gor-compat-"));
        Assert.assertTrue("the root path should be reported as ${ROOT}: " + first.errorMessage,
                first.errorMessage.contains("${ROOT}"));
        Assert.assertEquals("output must be identical across runs to be baselineable",
                first.errorMessage, second.errorMessage);
    }

    @Test
    public void aHangingQueryTimesOutInsteadOfWedgingTheSuite() {
        // SLEEP blocks for its argument in milliseconds, so it hangs on purpose
        // and this test does not depend on an engine defect existing. Without a
        // bound the suite hangs in CI, so a case that does not finish records a
        // timeout as its behaviour.
        String previous = System.getProperty(CaseRunner.TIMEOUT_PROPERTY);
        System.setProperty(CaseRunner.TIMEOUT_PROPERTY, "2");
        try {
            long start = System.currentTimeMillis();
            CompatResult r = CaseRunner.run(specCase("fn.sleep.t1", "exact",
                    "norrows 1 | calc X SLEEP(60000)", null));
            long elapsed = System.currentTimeMillis() - start;

            Assert.assertTrue("expected the case to fail on timeout", r.failed());
            Assert.assertTrue("actual: " + r.errorMessage, r.errorMessage.contains("TIMEOUT"));
            Assert.assertTrue("timeout was not enforced; took " + elapsed + "ms",
                    elapsed < 30_000);
        } finally {
            if (previous == null) {
                System.clearProperty(CaseRunner.TIMEOUT_PROPERTY);
            } else {
                System.setProperty(CaseRunner.TIMEOUT_PROPERTY, previous);
            }
        }
    }

    @Test
    public void runReturnsResultWithoutAsserting() {
        CompatResult r = CaseRunner.run(specCase("cmd.calc.t5", "exact", "norrows 2", null));
        Assert.assertFalse(r.failed());
        Assert.assertEquals("ChromNOR\tPosNOR\tRowNum", r.header);
        Assert.assertEquals(2, r.rows.size());
    }
}
