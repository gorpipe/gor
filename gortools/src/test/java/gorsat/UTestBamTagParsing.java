/*
 *  BEGIN_COPYRIGHT
 *
 *  Copyright (C) 2011-2013 deCODE genetics Inc.
 *  Copyright (C) 2013-2019 WuXi NextCode Inc.
 *  All Rights Reserved.
 *
 *  GORpipe is free software: you can redistribute it and/or modify
 *  it under the terms of the AFFERO GNU General Public License as published by
 *  the Free Software Foundation.
 *
 *  GORpipe is distributed "AS-IS" AND WITHOUT ANY WARRANTY OF ANY KIND,
 *  INCLUDING ANY IMPLIED WARRANTY OF MERCHANTABILITY,
 *  NON-INFRINGEMENT, OR FITNESS FOR A PARTICULAR PURPOSE. See
 *  the AFFERO GNU General Public License for the complete license terms.
 *
 *  You should have received a copy of the AFFERO GNU General Public License
 *  along with GORpipe.  If not, see <http://www.gnu.org/licenses/agpl-3.0.html>
 *
 *  END_COPYRIGHT
 */

package gorsat;

import htsjdk.samtools.SAMFileWriter;
import htsjdk.samtools.SAMFileWriterFactory;
import htsjdk.samtools.SamInputResource;
import htsjdk.samtools.SamReader;
import htsjdk.samtools.SamReaderFactory;
import org.gorpipe.gor.driver.providers.stream.datatypes.bam.BamIterator;
import org.gorpipe.gor.model.*;
import org.gorpipe.model.gor.RowObj;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;


/**
 * Created by sigmar on 23/12/15.
 */
public class UTestBamTagParsing {

    @Rule
    public TemporaryFolder workDir = new TemporaryFolder();

    @Test
    public void testBamTagParse() {
        ChromoLookup lookup = new DefaultChromoLookup();
        BamIterator bamit = new BamIterator(lookup, "../tests/data/external/samtools/serialization_test.bam");

        while (bamit.hasNext()) {
            Row row = bamit.next();
            String tag = row.colAsString(13).toString();
            Assert.assertFalse(tag.startsWith(" "));
        }
    }

    @Test
    public void testColsSliceIsTabSeparated() {
        ChromoLookup lookup = new DefaultChromoLookup();
        BamIterator bamit = new BamIterator(lookup, "../tests/data/external/samtools/serialization_test.bam");

        Assert.assertTrue(bamit.hasNext());
        Row row = bamit.next();
        Row expected = RowObj.apply(row.toString());
        for (int start = 0; start < row.numCols(); start++) {
            for (int stop = start; stop <= row.numCols(); stop++) {
                Assert.assertEquals("colsSlice(" + start + ", " + stop + ")",
                        expected.colsSlice(start, stop).toString(), row.colsSlice(start, stop).toString());
            }
        }
    }

    @Test
    public void testBamNorContext() {
        String gorcmd = "gor ../tests/data/external/samtools/serialization_test.bam | where #3-#2 < 1000";
        String[] args = new String[]{gorcmd};

        int count = TestUtils.runGorPipeCount(args);
        Assert.assertEquals("Incorrect group size", 1, count);
    }

    @Test
    public void testBAMWithMethylationTags() {
        String gorCmd = "gor ../tests/data/external/samtools/methylation_tags.bam | top 1";
        String[] args = new String[]{gorCmd};

        var data = TestUtils.runGorPipe(args);
        Assert.assertTrue("We dont get an exception and have an ML tag", data.contains("ML=["));
    }

    @Test
    public void testPlatformIsFromTheReadGroupOfEachRead() throws IOException {
        File bam = writeBam(
                "@HD\tVN:1.6\tSO:coordinate",
                "@SQ\tSN:chr1\tLN:248956422",
                "@RG\tID:short\tSM:s\tPL:ILLUMINA",
                "@RG\tID:long\tSM:s\tPL:ONT",
                "@RG\tID:space\tSM:s\tPL:Oxford Nanopore",
                "@RG\tID:noplatform\tSM:s",
                "r1\t0\tchr1\t101\t60\t4M\t*\t0\t0\tACGT\tIIII\tRG:Z:short",
                "r2\t0\tchr1\t102\t60\t4M\t*\t0\t0\tACGT\tIIII\tRG:Z:long",
                "r3\t0\tchr1\t103\t60\t4M\t*\t0\t0\tACGT\tIIII\tRG:Z:space",
                "r4\t0\tchr1\t104\t60\t4M\t*\t0\t0\tACGT\tIIII\tRG:Z:noplatform",
                "r5\t0\tchr1\t105\t60\t4M\t*\t0\t0\tACGT\tIIII");

        String result = TestUtils.runGorPipe("gor " + bam + " | select 1,2,tag_values");

        Assert.assertEquals("Chromo\tPos\tTAG_VALUES\n" +
                "chr1\t101\tRG=short RB=hg38 PL=ILLUMINA\n" +
                "chr1\t102\tRG=long RB=hg38 PL=ONT\n" +
                "chr1\t103\tRG=space RB=hg38 PL=Oxford-Nanopore\n" +
                "chr1\t104\tRG=noplatform RB=hg38\n" +
                "chr1\t105\tRB=hg38\n", result);
    }

    private File writeBam(String... samLines) throws IOException {
        File bam = workDir.newFile("test.bam");
        byte[] sam = (String.join("\n", samLines) + "\n").getBytes(StandardCharsets.UTF_8);
        try (SamReader reader = SamReaderFactory.makeDefault().open(SamInputResource.of(new ByteArrayInputStream(sam)));
             SAMFileWriter writer = new SAMFileWriterFactory().setCreateIndex(true).makeBAMWriter(reader.getFileHeader(), true, bam)) {
            reader.forEach(writer::addAlignment);
        }
        return bam;
    }
}
