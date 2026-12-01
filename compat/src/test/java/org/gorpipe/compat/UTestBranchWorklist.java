package org.gorpipe.compat;

import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

public class UTestBranchWorklist {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final String REPORT = ""
            + "<?xml version=\"1.0\" encoding=\"UTF-8\"?><report name=\"r\">"
            + "<package name=\"gorsat/Analysis\">"
            + "<sourcefile name=\"JoinAnalysis.scala\">"
            + "<line nr=\"10\" mi=\"0\" ci=\"3\" mb=\"2\" cb=\"2\"/>"
            + "<line nr=\"11\" mi=\"0\" ci=\"3\" mb=\"1\" cb=\"1\"/>"
            + "<line nr=\"20\" mi=\"2\" ci=\"0\" mb=\"0\" cb=\"0\"/>"
            + "<counter type=\"BRANCH\" missed=\"3\" covered=\"3\"/></sourcefile>"
            + "<sourcefile name=\"TopAnalysis.scala\">"
            + "<line nr=\"5\" mi=\"0\" ci=\"1\" mb=\"1\" cb=\"1\"/>"
            + "<counter type=\"BRANCH\" missed=\"1\" covered=\"1\"/></sourcefile>"
            + "<counter type=\"BRANCH\" missed=\"4\" covered=\"4\"/></package>"
            + "<package name=\"gorsat/parser\">"
            + "<sourcefile name=\"FunctionSignature.scala\">"
            + "<line nr=\"1\" mi=\"0\" ci=\"1\" mb=\"500\" cb=\"1\"/>"
            + "<counter type=\"BRANCH\" missed=\"500\" covered=\"1\"/></sourcefile>"
            + "<counter type=\"BRANCH\" missed=\"500\" covered=\"1\"/></package>"
            + "<package name=\"org/gorpipe/gor/manager\">"
            + "<sourcefile name=\"TableManager.java\">"
            + "<line nr=\"1\" mi=\"1\" ci=\"0\" mb=\"90\" cb=\"0\"/>"
            + "<counter type=\"BRANCH\" missed=\"90\" covered=\"0\"/></sourcefile>"
            + "<counter type=\"BRANCH\" missed=\"90\" covered=\"0\"/></package>"
            + "</report>";

    private Path report() throws Exception {
        Path p = tmp.getRoot().toPath().resolve("coverage.xml");
        Files.writeString(p, REPORT);
        return p;
    }

    @Test
    public void ranksInScopeFilesByMissedBranchesWithTheirLines() throws Exception {
        List<BranchWorklist.Entry> entries = BranchWorklist.read(report());
        Assert.assertEquals(2, entries.size());
        BranchWorklist.Entry first = entries.get(0);
        Assert.assertEquals("gorsat/Analysis/JoinAnalysis.scala", first.file);
        Assert.assertEquals(3, first.missedBranches);
        Assert.assertEquals(6, first.totalBranches);
        Assert.assertEquals(List.of(10, 11), first.linesWithMissedBranches);
    }

    @Test
    public void leavesOutGeneratedCodeAndSurfaceOutOfScope() throws Exception {
        // FunctionSignature is generated overload dispatch, and the table manager
        // is not query behaviour: neither belongs on the worklist, however many
        // branches they miss.
        List<BranchWorklist.Entry> entries = BranchWorklist.read(report());
        Assert.assertTrue(entries.stream().noneMatch(e -> e.file.contains("FunctionSignature")));
        Assert.assertTrue(entries.stream().noneMatch(e -> e.file.contains("TableManager")));
    }

    @Test
    public void dropsTheBranchesScalaGeneratesForACaseClass() throws Exception {
        // A case class declaration carries the compiler's equals/hashCode/copy
        // branches: GrannoAnalysis showed 695 of its 698 missed branches on 11
        // such lines. No query reaches them, so they are not work to do.
        Path src = tmp.newFolder("src").toPath();
        Path dir = Files.createDirectories(src.resolve("gorsat/Analysis"));
        StringBuilder text = new StringBuilder();
        for (int i = 1; i <= 25; i++) {
            text.append(i == 10 ? "  case class Aggregate(binSize: Int) {\n"
                    : i == 11 ? "    if (x > 0) a else b\n" : "  // line\n");
        }
        Files.writeString(dir.resolve("JoinAnalysis.scala"), text.toString());

        List<BranchWorklist.Entry> entries = BranchWorklist.read(report(), List.of(src));
        BranchWorklist.Entry join = entries.stream()
                .filter(e -> e.file.endsWith("JoinAnalysis.scala")).findFirst().orElseThrow();
        Assert.assertEquals(1, join.missedBranches);
        Assert.assertEquals(2, join.totalBranches);
        Assert.assertEquals(List.of(11), join.linesWithMissedBranches);
    }

    @Test
    public void rendersAnAreaSummaryAndTheRankedFiles() throws Exception {
        String text = BranchWorklist.render(BranchWorklist.read(report()), 10);
        Assert.assertTrue(text, text.contains("gorsat/Analysis"));
        Assert.assertTrue(text, text.contains("JoinAnalysis.scala"));
        Assert.assertTrue(text, text.contains("10-11"));
    }
}
