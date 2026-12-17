package org.gorpipe.gornew;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.planner.QueryPlanner;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * A plan over a file can be read from a position on, as VARJOIN reads its right side at each
 * chromosome; the rows from there on are all there, though a source may begin a little before.
 */
public class ExecuteFromTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void aFileIsReadFromAPositionOnAndAQueryIsNot() throws Exception {
        Path root = tmp.newFolder().toPath();
        StringBuilder sb = new StringBuilder("#Chrom\tPos\tX\n");
        for (String chr : List.of("chr1", "chr2", "chr3")) {
            for (int p = 1; p <= 500; p++) sb.append(chr).append('\t').append(p).append("\tv").append(p).append('\n');
        }
        Files.writeString(root.resolve("x.gor"), sb.toString());
        try (SimpleContext ctx = new SimpleContext(root, 1, "t")) {
            PhysicalPlan scan = plan(ctx, "gor x.gor | select Chrom,Pos");
            List<String> rows = rows(scan.executeFrom(ctx, "chr2", 101));
            List<String> fromThere = new ArrayList<>();
            for (String r : rows) {
                String[] c = r.split("\t");
                if (c[0].equals("chr2") && Integer.parseInt(c[1]) >= 101) fromThere.add(r);
                else assertTrue(r, c[0].equals("chr2") ? Integer.parseInt(c[1]) < 101 : c[0].compareTo("chr2") > 0);
            }
            assertEquals(400, fromThere.size());
            assertEquals("chr2\t101", fromThere.get(0));
            assertNull(plan(ctx, "gor x.gor | where Pos > 3").executeFrom(ctx, "chr2", 101));
        }
    }

    private static PhysicalPlan plan(SimpleContext ctx, String q) {
        return new QueryPlanner().plan(Optimizer.defaults().optimize(new QueryParser(ctx).parse(q)));
    }

    private static List<String> rows(CloseableBatchIterator it) {
        List<String> out = new ArrayList<>();
        try (it) {
            while (it.hasNext()) {
                try (RecordBatch b = it.next()) {
                    for (int r = 0; r < b.rowCount(); r++) {
                        out.add(b.column(0).getString(r) + "\t" + b.column(1).getString(r));
                    }
                }
            }
        }
        return out;
    }
}
