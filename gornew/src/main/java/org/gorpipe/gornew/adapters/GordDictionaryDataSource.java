package org.gorpipe.gornew.adapters;

import org.gorpipe.gor.driver.PluggableGorDriver;
import org.gorpipe.gor.driver.meta.SourceReference;
import org.gorpipe.gor.model.GenomicIterator;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.Partition;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.sources.GorFileDataSource;
import org.gorpipe.gornew.sources.GorzFileDataSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * DataSource backed by a `.gord` dictionary file. Each non-empty, non-comment line is a partition
 * pointing at one underlying data file (column 0 of the line). The data files can be `.gor`,
 * `.gorz`, or any URL the old SourceProvider SPI supports.
 *
 * Schema is inferred from the first dictionary entry.
 *
 * Used by `partgor`: each partition is one file, run in parallel through the same downstream pipeline.
 */
public final class GordDictionaryDataSource implements DataSource {

    private final List<String> filePaths;
    private final Schema schema;
    private final Path baseDir;

    public GordDictionaryDataSource(Path gordFile) {
        this(gordFile, java.util.Set.of());
    }

    /**
     * @param tagFilter when non-empty, only dictionary entries carrying one of these tags are
     *                  read — old gorpipe's {@code -f} option
     */
    public GordDictionaryDataSource(Path gordFile, java.util.Set<String> tagFilter) {
        this.baseDir = gordFile.getParent() == null ? Paths.get(".") : gordFile.getParent();
        if (tagFilter.isEmpty()) {
            this.filePaths = readDictionary(gordFile);
        } else {
            org.gorpipe.gornew.sources.GordDictionary dict =
                    org.gorpipe.gornew.sources.GordDictionary.load(gordFile);
            List<String> selected = new ArrayList<>();
            for (String file : dict.filesForTags(tagFilter)) {
                Path resolved = Paths.get(file).isAbsolute() ? Paths.get(file) : baseDir.resolve(file);
                selected.add(resolved.toString());
            }
            this.filePaths = selected;
        }
        if (filePaths.isEmpty()) {
            throw new IllegalArgumentException(tagFilter.isEmpty()
                    ? "Empty .gord dictionary: " + gordFile
                    : "No dictionary entries match tags " + tagFilter + " in " + gordFile);
        }
        this.schema = probeSchema(filePaths.get(0));
    }

    private List<String> readDictionary(Path gordFile) {
        try {
            List<String> out = new ArrayList<>();
            for (String line : Files.readAllLines(gordFile, StandardCharsets.UTF_8)) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
                int tab = trimmed.indexOf('\t');
                String filePart = tab < 0 ? trimmed : trimmed.substring(0, tab);
                Path resolved = Paths.get(filePart).isAbsolute() ? Paths.get(filePart) : baseDir.resolve(filePart);
                out.add(resolved.toString());
            }
            return out;
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read .gord dictionary " + gordFile, e);
        }
    }

    private static Schema probeSchema(String filePath) {
        DataSource probe = openSource(filePath);
        return probe.schema();
    }

    private static DataSource openSource(String filePath) {
        String lower = filePath.toLowerCase();
        if (!filePath.contains("://") && (lower.endsWith(".gor") || lower.endsWith(".tsv"))) {
            return new GorFileDataSource(Paths.get(filePath));
        }
        if (!filePath.contains("://") && lower.endsWith(".gorz")) {
            // Try BGZF native; if not, fall through to driver below
            try {
                return new GorzFileDataSource(Paths.get(filePath));
            } catch (Exception ignored) {}
        }
        try {
            GenomicIterator it = PluggableGorDriver.instance().createIterator(new SourceReference(filePath));
            if (it == null) throw new IllegalStateException("No driver for " + filePath);
            return new OldGenomicIteratorDataSource(filePath, it);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to open dict entry " + filePath, e);
        }
    }

    @Override
    public Schema schema() {
        return schema;
    }

    @Override
    public List<Partition> partitions() {
        List<Partition> out = new ArrayList<>(filePaths.size());
        for (String filePath : filePaths) out.add(new EntryPartition(filePath));
        return out;
    }

    private final class EntryPartition implements Partition {
        private final String filePath;

        EntryPartition(String filePath) {
            this.filePath = filePath;
        }

        @Override
        public Schema schema() {
            return schema;
        }

        @Override
        public org.gorpipe.gornew.api.CloseableBatchIterator scan(List<String> projection,
                                                                  org.gorpipe.gornew.api.RowModel model) {
            // A dictionary entry is one logical stream, but its source may partition internally —
            // a local .gorz with a .gori companion yields one partition per chromosome. Read them
            // all, in order, or the entry silently loses every chromosome but the first.
            return scan(projection, model, org.gorpipe.gornew.api.Batches.rows());
        }

        @Override
        public org.gorpipe.gornew.api.CloseableBatchIterator scan(List<String> projection,
                                                                  org.gorpipe.gornew.api.RowModel model,
                                                                  int batchRows) {
            return new ConcatIterator(openSource(filePath).partitions(), projection, model, batchRows);
        }

        @Override
        public org.gorpipe.gornew.api.CloseableBatchIterator scan(List<String> projection) {
            // A dictionary entry is one logical stream, but its source may partition internally —
            // a local .gorz with a .gori companion yields one partition per chromosome. Read them
            // all, in order, or the entry silently loses every chromosome but the first.
            return scan(projection, org.gorpipe.gornew.api.RowModels.defaultModel());
        }
    }

    /** Reads a list of partitions end to end as a single iterator. */
    private static final class ConcatIterator implements org.gorpipe.gornew.api.CloseableBatchIterator {
        private final List<Partition> parts;
        private final List<String> projection;
        private int next;
        private org.gorpipe.gornew.api.CloseableBatchIterator current;
        private boolean closed;

        private final org.gorpipe.gornew.api.RowModel model;
        private final int batchRows;

        ConcatIterator(List<Partition> parts, List<String> projection,
                       org.gorpipe.gornew.api.RowModel model, int batchRows) {
            this.batchRows = batchRows;
            this.parts = parts;
            this.projection = projection;
            this.model = model;
        }

        @Override
        public boolean hasNext() {
            if (closed) return false;
            while (current == null || !current.hasNext()) {
                if (current != null) {
                    current.close();
                    current = null;
                }
                if (next >= parts.size()) return false;
                current = parts.get(next++).scan(projection, model, batchRows);
            }
            return true;
        }

        @Override
        public org.gorpipe.gornew.api.RecordBatch next() {
            if (!hasNext()) throw new java.util.NoSuchElementException();
            return current.next();
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            if (current != null) {
                current.close();
                current = null;
            }
        }
    }
}
