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

import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

/**
 * Regression tests for JOIN / LEFTJOIN option handling (-rstop/-lstop segment sizing, -s, -t -c).
 */
public class UTestJoinOptions {

    @Rule
    public TemporaryFolder workDir = new TemporaryFolder();

    private String write(String name, String content) throws IOException {
        File f = new File(workDir.getRoot(), name);
        Files.writeString(f.toPath(), content);
        return f.getAbsolutePath();
    }

    private String run(String query) {
        return TestUtils.runGorPipe(query, workDir.getRoot().getAbsolutePath(), false);
    }

    @Test
    public void snpsegRstopSizesTheRightSegmentsFromTheRstopColumn() throws IOException {
        String left = write("p.gor", "Chrom\tPos\tName\nchr1\t4000\tq\nchr1\t6000\tz\n");
        String right = write("dr2.gor", "Chrom\tStart\tDecoy\tEnd\tTag\nchr1\t100\t120\t5000\tT1\nchr1\t5900\t5910\t6100\tT2\n");
        String expected = "Chrom\tPos\tName\tdistance\tStart\tDecoy\tEnd\tTag\n" +
                "chr1\t4000\tq\t0\t100\t120\t5000\tT1\n" +
                "chr1\t6000\tz\t0\t5900\t5910\t6100\tT2\n";
        Assert.assertEquals(expected, run("gor " + left + " | JOIN -snpseg -rstop End -maxseg 5000 " + right));
        Assert.assertEquals(expected, run("gor " + left + " | JOIN -snpseg -rstop End " + right));
    }

    @Test
    public void segsegLstopDoesNotSizeTheRightFileThroughTheLeftStopColumn() throws IOException {
        String left = write("dl.gor", "Chrom\tStart\tDecoy\tStop\tName\nchr1\t100\t120\t200\tA\n");
        String right = write("rs.gor", "Chrom\tbpStart\tbpStop\tTag\nchr1\t105\t110\tt0\nchr1\t150\t160\tt1\nchr1\t199\t250\tt2\nchr1\t200\t250\tt3\n");
        String expected = "Chrom\tStart\tDecoy\tStop\tName\tTag\n" +
                "chr1\t100\t120\t200\tA\tt0\n" +
                "chr1\t100\t120\t200\tA\tt1\n" +
                "chr1\t100\t120\t200\tA\tt2\n";
        Assert.assertEquals(expected, run("gor " + left + " | JOIN -segseg -lstop Stop -r -maxseg 1000 " + right));
        Assert.assertEquals(expected, run("gor " + left + " | JOIN -segseg -lstop Stop -r " + right));
    }

    @Test
    public void segmentSizeCacheIsKeyedOnTheStopColumn() throws IOException {
        String left = write("p.gor", "Chrom\tPos\tName\nchr1\t4000\tq\n");
        String right = write("dr2.gor", "Chrom\tStart\tDecoy\tEnd\tTag\nchr1\t100\t120\t5000\tT1\n");
        // Same session: first sized through column 3 (Decoy), then through -rstop End.
        String query = "create #a# = gor " + left + " | LEFTJOIN -snpseg " + right + " | select 1-Name; " +
                "gor [#a#] | JOIN -snpseg -rstop End " + right + " | select 1-Name,Tag";
        Assert.assertEquals("Chrom\tPos\tName\tTag\nchr1\t4000\tq\tT1\n", run(query));
    }

    private void writeDictionary() throws IOException {
        write("dict.gord", "a.gor\tP1\nb.gor\tP2\n");
        write("a.gor", "Chrom\tPos\tGene\nchr1\t100\tBRCA1\nchr1\t300\tTP53\n");
        write("b.gor", "Chrom\tPos\tGene\nchr1\t100\tEGFR\n");
    }

    @Test
    public void joinSNamesTheDictionarySourceColumn() throws IOException {
        String left = write("q.gor", "Chrom\tPos\tName\nchr1\t100\tx\nchr1\t200\ty\n");
        writeDictionary();
        String expected = "Chrom\tPos\tName\tGene\tPN\n" +
                "chr1\t100\tx\tBRCA1\tP1\n" +
                "chr1\t100\tx\tEGFR\tP2\n";
        Assert.assertEquals(expected, run("gor " + left + " | JOIN -snpsnp -s PN dict.gord"));
    }

    @Test
    public void joinSWithASegmentJoinOnADictionary() throws IOException {
        String left = write("q.gor", "Chrom\tPos\tName\nchr1\t100\tx\nchr1\t200\ty\n");
        write("sdict.gord", "sa.gor\tP1\nsb.gor\tP2\n");
        write("sa.gor", "Chrom\tbpStart\tbpStop\tGene\nchr1\t50\t150\tBRCA1\n");
        write("sb.gor", "Chrom\tbpStart\tbpStop\tGene\nchr1\t90\t250\tEGFR\n");
        String expected = "Chrom\tPos\tName\tGene\tPN\n" +
                "chr1\t100\tx\tBRCA1\tP1\n" +
                "chr1\t100\tx\tEGFR\tP2\n" +
                "chr1\t200\ty\tEGFR\tP2\n";
        Assert.assertEquals(expected, run("gor " + left + " | JOIN -snpseg -r -s PN sdict.gord"));
    }

