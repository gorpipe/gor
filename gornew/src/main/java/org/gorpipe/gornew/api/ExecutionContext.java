package org.gorpipe.gornew.api;

import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public interface ExecutionContext extends AutoCloseable {
    Path projectRoot();

    int parallelism();

    String queryId();

    DataSource open(String path);

    /**
     * Security context handed to adapter-routed storage drivers, empty when none. This is the
     * string form the drivers actually read (via the session's FileReader), not a GorAuth — a
     * GorAuth is a server-side factory for auth info and never reaches a SourceReference.
     */
    default String securityContext() {
        return "";
    }

    /**
     * How many rows this query's batches hold. Every reader and operator builds its batches to it
     * when the query runs; the process default is {@link Batches#rows()}.
     */
    default int defaultBatchSize() {
        return Batches.rows();
    }

    /**
     * The length of each chromosome of the reference build the query runs against, by name.
     * GROUP CHROM ends a chromosome's bin there. The default is the generic build old gorpipe
     * uses when a project names none.
     */
    default java.util.Map<String, Integer> chromosomeSizes() {
        return org.gorpipe.gor.reference.ReferenceBuildDefaults.buildSizeGeneric();
    }

    /**
     * Native commands this query runs on old gorpipe instead, through the adapters — to compare
     * the two. See {@link RunAsOld}.
     */
    default java.util.Set<String> asOld() {
        return RunAsOld.processDefault();
    }

    /**
     * Whether adjacent steps that run on old gorpipe run as one old pipeline, rows passing from one
     * to the next as old gorpipe's own, rather than each step taking a batch and giving one back.
     * The process default is the system property {@code gornew.fuseOld}, on unless set to false.
     */
    default boolean fuseOld() {
        return FUSE_OLD_DEFAULT;
    }

    /** The process default for {@link #fuseOld()}. */
    boolean FUSE_OLD_DEFAULT = !"false".equalsIgnoreCase(System.getProperty("gornew.fuseOld"));

    /**
     * The in-memory row model this query runs under. Operators build their output through it, so
     * the same plan can execute over heap column vectors, Arrow, or the old engine's row model.
     */
    default RowModel rowModel() {
        return RowModels.defaultModel();
    }

    default ExecutorService executor() {
        return Executors.newSingleThreadExecutor();
    }

    @Override
    default void close() {}
}
