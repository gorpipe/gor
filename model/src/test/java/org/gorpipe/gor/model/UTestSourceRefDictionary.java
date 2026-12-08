package org.gorpipe.gor.model;

import org.gorpipe.exceptions.GorResourceException;
import org.gorpipe.gor.driver.meta.DictionaryOptions;
import org.gorpipe.gor.driver.meta.DictionarySourceReference;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * ENGKNOW-4385: a source with a driver reference factory (e.g. a dictionary with its read options) is read by the
 * driver framework, never as rows of its own lines.
 */
public class UTestSourceRefDictionary {

    private static final SourceRef.ReferenceFactory DICTIONARY = (file, securityContext, root, queryTime, lookup, session) ->
            new DictionarySourceReference(file, securityContext, root, queryTime, lookup, DictionaryOptions.DEFAULT, session);

    @Rule
    public TemporaryFolder workDir = new TemporaryFolder();
    private Path root;

    @Before
    public void setUp() throws IOException {
        root = workDir.getRoot().toPath();
        Files.writeString(root.resolve("a.gor"), "Chrom\tPos\tval\nchr1\t1\ta\n");
        Files.writeString(root.resolve("b.gor"), "Chrom\tPos\tval\nchr1\t2\tb\n");
        Files.writeString(root.resolve("t.gord"), "## SOURCE_COLUMN=PN\na.gor\tA\nb.gor\tB\n");
    }

    private GenomicIterator iterate(boolean driverEnabled) throws IOException {
        return SourceRef.iterateFile(root.resolve("t.gord").toString(), null, null, null, root.toString(),
                new DefaultChromoLookup(), null, DICTIONARY, driverEnabled);
    }

    @Test
    public void dictionaryIsReadByTheDriver() throws IOException {
        try (GenomicIterator it = iterate(true)) {
            List<String> rows = new ArrayList<>();
            it.forEachRemaining(r -> rows.add(r.toString()));
            Assert.assertEquals("Chrom\tPos\tval\tPN", it.getHeader());
            Assert.assertEquals(List.of("chr1\t1\ta\tA", "chr1\t2\tb\tB"), rows);
        }
    }

    @Test
    public void dictionaryWithDriverOffFails() {
        var e = Assert.assertThrows(GorResourceException.class, () -> iterate(false));
        Assert.assertTrue(e.getMessage(), e.getMessage().contains("driver framework"));
    }
}
