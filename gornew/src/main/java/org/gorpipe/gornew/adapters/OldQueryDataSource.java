package org.gorpipe.gornew.adapters;

import org.gorpipe.gor.model.GenomicIterator;
import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.Partition;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.api.SupportsRangePushdown;

import java.util.List;
import java.util.function.Supplier;

/**
 * A source old gorpipe reads, such as {@code gor -s Src x.gord}, opened afresh for every scan.
 *
 * An old iterator can be read once, but a source is scanned more than once — its types are
 * inferred from a first look at its rows — so each scan, and each range, gets an iterator of its
 * own. The one opened to learn the header serves the first scan.
 *
 * Old gorpipe's NOR rows lead with ChromNOR and PosNOR, which gornew's NOR rows do not have; a
 * NOR source leaves them out.
 */
public final class OldQueryDataSource implements DataSource, SupportsRangePushdown {

    private final String query;
    private final Supplier<GenomicIterator> open;
    private final Schema schema;
    private OldGenomicIteratorDataSource first;

    public OldQueryDataSource(String query, Supplier<GenomicIterator> open, boolean nor) {
        this.query = query;
        this.open = open;
        this.first = new OldGenomicIteratorDataSource(query, open.get());
        Schema all = first.schema();
        this.schema = nor ? new Schema(all.fields().subList(2, all.size()), false) : all;
    }

    /** The columns a scan asks for: all of this source's when it names none. */
    private List<String> columns(List<String> projection) {
        if (!projection.isEmpty()) return projection;
        List<String> all = new java.util.ArrayList<>(schema.size());
        for (int i = 0; i < schema.size(); i++) all.add(schema.field(i).name());
        return all;
    }

    private synchronized OldGenomicIteratorDataSource fresh() {
        if (first != null) {
            OldGenomicIteratorDataSource f = first;
            first = null;
            return f;
        }
        return new OldGenomicIteratorDataSource(query, open.get());
    }

    @Override
    public Schema schema() {
        return schema;
    }

    @Override
    public List<Partition> partitions() {
        return List.of(new Partition() {
            @Override
            public Schema schema() {
                return schema;
            }

            @Override
            public CloseableBatchIterator scan(List<String> projection) {
                return fresh().partitions().get(0).scan(columns(projection));
            }

            @Override
            public CloseableBatchIterator scan(List<String> projection, RowModel model) {
                return fresh().partitions().get(0).scan(columns(projection), model);
            }

            @Override
            public CloseableBatchIterator scan(List<String> projection, RowModel model, int batchRows) {
                return fresh().partitions().get(0).scan(columns(projection), model, batchRows);
            }
        });
    }

    @Override
    public DataSource withRange(String chrom, int start, int stop) {
        return fresh().withRange(chrom, start, stop);
    }
}
