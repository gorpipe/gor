package org.gorpipe.gor.driver.providers.stream.datatypes.nord;

import gorsat.process.NordIterator;
import gorsat.process.NordSource;
import org.gorpipe.gor.table.view.TableView;
import org.gorpipe.exceptions.GorResourceException;
import org.gorpipe.gor.driver.meta.DataType;
import org.gorpipe.gor.driver.meta.DictionaryOptions;
import org.gorpipe.gor.driver.meta.DictionarySourceReference;
import org.gorpipe.gor.driver.meta.SourceReference;
import org.gorpipe.gor.driver.providers.stream.FileMetaIterator;
import org.gorpipe.gor.driver.providers.stream.StreamSourceFile;
import org.gorpipe.gor.driver.providers.stream.StreamSourceIteratorFactory;
import org.gorpipe.gor.driver.providers.stream.sources.StreamSource;
import org.gorpipe.gor.model.FileReader;
import org.gorpipe.gor.model.GenomicIterator;
import org.gorpipe.gor.model.GenomicIteratorBase;

import java.io.IOException;

/**
 * .nord dictionaries as a data type of the driver framework.  Registered in META-INF/services (gortools has no
 * annotation processor): the reader, {@link NordIterator}, reads the entries with nor input sources from gortools.
 *
 * <p>The iterator is returned before {@code init}: the caller initializes it with the query session, as it does for
 * any other source.
 */
public class NordIteratorFactory implements StreamSourceIteratorFactory {

    @Override
    public DataType[] getSupportedDataTypes() {
        return new DataType[]{DataType.NORD};
    }

    @Override
    public GenomicIterator createIterator(StreamSourceFile file) {
        SourceReference reference = file.getFileSource().getSourceReference();
        DictionarySourceReference dictionary = DictionarySourceReference.find(reference);
        if (dictionary == null) {
            // As for .gord: without the query the entries are not opened (FileReader.readHeaderLine falls back to the
            // raw first line).
            throw new GorResourceException("A dictionary is read through a query, not on its own: " + reference.getUrl(),
                    reference.getUrl());
        }
        if (dictionary.getSession() == null) {
            // NordIterator.init reads the entries with the session's file reader.
            throw new GorResourceException("A .nord dictionary is read in a query session: " + reference.getUrl(),
                    reference.getUrl());
        }
        DictionaryOptions options = dictionary.getOptions();
        String[] tags = tags(options);
        // The reload time includes building the table (link resolution, header read).
        long loadStart = System.nanoTime();
        // A table provider's selection if one serves the table, the table file otherwise.
        TableView source = NordSource.open(dictionary.getUrl(), dictionary.getSession().getProjectContext().getFileReader(),
                tags, options.silentTagFilter(), dictionary.getSession().getRequestId());
        return new NordIterator(source, tags, options.sourceColumnName() != null ? options.sourceColumnName() : "",
                options.silentTagFilter(), options.readEntryHeaders(), true).loadStartedAt(loadStart);
    }

    private static String[] tags(DictionaryOptions options) {
        return options.tags() != null ? options.tags().toArray(String[]::new) : null;
    }

    /**
     * The .nord file exists, or (as for a .gord) a table provider serves the table in a query, asked as the read asks
     * (the read reuses the answer).
     */
    @Override
    public boolean exists(StreamSource source) throws IOException {
        if (source.exists()) {
            return true;
        }
        DictionarySourceReference dictionary = DictionarySourceReference.find(source.getSourceReference());
        if (dictionary == null || dictionary.getSession() == null) {
            return false;
        }
        DictionaryOptions options = dictionary.getOptions();
        return NordSource.isServedByProvider(dictionary.getUrl(), dictionary.getSession().getProjectContext().getFileReader(),
                tags(options), options.silentTagFilter(), dictionary.getSession().getRequestId());
    }

    @Override
    public GenomicIteratorBase createMetaIterator(StreamSourceFile file, FileReader reader) throws IOException {
        // Same as before .nord had a factory: the file's own metadata, for local files only.
        FileMetaIterator it = new FileMetaIterator();
        if ("FILE".equals(file.getFileSource().getSourceType().getName())) {
            it.initMeta(file);
        }
        return it;
    }

    @Override
    public StreamSourceFile resolveFile(StreamSource source) {
        return new StreamSourceFile(source);
    }
}
