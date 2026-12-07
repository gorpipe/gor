package org.gorpipe.gor.table.dictionary;

import org.gorpipe.exceptions.GorSourceChangedException;
import org.gorpipe.gor.driver.providers.stream.sources.file.FileSourceRetryHandler;
import org.gorpipe.gor.driver.providers.stream.sources.wrappers.RetryStreamSourceWrapper;
import org.gorpipe.gor.driver.providers.stream.sources.wrappers.UTestRetrySourceChanged;
import org.gorpipe.gor.driver.providers.stream.sources.wrappers.UTestRetrySourceChanged.StreamSourceWithStale;
import org.gorpipe.gor.model.DriverBackedFileReader;
import org.gorpipe.gor.table.dictionary.gor.GorDictionaryTable;
import org.gorpipe.gor.table.dictionary.gor.GorDictionaryTableMeta;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;

/**
 * ENGKNOW-4312, on the table classes (the read path of gor queries since ENGKNOW-4385): a dictionary replaced while
 * its entries are read is read again from the start, so the query sees exactly the new dictionary, never the old
 * prefix plus the new file from the old offset.
 */
public class UTestDictionaryEntriesSourceChanged {

    @Rule
    public TemporaryFolder workDir = new TemporaryFolder();

    /** Once armed, each entries read goes through the retry wrapper over a source that fails as {@code failOnRead} says. */
    static class StaleReader extends DriverBackedFileReader {
        final AtomicInteger opens = new AtomicInteger();
        final IntFunction<StreamSourceWithStale> source;
        volatile boolean armed;

        StaleReader(IntFunction<StreamSourceWithStale> source) {
            super("");
            this.source = source;
        }

        @Override
        public BufferedReader getReader(String resource) throws IOException {
            if (!armed) {
                return super.getReader(resource);
            }
            var stale = source.apply(opens.incrementAndGet());
            var stream = new RetryStreamSourceWrapper(new FileSourceRetryHandler(10, 1000), stale).openClosable();
            return new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8));
        }
    }

    private static Set<String> tags(int from, int to) {
        var s = new HashSet<String>();
        for (int i = from; i < to; i++) s.add("PN" + i);
        return s;
    }

    private Path dictionary() throws IOException {
        Path p = workDir.getRoot().toPath().resolve("var.gord");
        Files.writeString(p, UTestRetrySourceChanged.lines(0, 2000), StandardCharsets.UTF_8);
        return p;
    }

    @Test
    public void dictionaryReplacedDuringReadIsReadAgain() throws IOException {
        Path p = dictionary();
        // The first read fails on its 2nd read call (the first 8 kb are consumed), after the dictionary is replaced.
        var reader = new StaleReader(open -> new StreamSourceWithStale(p, open == 1 ? 2 : Integer.MAX_VALUE,
                () -> UTestRetrySourceChanged.replace(p, UTestRetrySourceChanged.lines(500, 2000))));
        GorDictionaryTable table = new GorDictionaryTable(p.toString(), reader);
        reader.armed = true;

        Assert.assertEquals(tags(500, 2000), table.getAllActiveTags());
        Assert.assertEquals("the dictionary must be read again from the start", 2, reader.opens.get());
    }

    @Test
    public void headerOfReplacedDictionaryIsReadAgain() throws IOException {
        Path p = workDir.getRoot().toPath().resolve("var.gord");
        Files.writeString(p, "## SOURCE_COLUMN=Old\n" + UTestRetrySourceChanged.lines(0, 2000), StandardCharsets.UTF_8);
        var reader = new StaleReader(open -> new StreamSourceWithStale(p, open == 1 ? 2 : Integer.MAX_VALUE,
                () -> UTestRetrySourceChanged.replace(p, "## SOURCE_COLUMN=New\n" + UTestRetrySourceChanged.lines(500, 2000))));
        GorDictionaryTable table = new GorDictionaryTable(p.toString(), reader);
        String oldId = table.getId();
        reader.armed = true;

        Assert.assertEquals(tags(500, 2000), table.getAllActiveTags());
        Assert.assertEquals("the header must come from the new dictionary", "New",
                table.getProperty(GorDictionaryTableMeta.HEADER_SOURCE_COLUMN_KEY));
        Assert.assertNotEquals("the id must be of the new dictionary", oldId, table.getId());
    }

    @Test
    public void dictionaryReplacedOnEveryReadFails() throws IOException {
        Path p = dictionary();
        // Every read fails after a replace: one restart, then give up.
        var reader = new StaleReader(open -> new StreamSourceWithStale(p, 2,
                () -> UTestRetrySourceChanged.replace(p, UTestRetrySourceChanged.lines(open * 100, 2000))));
        GorDictionaryTable table = new GorDictionaryTable(p.toString(), reader);
        reader.armed = true;

        var e = Assert.assertThrows(GorSourceChangedException.class, table::getAllActiveTags);
        Assert.assertTrue(e.isFullRetry());
        Assert.assertEquals(2, reader.opens.get());
    }
}
