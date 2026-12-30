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

    private String tagValuesOf(int chr1Length) throws IOException {
        String sam = "@HD\tVN:1.4\tSO:coordinate\n" +
                "@SQ\tSN:chr1\tLN:" + chr1Length + "\n" +
                "r1\t0\tchr1\t101\t60\t4M\t*\t0\t0\tACTT\tIIII\tNM:i:1\n" +
                "r2\t0\tchr1\t151\t60\t3M\t*\t0\t0\tTTG\tIII\n";
        File bam = workDir.newFile("reads" + chr1Length + ".bam");
        try (SamReader reader = SamReaderFactory.makeDefault().open(SamInputResource.of(new ByteArrayInputStream(sam.getBytes())))) {
            SAMFileWriterFactory factory = new SAMFileWriterFactory();
            factory.setCreateIndex(true);
            try (SAMFileWriter writer = factory.makeBAMWriter(reader.getFileHeader(), true, bam)) {
                reader.forEach(writer::addAlignment);
            }
        }
        String[] lines = TestUtils.runGorPipeLines("gor " + bam.getAbsolutePath());
        StringBuilder tagValues = new StringBuilder();
        for (String line : lines) {
            String[] cols = line.split("\t", -1);
            tagValues.append(cols[cols.length - 1].trim()).append('|');
        }
        return tagValues.toString();
    }

    @Test
    public void testNoReferenceBuildTagWhenTheBuildIsNotRecognised() throws IOException {
        Assert.assertEquals("TAG_VALUES|NM=1||", tagValuesOf(1000));
    }

    @Test
    public void testReferenceBuildTagWhenTheBuildIsRecognised() throws IOException {
        Assert.assertEquals("TAG_VALUES|NM=1 RB=hg19|RB=hg19|", tagValuesOf(249250621));
    }
}
