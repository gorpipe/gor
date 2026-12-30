package org.gorpipe.gornew;

import org.gorpipe.gornew.adapters.RangeBoundedDataSource;
import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.Partition;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gor.binsearch.GorIndexType;
import org.gorpipe.gor.binsearch.GorZipLexOutputStream;
import org.gorpipe.gornew.arrow.ArrowFileDataSource;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.planner.QueryPlanner;
import org.gorpipe.gornew.sources.GorFileDataSource;
import org.gorpipe.gornew.sources.GorzNativeDataSource;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;

/**
 * Restricting a source to a range leaves the source itself alone.
 *
 * A source describes a file, and the same file opened twice in a script is one object. Asking it
 * for a range used to set that range <em>on</em> it, so a second lookup narrowed the first — a
 * query for chr2 would quietly make an already-built chr1 scan read chr2 as well. Each range now
 * gets a view, and the tests below hold two of them over one source at once.
 */
public class SourceRangeViewTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void twoRangesOverOnePlainFileStayApart() throws Exception {
        DataSource source = new GorFileDataSource(writeGor());
        assertRangesAreIndependent(source);
    }

    @Test
    public void twoRangesOverOneGorzFileStayApart() throws Exception {
        Path gorz = tmp.getRoot().toPath().resolve("in.gorz");
        try (GorZipLexOutputStream w = new GorZipLexOutputStream(
                gorz.toString(), false, false, false, false, GorIndexType.NONE)) {
            w.setHeader("Chrom\tPos");
            for (String row : ROWS) w.write(row);
        }
        assertRangesAreIndependent(new GorzNativeDataSource(gorz));
    }

    @Test
    public void twoRangesOverOneArrowFileStayApart() throws Exception {
        Path root = tmp.getRoot().toPath();
        writeGor();
        Path arrow = root.resolve("out.arrow");
        try (SimpleContext ctx = new SimpleContext(root, 1, "range-view")) {
            var logical = new QueryParser(ctx).parse("gor in.gor | write out.arrow");
            PhysicalPlan physical = new QueryPlanner().plan(Optimizer.defaults().optimize(logical));
            try (CloseableBatchIterator it = physical.execute(ctx)) {
                while (it.hasNext()) it.next().close();
            }
        }
        assertRangesAreIndependent(new ArrowFileDataSource(arrow));
    }

    /**
     * Builds a view for chr1, then one for chr2, and only then reads the first — the order that
     * catches a range that was set on the source rather than on the view.
     */
    private static void assertRangesAreIndependent(DataSource source) {
        DataSource chr1 = new RangeBoundedDataSource(source, "chr1", 0, 1_000_000);
        DataSource chr2 = new RangeBoundedDataSource(source, "chr2", 0, 1_000_000);

        assertEquals(List.of("chr1\t100", "chr1\t200"), read(chr1));
        assertEquals(List.of("chr2\t100", "chr2\t200"), read(chr2));
        // And again, to show reading one did not consume or narrow the other.
        assertEquals(List.of("chr1\t100", "chr1\t200"), read(chr1));
    }

    private static final List<String> ROWS = List.of(
            "chr1\t100", "chr1\t200", "chr2\t100", "chr2\t200", "chr3\t100", "chr3\t200");

    private Path writeGor() throws IOException {
        Path file = tmp.getRoot().toPath().resolve("in.gor");
        Files.writeString(file, "#Chrom\tPos\n" + String.join("\n", ROWS) + "\n");
        return file;
    }

    private static List<String> read(DataSource source) {
        List<String> out = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        for (Partition p : source.partitions()) {
            try (CloseableBatchIterator it = p.scan(List.of())) {
                while (it.hasNext()) {
                    try (RecordBatch b = it.next()) {
                        for (int r = 0; r < b.rowCount(); r++) {
                            sb.setLength(0);
                            sb.append(b.column(0).getString(r)).append('\t');
                            b.column(1).appendTo(sb, r);
                            out.add(sb.toString());
                        }
                    }
                }
            }
        }
        return out;
    }
}
