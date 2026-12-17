package org.gorpipe.gornew.adapters;

import org.gorpipe.gor.driver.PluggableGorDriver;
import org.gorpipe.gor.driver.meta.SourceReference;
import org.gorpipe.gor.model.GenomicIterator;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.Partition;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.sources.GorzFileDataSource;
import org.gorpipe.gornew.sources.StandardChromosomes;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * DataSource that exposes one Partition per chromosome. Each partition opens a fresh
 * GenomicIterator, seeks to (chr, 0), and reads rows until the chromosome changes.
 *
 * When the path is a local .gorz file with a companion .gorz.gori index, delegates to the native
 * GorzFileDataSource which uses BGZF virtual-file-pointer seeks instead of PluggableGorDriver.
 */
public final class PartitionedGenomicDataSource implements DataSource {
    private final String path;
    private final List<String> chromosomes;
    private final Schema schema;
    private final GorzFileDataSource nativeGorz;
    /**
     * The file as gornew reads it itself, when it can and can read one chromosome of it: each
     * partition is then that chromosome of this source, not old gorpipe's iterator. Null otherwise.
     */
    private final DataSource nativeRanged;

    public PartitionedGenomicDataSource(String path) {
        this(path, StandardChromosomes.HUMAN);
    }

    /**
     * Partitioned by chromosome over {@code own}, the file as gornew reads it, which has to be able
     * to read one chromosome of it ({@link org.gorpipe.gornew.api.SupportsRangePushdown}). A
     * partition then reads its chromosome natively, rather than through old gorpipe's iterator,
     * which made a row object and a String per cell for every row it read.
     */
    public PartitionedGenomicDataSource(String path, DataSource own) {
        if (!(own instanceof org.gorpipe.gornew.api.SupportsRangePushdown)) {
            throw new IllegalArgumentException(path + " cannot be read one chromosome at a time");
        }
        this.path = path;
        this.chromosomes = StandardChromosomes.HUMAN;
        this.nativeGorz = null;
        this.nativeRanged = own;
        this.schema = own.schema();
    }

    public PartitionedGenomicDataSource(String path, List<String> chromosomes) {
        this.path = path;
        this.chromosomes = List.copyOf(chromosomes);
        this.nativeRanged = null;
        GorzFileDataSource native_ = tryNativeGorz(path);
        if (native_ != null) {
            this.nativeGorz = native_;
            this.schema = native_.schema();
        } else {
            this.nativeGorz = null;
            this.schema = probeSchema(path);
        }
    }

    /**
     * Returns a GorzFileDataSource for the path if it is a local .gorz file with a companion .gori
     * index. Returns null otherwise.
     */
    private static GorzFileDataSource tryNativeGorz(String path) {
        if (path.contains("://")) return null;
        Path p = Paths.get(path);
        if (!path.toLowerCase().endsWith(".gorz")) return null;
        if (!Files.isRegularFile(p)) return null;
        Path gori = p.resolveSibling(p.getFileName() + ".gori");
        if (!Files.exists(gori)) return null;
        // Verify BGZF magic bytes (gzip with FEXTRA flag set, subfield ID BC)
        try (InputStream in = Files.newInputStream(p)) {
            byte[] magic = in.readNBytes(4);
            if (magic.length < 4) return null;
            if (!((magic[0] & 0xff) == 0x1f && (magic[1] & 0xff) == 0x8b
                    && (magic[2] & 0xff) == 0x08 && (magic[3] & 0xff) == 0x04)) return null;
        } catch (IOException e) {
            return null;
        }
        return new GorzFileDataSource(p);
    }

    private static Schema probeSchema(String path) {
        try (GenomicIterator it = PluggableGorDriver.instance().createIterator(new SourceReference(path))) {
            if (it == null) throw new IllegalArgumentException("No driver for source: " + path);
            OldGenomicIteratorDataSource probe = new OldGenomicIteratorDataSource(path, it);
            return probe.schema();
        } catch (IOException e) {
            throw new RuntimeException("Failed to probe " + path, e);
        }
    }

    @Override
    public Schema schema() {
        return schema;
    }

    @Override
    public boolean declaresTypes() {
        return nativeRanged != null && nativeRanged.declaresTypes();
    }

    @Override
    public List<Partition> partitions() {
        if (nativeGorz != null) {
            return nativeGorz.partitions();
        }
        List<Partition> out = new ArrayList<>(chromosomes.size());
        for (String chr : chromosomes) out.add(new ChromPartition(chr));
        return out;
    }

    private final class ChromPartition implements Partition {
        private final String chr;

        ChromPartition(String chr) {
            this.chr = chr;
        }

        @Override
        public String chromosome() {
            return chr;
        }

        @Override
        public Schema schema() {
            return schema;
        }

        @Override
        public org.gorpipe.gornew.api.CloseableBatchIterator scan(List<String> projection) {
            return scan(projection, org.gorpipe.gornew.api.RowModels.defaultModel());
        }

        @Override
        public org.gorpipe.gornew.api.CloseableBatchIterator scan(
                List<String> projection, org.gorpipe.gornew.api.RowModel model) {
            return scan(projection, model, org.gorpipe.gornew.api.Batches.rows());
        }

        @Override
        public org.gorpipe.gornew.api.CloseableBatchIterator scan(
                List<String> projection, org.gorpipe.gornew.api.RowModel model, int batchRows) {
            if (nativeRanged != null) {
                // The range is pushed down as far as the format allows and the rows outside it are
                // filtered: an Arrow file hands over the batches the chromosome is in, whole.
                DataSource chrom = new RangeBoundedDataSource(nativeRanged, chr, 0, Integer.MAX_VALUE);
                List<Partition> parts = chrom.partitions();
                if (parts.size() != 1) {
                    throw new IllegalStateException(path + " read for " + chr + " in " + parts.size() + " parts");
                }
                return parts.get(0).scan(projection, model, batchRows);
            }
            GenomicIterator raw;
            try {
                raw = PluggableGorDriver.instance().createIterator(new SourceReference(path));
            } catch (IOException e) {
                throw new RuntimeException("Failed to open " + path + " for partition " + chr, e);
            }
            if (raw == null) throw new RuntimeException("No driver for " + path);
            if (!raw.seek(chr, 0)) {
                raw.close();
                return empty();
            }
            GenomicIterator bounded = new ChromBoundedIterator(raw, chr);
            OldGenomicIteratorDataSource ds = new OldGenomicIteratorDataSource(path + "#" + chr, bounded);
            return ds.partitions().get(0).scan(projection, model, batchRows);
        }

        private org.gorpipe.gornew.api.CloseableBatchIterator empty() {
            return new org.gorpipe.gornew.api.CloseableBatchIterator() {
                public boolean hasNext() { return false; }
                public org.gorpipe.gornew.api.RecordBatch next() { throw new java.util.NoSuchElementException(); }
                public void close() {}
            };
        }
    }
}
