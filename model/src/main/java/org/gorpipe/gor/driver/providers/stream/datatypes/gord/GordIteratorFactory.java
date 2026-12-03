package org.gorpipe.gor.driver.providers.stream.datatypes.gord;

import com.google.auto.service.AutoService;
import org.gorpipe.exceptions.GorResourceException;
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

    @Override
    public StreamSourceFile resolveFile(StreamSource source) {
        return new StreamSourceFile(source);
    }
}
