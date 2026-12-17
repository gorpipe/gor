package org.gorpipe.gornew;

import org.gorpipe.gornew.adapters.GordDictionaryDataSource;
import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.RecordBatch;
import org.junit.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class PartgorTest {

    @Test
    public void readsGordDictionaryAcrossFiles() throws IOException {
        Path tmpDir = Files.createTempDirectory("gornew-gord-");
        try {
            Path f1 = tmpDir.resolve("a.gor");
            Path f2 = tmpDir.resolve("b.gor");
            Files.writeString(f1, "#Chrom\tPos\tVal\nchr1\t100\ta\nchr1\t200\tb\n");
            Files.writeString(f2, "#Chrom\tPos\tVal\nchr2\t50\tc\nchr2\t150\td\n");
            Path gord = tmpDir.resolve("dict.gord");
            Files.writeString(gord,
                    "a.gor\ttag1\n" +
                            "b.gor\ttag2\n");

            GordDictionaryDataSource src = new GordDictionaryDataSource(gord);
            assertEquals(2, src.partitions().size());
            assertEquals(3, src.schema().size());

            List<String> rows = new ArrayList<>();
            for (var p : src.partitions()) {
                try (CloseableBatchIterator it = p.scan(List.of())) {
                    while (it.hasNext()) {
                        RecordBatch b = it.next();
                        for (int r = 0; r < b.rowCount(); r++) {
                            StringBuilder sb = new StringBuilder();
                            for (int c = 0; c < b.schema().size(); c++) {
                                if (c > 0) sb.append('\t');
                                if (!b.column(c).isNull(r)) sb.append(b.column(c).getString(r));
                            }
                            rows.add(sb.toString());
                        }
                    }
                }
            }
            assertEquals(4, rows.size());
            assertTrue(rows.contains("chr1\t100\ta"));
            assertTrue(rows.contains("chr2\t150\td"));
        } finally {
            // Best-effort cleanup
            Files.walk(tmpDir).map(Path::toFile).forEach(java.io.File::delete);
        }
    }
}
