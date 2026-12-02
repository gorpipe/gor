package org.gorpipe.gornew.api;

import java.util.List;

public interface DataSource {
    Schema schema();

    List<Partition> partitions();

    default int preferredBatchSize() {
        return 1024;
    }

    /**
     * Whether the schema's types are the source's own, rather than defaults.
     *
     * An Arrow file states its types, and so does a text file with a {@code ##types} line. A plain
     * text file or a GORZ states nothing: its columns are text because nothing said otherwise, and
     * a column of numbers there still reads as STRING. Something that needs to know what a column
     * really holds — an old command, which would infer the types from the data — can trust a
     * declared type and has to find out an undeclared one.
     */
    default boolean declaresTypes() {
        return false;
    }
}
