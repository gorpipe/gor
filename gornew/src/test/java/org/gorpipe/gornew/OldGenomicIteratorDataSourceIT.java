package org.gorpipe.gornew;

import org.gorpipe.gornew.adapters.OldSessionBridge;
import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.test.IntegrationTests;
import org.junit.Test;
import org.junit.experimental.categories.Category;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

@Category(IntegrationTests.class)
public class OldGenomicIteratorDataSourceIT {

    @Test
    public void readsLocalGorFile() throws IOException {
        Path tmp = Files.createTempFile("gornew-it", ".gor");
        try {
            Files.writeString(tmp, "Chrom\tPos\tRef\tAlt\nchr1\t100\tA\tG\nchr1\t200\tC\tT\nchr2\t50\tT\tC\n");
            try (OldSessionBridge bridge = OldSessionBridge.open(tmp.getParent())) {
                DataSource src = bridge.openDataSource(tmp.toString());
                assertEquals(4, src.schema().size());
                int total = 0;
                try (CloseableBatchIterator it = src.partitions().get(0).scan(List.of())) {
                    while (it.hasNext()) {
                        RecordBatch b = it.next();
                        total += b.rowCount();
                        assertEquals(4, b.schema().size());
                    }
                }
                assertEquals(3, total);
                assertTrue(src.schema().genomicOrdered());
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** A .gorz written by gornew is old-GORZ framed, so gornew reads it back through the adapter. */
    @Test
    public void readsGorzWrittenByGornew() throws IOException {
        Path dir = Files.createTempDirectory("gornew-gorz-it");
        Path src = dir.resolve("in.gor");
        Path gorz = dir.resolve("out.gorz");
        try {
            Files.writeString(src, "#Chrom\tPos\tRef\nchr1\t100\tA\nchr1\t200\tC\nchr2\t50\tT\n");
            try (org.gorpipe.gornew.execution.SimpleContext ctx =
                         new org.gorpipe.gornew.execution.SimpleContext(dir, 1, "gorz-it")) {
                var logical = new org.gorpipe.gornew.parser.QueryParser(ctx)
                        .parse("gor " + src + " | write " + gorz);
                var physical = new org.gorpipe.gornew.planner.QueryPlanner()
                        .plan(org.gorpipe.gornew.optimizer.Optimizer.defaults().optimize(logical));
                try (CloseableBatchIterator it = physical.execute(ctx)) {
                    while (it.hasNext()) it.next();
                }
            }

            try (OldSessionBridge bridge = OldSessionBridge.open(dir)) {
                DataSource back = bridge.openDataSource(gorz.toString());
                assertEquals(3, back.schema().size());
                int total = 0;
                try (CloseableBatchIterator it = back.partitions().get(0).scan(List.of())) {
                    while (it.hasNext()) total += it.next().rowCount();
                }
                assertEquals(3, total);
            }
        } finally {
            Files.deleteIfExists(gorz);
            Files.deleteIfExists(src);
            Files.deleteIfExists(dir);
        }
    }
}
