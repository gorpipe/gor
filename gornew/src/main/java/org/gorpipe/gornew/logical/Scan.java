package org.gorpipe.gornew.logical;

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
}
