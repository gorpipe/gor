package org.gorpipe.gornew.api;

import java.util.List;

public interface DataSource {
    Schema schema();

    List<Partition> partitions();

    default int preferredBatchSize() {
        return Batches.rows();
    }

    /**
     * Whether the schema's types are the source's own, rather than defaults.
     *
     * An Arrow file states its types. A plain text file or a GORZ states nothing: its columns are
     * text because nothing said otherwise, and a column of numbers there still reads as STRING. A
     * text file's {@code ##types} line only hints, as it does to old gorpipe, which works the types
     * out from the rows whatever the line says: such a file declares its types only once they have
     * been worked out. Something that needs to know what a column
     * really holds — an old command, which would infer the types from the data — can trust a
     * declared type and has to find out an undeclared one.
     */
    default boolean declaresTypes() {
        return false;
    }

    /**
     * Whether this is a NOR source — {@code nor}, {@code norrows} — so that a query starting from
     * it runs in NOR context, as old gorpipe has it: its result's header starts with {@code #}.
     */
    default boolean norContext() {
        return false;
    }

    /**
     * This source, delivering its columns as the given types — same names, same order — or null if
     * it cannot.
     *
     * For a source whose types have been worked out from its data. A reader that parses text
     * itself can simply read the columns as their real types, which costs nothing; a source that
     * cannot is wrapped instead, its text columns read as numbers on demand.
     */
    default DataSource withTypes(Schema typed) {
        return null;
    }
}
