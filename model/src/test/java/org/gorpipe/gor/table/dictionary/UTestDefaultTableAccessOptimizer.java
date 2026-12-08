package org.gorpipe.gor.table.dictionary;

import org.gorpipe.gor.table.dictionary.gor.GorDictionaryTable;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

public class UTestDefaultTableAccessOptimizer {

    @Rule
    public TemporaryFolder workDir = new TemporaryFolder();

    @Test
    public void linesForTheSameFileAreKept() throws IOException {
        // ENGKNOW-4385: one file listed per chromosome, each line with its own range and tags.  Selecting tags from
        // both lines must return both (they were collapsed into one because they have the same key).
        Path dict = workDir.getRoot().toPath().resolve("t.gord");
        Files.writeString(dict, "x.parquet\tdummy\tchr1\t0\tchr1\t1000000000\trs1,rs2\n"
                + "x.parquet\tdummy\tchr2\t0\tchr2\t1000000000\trs3,rs4\n");
        GorDictionaryTable table = new GorDictionaryTable(dict.toString());

        List<? extends DictionaryEntry> lines = table.getOptimizedLines(Set.of("rs2", "rs3"), true, false);
        Assert.assertEquals(2, lines.size());
        Assert.assertEquals(1, table.getOptimizedLines(Set.of("rs1", "rs2"), true, false).size());
    }
}