    @Test
    public void joinSWithANestedRightSource() throws IOException {
        String left = write("q.gor", "Chrom\tPos\tName\nchr1\t100\tx\nchr1\t200\ty\n");
        writeDictionary();
        String expected = "Chrom\tPos\tName\tGene\tPN\n" +
                "chr1\t100\tx\tBRCA1\tP1\n" +
                "chr1\t100\tx\tEGFR\tP2\n";
        Assert.assertEquals(expected, run("gor " + left + " | JOIN -snpsnp <(gor dict.gord -s PN)"));
        // -s on JOIN does not reach into a nested query
        Assert.assertEquals(expected, run("gor " + left + " | JOIN -snpsnp -s PN <(gor dict.gord -s PN)"));
    }

    @Test
    public void leftjoinSKeepsRowsAbsentFromTheDictionary() throws IOException {
        String left = write("q.gor", "Chrom\tPos\tName\nchr1\t100\tx\nchr1\t200\ty\n");
        writeDictionary();
        String expected = "Chrom\tPos\tName\tGene\tPN\n" +
                "chr1\t100\tx\tBRCA1\tP1\n" +
                "chr1\t100\tx\tEGFR\tP2\n" +
                "chr1\t200\ty\tNA\tNA\n";
        Assert.assertEquals(expected, run("gor " + left + " | LEFTJOIN -snpsnp -s PN -e NA dict.gord"));
    }

    private static final String TC_LEFT = "Chrom\tPos\tRef\tAlt\nchr1\t100\tA\tG\nchr1\t200\tC\tT\nchr2\t150\tG\tA\n";
    private static final String TC_SEGS = "Chrom\tbpStart\tbpStop\tRegion\nchr1\t50\t150\tA\nchr1\t90\t300\tD\nchr1\t120\t160\tB\nchr2\t160\t200\tC\n";

    @Test
    public void leftjoinTCCountsAnUnmatchedRowAsZero() throws IOException {
        String left = write("left.gor", TC_LEFT);
        String segs = write("segs.gor", TC_SEGS);
        String expected = "Chrom\tPos\tRef\tAlt\toverlapCount\tRegion\n" +
                "chr1\t100\tA\tG\t2\tA,D\n" +
                "chr1\t200\tC\tT\t1\tD\n" +
                "chr2\t150\tG\tA\t0\tNA\n";
        Assert.assertEquals(expected, run("gor " + left + " | LEFTJOIN -snpseg -t -c -r -e NA " + segs));
    }

    @Test
    public void leftjoinTCWithDistanceCountsAnUnmatchedRowAsZero() throws IOException {
        String left = write("left.gor", TC_LEFT);
        String segs = write("segs.gor", TC_SEGS);
        String expected = "Chrom\tPos\tRef\tAlt\toverlapCount\tdistance\tbpStart\tbpStop\tRegion\n" +
                "chr1\t100\tA\tG\t2\t0,0\t50,90\t150,300\tA,D\n" +
                "chr1\t200\tC\tT\t1\t0\t90\t300\tD\n" +
                "chr2\t150\tG\tA\t0\tNA\tNA\tNA\tNA\n";
        Assert.assertEquals(expected, run("gor " + left + " | LEFTJOIN -snpseg -t -c -e NA " + segs));
    }

    @Test
    public void leftjoinTCWithClosestCountsAnUnmatchedRowAsZero() throws IOException {
        String left = write("left.gor", TC_LEFT);
        String segs = write("segs.gor", TC_SEGS);
        String expected = "Chrom\tPos\tRef\tAlt\toverlapCount\tdistance\tbpStart\tbpStop\tRegion\n" +
                "chr1\t100\tA\tG\t1\t0\t50\t150\tA\n" +
                "chr1\t200\tC\tT\t1\t0\t90\t300\tD\n" +
                "chr2\t150\tG\tA\t0\tNA\tNA\tNA\tNA\n";
        Assert.assertEquals(expected, run("gor " + left + " | LEFTJOIN -snpseg -t -c -o 1 -e NA " + segs));
    }

    @Test
    public void leftjoinTCCountsARealRowThatLooksLikeTheFill() throws IOException {
        String left = write("left.gor", "Chrom\tPos\tName\nchr1\t100\tx\nchr1\t200\ty\n");
        String right = write("right.gor", "Chrom\tPos\tVal\nchr1\t100\tNA\n");
        String expected = "Chrom\tPos\tName\toverlapCount\tVal\n" +
                "chr1\t100\tx\t1\tNA\n" +
                "chr1\t200\ty\t0\tNA\n";
        Assert.assertEquals(expected, run("gor " + left + " | LEFTJOIN -snpsnp -t -c -r -e NA " + right));
    }

    @Test
    public void leftjoinTCWithARepeatedUnmatchedRow() throws IOException {
        String left = write("left.gor", TC_LEFT + "chr2\t150\tG\tA\n");
        String segs = write("segs.gor", TC_SEGS);
        String expected = "Chrom\tPos\tRef\tAlt\toverlapCount\tRegion\n" +
                "chr1\t100\tA\tG\t2\tA,D\n" +
                "chr1\t200\tC\tT\t1\tD\n" +
                "chr2\t150\tG\tA\t0\tNA\n";
        Assert.assertEquals(expected, run("gor " + left + " | LEFTJOIN -snpseg -t -c -r -e NA " + segs));
        Assert.assertEquals(expected, run("gor " + left + " | LEFTJOIN -snpseg -t -c -r -o 2 -e NA " + segs));
    }
}
