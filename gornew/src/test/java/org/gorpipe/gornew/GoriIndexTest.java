package org.gorpipe.gornew;

import org.gorpipe.gornew.sources.GoriIndex;
import org.junit.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class GoriIndexTest {

    @Test
    public void loadsGoriV2() throws IOException {
        Path tmp = Files.createTempFile("gornew-gori-", ".gori");
        try {
            Files.writeString(tmp, "## fileformat=GORIv2\n" +
                    "chr1\t100\t100\n" +
                    "chr1\t200\t2100\n" +
                    "chr2\t50\t5000\n" +
                    "chr2\t150\t7000\n");
            GoriIndex idx = GoriIndex.load(tmp);
            assertEquals(4, idx.size());
            assertEquals(List.of("chr1", "chr2"), idx.chromosomes());
            assertEquals(100L, idx.firstVfpFor("chr1"));
            assertEquals(5000L, idx.firstVfpFor("chr2"));
            assertEquals(-1L, idx.firstVfpFor("chrX"));
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    @Test
    public void skipsMalformedLines() throws IOException {
        Path tmp = Files.createTempFile("gornew-gori-", ".gori");
        try {
            Files.writeString(tmp, "## fileformat=GORIv2\n" +
                    "chr1\t100\t123\n" +
                    "bogus line without tabs\n" +
                    "chr2\txxx\tyyy\n" +
                    "chr2\t50\t500\n");
            GoriIndex idx = GoriIndex.load(tmp);
            assertEquals(2, idx.size());
            assertTrue(idx.chromosomes().contains("chr1"));
            assertTrue(idx.chromosomes().contains("chr2"));
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
