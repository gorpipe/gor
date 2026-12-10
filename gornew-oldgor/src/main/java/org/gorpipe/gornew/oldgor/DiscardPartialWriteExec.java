package org.gorpipe.gornew.oldgor;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.physical.PhysicalPlan;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Old gorpipe's {@code write <file>}, with what it wrote taken away again when the query does not
 * finish: it writes the file and its {@code .meta} as the rows come, so a query that fails partway
 * — a PGOR partition among them — would leave a file that reads as a whole one. Each of the two
 * that changed while the query ran is deleted, by how it stood before; one the query never got to
 * is left as it was.
 */
final class DiscardPartialWriteExec implements PhysicalPlan {

    private final PhysicalPlan write;
    private final String file;

    DiscardPartialWriteExec(PhysicalPlan write, String file) {
        this.write = write;
        this.file = file;
    }

    /** Whether old gorpipe's WRITE with these arguments writes the one file and its .meta only. */
    static boolean writesOneFile(String[] args) {
        return args.length == 1 && !args[0].startsWith("-") && !args[0].contains("://");
    }

    @Override
    public Schema schema() {
        return write.schema();
    }

    @Override
    public CloseableBatchIterator execute(ExecutionContext ctx) {
        Path target = Paths.get(file);
        if (!target.isAbsolute()) target = ctx.projectRoot().resolve(target);
        List<Path> files = List.of(target, target.resolveSibling(target.getFileName() + ".meta"));
        List<Object> before = new ArrayList<>(files.size());
        for (Path f : files) before.add(state(f));
        Runnable discard = () -> {
            for (int i = 0; i < files.size(); i++) {
                Object now = state(files.get(i));
                if (now != null && !now.equals(before.get(i))) {
                    try {
                        Files.deleteIfExists(files.get(i));
                    } catch (IOException ignored) {
                        // The failure that got us here is the one to report.
                    }
                }
            }
        };
        CloseableBatchIterator inner;
        try {
            inner = write.execute(ctx);
        } catch (RuntimeException | Error e) {
            discard.run();
            throw e;
        }
        return new CloseableBatchIterator() {
            boolean finished;

            @Override
            public boolean hasNext() {
                try {
                    boolean more = inner.hasNext();
                    if (!more) finished = true;
                    return more;
                } catch (RuntimeException | Error e) {
                    discard.run();
                    throw e;
                }
            }

            @Override
            public RecordBatch next() {
                try {
                    return inner.next();
                } catch (RuntimeException | Error e) {
                    discard.run();
                    throw e;
                }
            }

            @Override
            public void close() {
                try {
                    inner.close();
                } finally {
                    if (!finished) discard.run();
                }
            }
        };
    }

    /** How the file stands: when it last changed and how long it is, or null if it is not there. */
    private static Object state(Path f) {
        try {
            if (!Files.isRegularFile(f)) return null;
            FileTime t = Files.getLastModifiedTime(f);
            return List.of(t, Files.size(f));
        } catch (IOException gone) {
            return null;
        }
    }

    @Override
    public List<PhysicalPlan> children() {
        return List.of(write);
    }

    @Override
    public long rowsOut() {
        return write.rowsOut();
    }

    @Override
    public String toString() {
        return "DiscardPartialWriteExec";
    }
}
