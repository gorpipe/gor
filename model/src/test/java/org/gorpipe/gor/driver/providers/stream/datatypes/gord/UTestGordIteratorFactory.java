package org.gorpipe.gor.driver.providers.stream.datatypes.gord;

import org.gorpipe.gor.driver.GorDriverFactory;
import org.gorpipe.gor.driver.linkfile.LinkFile;
import org.gorpipe.exceptions.GorResourceException;
import org.gorpipe.gor.driver.meta.DictionarySourceReference;
import org.gorpipe.gor.driver.meta.SourceReference;
import org.gorpipe.gor.driver.meta.DictionaryOptions;
import org.gorpipe.gor.driver.providers.stream.sources.file.FileSource;
import org.gorpipe.gor.model.DriverBackedFileReader;
import org.gorpipe.gor.model.GenomicIterator;
import org.gorpipe.gor.table.dictionary.gor.GorDictionaryTable;
import org.gorpipe.gor.table.util.PathUtils;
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
 * ENGKNOW-4385: .gord is a data type of the driver framework.
 */
public class UTestGordIteratorFactory {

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

    @Test
    public void driverReadsDictionary() throws IOException {
        List<String> rows = new ArrayList<>();
        var reference = new DictionarySourceReference(root.resolve("t.gord").toString(), null, null, Long.MAX_VALUE,
                null, DictionaryOptions.DEFAULT, null);
        try (GenomicIterator it = GorDriverFactory.fromConfig().createIterator(reference)) {
            Assert.assertEquals("Chrom\tPos\tval\tPN", it.getHeader());
            while (it.hasNext()) rows.add(it.next().toString());
        }
        Assert.assertEquals(List.of("chr1\t1\ta\tA", "chr1\t2\tb\tB"), rows);
    }

    @Test
    public void dictionaryWithoutQueryIsRefused() {
        // FileReader.readHeaderLine falls back to the dictionary's raw first line, as before .gord had a factory.
        Assert.assertThrows(GorResourceException.class,
                () -> GorDriverFactory.fromConfig().createIterator(new SourceReference(root.resolve("t.gord").toString())));
    }

    @Test
    public void contentRootOfPlainDictionaryIsItsFolder() {
        GorDictionaryTable table = new GorDictionaryTable(root.resolve("t.gord").toString());
        Assert.assertEquals(table.getRootPath(), table.getContentRootPath());
    }

    @Test
    public void contentRootOfLinkedDictionaryIsTheLinkedFilesFolder() throws IOException {
        Path folder = root.resolve("sub.gord");
        Files.createDirectories(folder.resolve("v1"));
        Files.writeString(folder.resolve("v1").resolve("thedict.gord"), "../../a.gor\tA\n");
        var reader = new DriverBackedFileReader("");
        LinkFile.createV1(new FileSource(folder.resolve("thedict.gord.link").toString()), "")
                .appendEntry("v1/thedict.gord", "", null, reader)
                .save(reader);

        GorDictionaryTable table = new GorDictionaryTable(folder.toString());
        Assert.assertEquals(PathUtils.normalize(folder.resolve("v1").toString()),
                PathUtils.normalize(PathUtils.stripTrailingSlash(table.getContentRootPath())));
    }
}
