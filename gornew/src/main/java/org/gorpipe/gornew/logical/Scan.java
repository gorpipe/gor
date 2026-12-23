package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.flow.StepFlow;
import org.gorpipe.gornew.flow.OutColumn;
import org.gorpipe.gornew.flow.RowEffect;
import org.gorpipe.gornew.flow.Flows;
import java.util.ArrayList;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.Schema;

import java.util.Collections;
import java.util.List;

public record Scan(String path, DataSource source, List<String> projection, String pushedFilter, Long pushedLimit)
        implements LogicalPlan {

    public Scan(String path, DataSource source) {
        this(path, source, List.of(), null, null);
    }

    public Scan {
        projection = List.copyOf(projection);
    }

    @Override
    public Schema schema() {
        if (projection.isEmpty()) return source.schema();
        Schema s = source.schema();
        int[] cols = new int[projection.size()];
        for (int i = 0; i < cols.length; i++) {
            cols[i] = s.indexOf(projection.get(i));
            if (cols[i] < 0) {
                throw new IllegalArgumentException("Unknown column '" + projection.get(i) + "' in source " + path);
            }
        }
        return s.project(cols);
    }

    @Override
    public List<LogicalPlan> children() {
        return Collections.emptyList();
    }

    public Scan withProjection(List<String> cols) {
        return new Scan(path, source, cols, pushedFilter, pushedLimit);
    }

    public Scan withPushedFilter(String filter) {
        return new Scan(path, source, projection, filter, pushedLimit);
    }

    public Scan withPushedLimit(long limit) {
        return new Scan(path, source, projection, pushedFilter, limit);
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder("Scan(").append(path);
        if (!projection.isEmpty()) sb.append(" projection=").append(projection);
        if (pushedFilter != null) sb.append(" filter=").append(pushedFilter);
        if (pushedLimit != null) sb.append(" limit=").append(pushedLimit);
        return sb.append(')').toString();
    }


    /** GOR, NOR and PGOR: no input, and every column read from the file. */
    @Override
    public StepFlow flow(List<Schema> inputs) {
        List<OutColumn> out = new ArrayList<>();
        for (String name : Flows.names(schema())) out.add(OutColumn.produced(name));
        String desc = path() + (pushedFilter() == null ? "" : "  [filter in source: " + pushedFilter() + "]");
        org.gorpipe.gornew.api.DataSource src = source();
        if (src instanceof org.gorpipe.gornew.sources.InferredTypesDataSource typed) src = typed.inner();
        String command = src instanceof org.gorpipe.gornew.adapters.PartitionedGenomicDataSource ? "pgor"
                : src instanceof org.gorpipe.gornew.sources.NorFileDataSource ? "nor" : "gor";
        return new StepFlow(command, desc, List.of(), out,
                pushedFilter() == null ? RowEffect.READ : RowEffect.FILTERED);
    }
}
