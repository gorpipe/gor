package org.gorpipe.compat;

import org.junit.Assert;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public class UTestCaseLint {

    private static CompatCase c(String id, String query) {
        CompatCase x = new CompatCase();
        x.id = id;
        x.tier = "spec";
        x.mode = "exact";
        x.source = "review";
        x.query = query;
        x.expected = "h\nv\n";
        x.cites.add("documentation/src/command/CALC.rst");
        return x;
    }

    @Test
    public void cleanCorpusProducesNoViolations() {
        List<String> v = CaseLint.check(Collections.singletonList(c("cmd.a.one", "norrows 1")));
        Assert.assertTrue(v.toString(), v.isEmpty());
    }

    @Test
    public void nonDeterministicConstructIsAViolation() {
        List<String> v = CaseLint.check(
                Collections.singletonList(c("cmd.a.rand", "norrows 1 | calc X random()")));
        Assert.assertEquals(v.toString(), 1, v.size());
        Assert.assertTrue(v.get(0), v.get(0).contains("random"));
    }

    @Test
    public void machineIdentityIsAViolation() {
        // IP returns the host's address, which changes with the network rather
        // than with the engine.
        List<String> v = CaseLint.check(
                Collections.singletonList(c("fn.ip.a", "norrows 1 | calc X IP()")));
        Assert.assertEquals(v.toString(), 1, v.size());
        Assert.assertTrue(v.get(0), v.get(0).contains("ip("));
    }

    @Test
    public void buildIdentityIsAViolation() {
        // GORVERSION embeds the git SHA, so a baseline for it changes on every
        // commit. Reviewers who see baseline churn every commit stop reading the
        // diffs, which is the one habit that makes the whole tier worthless.
        List<String> v = CaseLint.check(
                Collections.singletonList(c("fn.gorversion.a", "norrows 1 | calc X GORVERSION()")));
        Assert.assertEquals(v.toString(), 1, v.size());
        Assert.assertTrue(v.get(0), v.get(0).contains("gorversion"));
    }

    @Test
    public void absolutePathOutsideRootIsAViolation() {
        List<String> v = CaseLint.check(
                Collections.singletonList(c("cmd.a.abs", "gor /Users/someone/data.gor")));
        Assert.assertEquals(v.toString(), 1, v.size());
        Assert.assertTrue(v.get(0), v.get(0).contains("absolute path"));
    }

    @Test
    public void rootPlaceholderIsNotAnAbsolutePathViolation() {
        List<String> v = CaseLint.check(
                Collections.singletonList(c("cmd.a.ok", "gor ${ROOT}/data.gor")));
        Assert.assertTrue(v.toString(), v.isEmpty());
    }

    @Test
    public void identicalBodiesAreAViolation() {
        List<String> v = CaseLint.check(Arrays.asList(
                c("cmd.a.one", "norrows 1"),
                c("cmd.a.dup", "norrows 1")));
        Assert.assertEquals(v.toString(), 1, v.size());
        Assert.assertTrue(v.get(0), v.get(0).contains("duplicate body"));
    }

    @Test
    public void unreferencedInputIsAViolation() {
        CompatCase x = c("cmd.a.orphan", "norrows 1");
        CompatInput in = new CompatInput();
        in.path = "unused.gor";
        in.content = "h\n";
        x.inputs.add(in);

        List<String> v = CaseLint.check(Collections.singletonList(x));
        Assert.assertEquals(v.toString(), 1, v.size());
        Assert.assertTrue(v.get(0), v.get(0).contains("unused.gor"));
    }

    @Test
    public void inputNamedOnlyByADictionaryIsReferenced() {
        // A .gord names its part files; the query names only the dictionary. The
        // parts are still used, so declaring them is not an orphan.
        CompatCase x = c("dict.a.parts", "gor ${ROOT}/vars.gord");
        x.inputs.add(input("vars.gord", "a.gor\tP1\n"));
        x.inputs.add(input("a.gor", "Chrom\tPos\nchr1\t1\n"));

        List<String> v = CaseLint.check(Collections.singletonList(x));
        Assert.assertTrue(v.toString(), v.isEmpty());
    }

    @Test
    public void indexBesideAReachedInputIsReferenced() {
        // The engine finds reads.bam.bai, vars.vcf.gz.tbi and ref.fa.fai by
        // naming convention; no query ever spells them out.
        CompatCase x = c("is.gor.indexed", "gor ${ROOT}/reads.bam");
        x.inputs.add(input("reads.bam", "x"));
        x.inputs.add(input("reads.bam.bai", "x"));

        List<String> v = CaseLint.check(Collections.singletonList(x));
        Assert.assertTrue(v.toString(), v.isEmpty());
    }

    @Test
    public void indexOfAnUnreachedInputIsStillAViolation() {
        CompatCase x = c("is.gor.orphanindex", "gor ${ROOT}/other.gor");
        x.inputs.add(input("other.gor", "Chrom\tPos\nchr1\t1\n"));
        x.inputs.add(input("reads.bam.bai", "x"));

        List<String> v = CaseLint.check(Collections.singletonList(x));
        Assert.assertEquals(v.toString(), 1, v.size());
    }

    @Test
    public void inputNamedOnlyByAnOrphanIsStillAViolation() {
        // Reachability starts at the query: a file named only by an unused input
        // is as unused as the input that names it.
        CompatCase x = c("dict.a.orphans", "norrows 1");
        x.inputs.add(input("vars.gord", "a.gor\tP1\n"));
        x.inputs.add(input("a.gor", "Chrom\tPos\nchr1\t1\n"));

        List<String> v = CaseLint.check(Collections.singletonList(x));
        Assert.assertEquals(v.toString(), 2, v.size());
    }

    private static CompatInput input(String path, String content) {
        CompatInput in = new CompatInput();
        in.path = path;
        in.content = content;
        return in;
    }

    @Test
    public void errorTextThatTheQueryAlsoContainsIsAViolation() {
        // An error message usually echoes the query, so errorContains "INVSTUDENT"
        // passes for any failure of a query that calls INVSTUDENT — including
        // one that fails for an unrelated reason.
        CompatCase x = c("fn.a.echo", "norrows 1 | calc X INVSTUDENT(1.5,1.5)");
        x.mode = "error";
        x.expected = null;
        x.errorContains = "INVSTUDENT";
        CompatCase ok = c("fn.a.real", "norrows 1 | calc X INVSTUDENT(2.5,1.5)");
        ok.mode = "error";
        ok.expected = null;
        ok.errorContains = "must be in (0,1]";
        CompatCase rows = c("fn.a.rows", "norrows 1 | calc X 2");

        List<String> v = CaseLint.check(java.util.Arrays.asList(x, ok, rows));
        Assert.assertEquals(v.toString(), 1, v.size());
        Assert.assertTrue(v.get(0), v.get(0).contains("fn.a.echo"));
    }

    @Test
    public void aFeatureWhoseSpecCasesCheckNoRowsIsAViolation() {
        // Errors and empty results are worth pinning, but a feature checked only
        // by them never shows the engine computing anything right.
        CompatCase empty = c("cmd.b.empty", "norrows 1 | where 1=0");
        empty.expected = "ChromNOR\tPosNOR\tRowNum\n";
        CompatCase err = c("cmd.b.err", "norrows 1 | where");
        err.mode = "error";
        err.expected = null;
        CompatCase elsewhere = c("cmd.c.rows", "norrows 1 | calc X 2");

        List<String> v = CaseLint.check(java.util.Arrays.asList(empty, err, elsewhere));
        Assert.assertEquals(v.toString(), 1, v.size());
        Assert.assertTrue(v.get(0), v.get(0).contains("cmd.b"));
    }

    @Test
    public void aNonDeterministicFunctionIsMatchedByItsWholeName() {
        // IP( is the machine's address; LISTZIP( and LISTSIZE( merely end in it.
        Assert.assertEquals("ip(", CaseLint.nonDeterministicToken("norrows 1 | calc x ip()"));
        Assert.assertNull(CaseLint.nonDeterministicToken("norrows 1 | calc x listzip('a,b','1,2')"));
        Assert.assertNull(CaseLint.nonDeterministicToken("norrows 1 | calc x listsize('a,b')"));
        Assert.assertNotNull(CaseLint.nonDeterministicToken("norrows 1 | calc x syscpuload()"));
        Assert.assertNotNull(CaseLint.nonDeterministicToken("norrows 1 | calc x edate()"));
    }

    @Test
    public void aCorrectAnswerNeedsAKnownDefectAndViceVersa() {
        CompatCase a = c("fn.a.correct_only", "norrows 1 | calc X 1");
        a.correct = new CompatCase.Correct();
        a.correct.mode = "exact";
        a.correct.expected = "h\nv\n";
        CompatCase b = c("fn.a.defect_only", "norrows 1 | calc X 2");
        b.knownDefect = "2.18";
        CompatCase ok = c("fn.a.both", "norrows 1 | calc X 3");
        ok.knownDefect = "2.18";
        ok.correct = new CompatCase.Correct();
        ok.correct.mode = "exact";
        ok.correct.expected = "h\nv\n";

        List<String> v = CaseLint.check(java.util.Arrays.asList(a, b, ok));
        Assert.assertEquals(v.toString(), 2, v.size());
    }

    @Test
    public void anExactCorrectAnswerNeedsAtLeastAHeader() {
        // A header with no rows is a legitimate correct answer next to a pin that
        // errors: a seek to a missing chromosome should give nothing, not fail.
        CompatCase empty = c("fn.b.no_header", "norrows 1 | calc X 1");
        empty.knownDefect = "2.18";
        empty.correct = new CompatCase.Correct();
        empty.correct.mode = "exact";
        CompatCase headerOnly = c("fn.b.header_only", "norrows 1 | calc X 2");
        headerOnly.knownDefect = "2.18";
        headerOnly.correct = new CompatCase.Correct();
        headerOnly.correct.mode = "exact";
        headerOnly.correct.expected = "Chrom\tPos\tId\n";
        List<String> v = CaseLint.check(java.util.Arrays.asList(empty, headerOnly));
        Assert.assertEquals(v.toString(), 1, v.size());
        Assert.assertTrue(v.get(0), v.get(0).contains("fn.b.no_header"));
    }

    @Test
    public void specCaseWithoutCitationIsAViolation() {
        CompatCase x = c("cmd.a.nocite", "norrows 1");
        x.cites.clear();

        List<String> v = CaseLint.check(Collections.singletonList(x));
        Assert.assertEquals(v.toString(), 1, v.size());
        Assert.assertTrue(v.get(0), v.get(0).contains("citation"));
    }

    @Test
    public void baselineCaseWithInlineExpectedIsAViolation() {
        CompatCase x = c("cmd.a.baseline", "norrows 1");
        x.tier = "baseline";
        x.source = null;
        x.cites.clear();
        x.expected = "h\n";

        List<String> v = CaseLint.check(Collections.singletonList(x));
        Assert.assertEquals(v.toString(), 1, v.size());
        Assert.assertTrue(v.get(0), v.get(0).contains("inline expected"));
    }

    @Test
    public void exactSpecCaseWithoutExpectedIsAViolation() {
        CompatCase x = c("cmd.a.noexpected", "norrows 1");
        x.expected = null;
        CompatCase rows = c("cmd.a.rows", "norrows 1 | calc X 2");

        List<String> v = CaseLint.check(java.util.Arrays.asList(x, rows));
        Assert.assertEquals(v.toString(), 1, v.size());
        Assert.assertTrue(v.get(0), v.get(0).contains("no expected output"));
    }
}
