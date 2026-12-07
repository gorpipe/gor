package org.gorpipe.gor.model;

import org.gorpipe.gor.driver.meta.DictionaryOptions;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * ENGKNOW-4385: a .gord source is read as a dictionary (its entries merged), also with the driver framework off.
 */
public class UTestSourceRefDictionary {

    @Rule
    public TemporaryFolder workDir = new TemporaryFolder();

    @Test
    public void dictionaryIsReadAsDictionaryWithDriverOff() throws IOException {
        Path root = workDir.getRoot().toPath();
        Files.writeString(root.resolve("a.gor"), "Chrom\tPos\tval\nchr1\t1\ta\n");
        Files.writeString(root.resolve("b.gor"), "Chrom\tPos\tval\nchr1\t2\tb\n");
        Files.writeString(root.resolve("t.gord"), "## SOURCE_COLUMN=PN\na.gor\tA\nb.gor\tB\n");

        for (boolean driverEnabled : new boolean[]{true, false}) {
            try (GenomicIterator it = SourceRef.iterateFile(root.resolve("t.gord").toString(), null, null, null, root.toString(),
                    new DefaultChromoLookup(), null, DictionaryOptions.DEFAULT, driverEnabled)) {
                List<String> rows = new ArrayList<>();
                it.forEachRemaining(r -> rows.add(r.toString()));
                Assert.assertEquals("driver " + driverEnabled, "Chrom\tPos\tval\tPN", it.getHeader());
                Assert.assertEquals("driver " + driverEnabled, List.of("chr1\t1\ta\tA", "chr1\t2\tb\tB"), rows);
            }
        }
    }
}
