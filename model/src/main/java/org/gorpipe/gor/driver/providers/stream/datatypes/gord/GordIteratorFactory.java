package org.gorpipe.gor.driver.providers.stream.datatypes.gord;

import com.google.auto.service.AutoService;
import org.gorpipe.exceptions.GorResourceException;
import org.gorpipe.gor.driver.DataSource;
import org.gorpipe.gor.driver.GorDriverFactory;
import org.gorpipe.gor.driver.meta.DataType;
import org.gorpipe.gor.driver.meta.DictionarySourceReference;
import org.gorpipe.gor.driver.meta.SourceReference;
import org.gorpipe.gor.driver.providers.stream.FileMetaIterator;
import org.gorpipe.gor.driver.providers.stream.StreamSourceFile;
import org.gorpipe.gor.driver.providers.stream.StreamSourceIteratorFactory;
import org.gorpipe.gor.driver.providers.stream.sources.StreamSource;
import org.gorpipe.gor.model.FileReader;
import org.gorpipe.gor.model.GenomicIterator;
import org.gorpipe.gor.model.GenomicIteratorBase;
import org.gorpipe.gor.model.GorOptions;
import org.gorpipe.gor.table.provider.TableProviders;
import org.gorpipe.gor.table.util.PathUtils;
import org.gorpipe.gor.util.DataUtil;

import java.io.IOException;

/**
 * .gord dictionaries (files, gord folders and versioned gord folders) as a data type of the driver framework.
 */
@AutoService(StreamSourceIteratorFactory.class)
public class GordIteratorFactory implements StreamSourceIteratorFactory {

    @Override
    public DataType[] getSupportedDataTypes() {
        return new DataType[]{DataType.GORD};
    }

    @Override
    public GenomicIterator createIterator(StreamSourceFile file) {
        SourceReference reference = file.getFileSource().getSourceReference();
        DictionarySourceReference dictionary = DictionarySourceReference.find(reference);
        if (dictionary == null) {
            // Without the query (tags, range, project) the entries can not be selected or opened safely.  Callers
            // that only want a header line (FileReader.readHeaderLine) fall back to the raw first line.
            throw new GorResourceException("A dictionary is read through a query, not on its own: " + reference.getUrl(),
                    reference.getUrl());
        }
        // The original path (before links were followed): the table classes resolve links and folders themselves.
        return GordReader.iterator(dictionary);
    }

    @Override
    public GenomicIteratorBase createMetaIterator(StreamSourceFile file, FileReader reader) throws IOException {
        // Same as before .gord had a factory: the file's own metadata, for local files only.
        FileMetaIterator it = new FileMetaIterator();
        if ("FILE".equals(file.getFileSource().getSourceType().getName())) {
            it.initMeta(file);
        }
        return it;
    }

    /**
     * A dictionary is a file, or a folder with the folder dictionary (or its versioned link) in it.  The folder is
     * found by its dictionary: not all sources report folders as existing (object stores only have the keys in it).
     * A table provider may serve a table that has no file: with an active provider, the reader asks it (and falls
     * back to the file, which it checks).  The folder is the resolved source (a link's target), probed through the
     * query's file reader when there is one, so its access rules apply.
     */
    @Override
    public boolean exists(StreamSource source) throws IOException {
        if (source.exists()) {
            return true;
        }
        if (TableProviders.isActive(source.getSourceReference().getUrl())) {
            return true;
        }
        DictionarySourceReference dictionary = DictionarySourceReference.find(source.getSourceReference());
        FileReader reader = dictionary != null && dictionary.getSession() != null
                ? dictionary.getSession().getProjectContext().getFileReader() : null;
        String url = source.getSourceReference().getUrl();
        return childExists(source, reader, PathUtils.resolve(url,
                        DataUtil.toFile(GorOptions.DEFAULT_FOLDER_DICTIONARY_NAME, DataType.GORD_INTERNAL_LINK)))
                || childExists(source, reader, PathUtils.resolve(url, GorOptions.DEFAULT_FOLDER_DICTIONARY_NAME));
    }

    private static boolean childExists(StreamSource parent, FileReader reader, String url) throws IOException {
        SourceReference parentReference = parent.getSourceReference();
        SourceReference childReference = new SourceReference(url, parentReference);
        // Access is checked as for the source itself: a link's target by the link.
        childReference.setCreatedFromLink(parentReference.isCreatedFromLink());
        try (DataSource child = reader != null ? reader.resolveDataSource(childReference)
                : GorDriverFactory.fromConfig().getDataSource(childReference)) {
            return child != null && child.exists();
        }
    }

    @Override
    public StreamSourceFile resolveFile(StreamSource source) {
        return new StreamSourceFile(source);
    }
}
