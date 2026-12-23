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
 * Regression tests for MAP / MULTIMAP -not.
 */
public class UTestMapNegateAndWidth {

    @Rule
    public TemporaryFolder workDir = new TemporaryFolder();

    private static final String LEFT = "Chrom\tPos\tRef\tAlt\nchr1\t100\tA\tG\nchr1\t200\tC\tT\nchr2\t150\tG\tA\n";

    private String write(String name, String content) throws IOException {
        File f = new File(workDir.getRoot(), name);
        Files.writeString(f.toPath(), content);
        return f.getAbsolutePath();
    }

    static void assertRowsAsWideAsHeader(String result) {
        String[] lines = result.split("\n");
        int width = lines[0].split("\t", -1).length;
        for (String line : lines) {
            Assert.assertEquals("Row width differs from header: " + line, width, line.split("\t", -1).length);
        }
    }

    @Test
    public void mapNotKeepsOnlyTheRowsAbsentFromTheMap() throws IOException {
        String left = write("left.gor", LEFT);
        String map = write("m.tsv", "#Ref\tLabel\nA\talpha\nC\tgamma\n");
        String expected = "Chrom\tPos\tRef\tAlt\tLabel\n" +
                "chr2\t150\tG\tA\t\n";
        String result = TestUtils.runGorPipe("gor " + left + " | MAP -c Ref -not " + map);
        Assert.assertEquals(expected, result);
        assertRowsAsWideAsHeader(result);
    }

    @Test
    public void mapNotWithMissingValue() throws IOException {
        String left = write("left.gor", LEFT);
        String map = write("m.tsv", "#Ref\tLabel\nA\talpha\nC\tgamma\n");
        String expected = "Chrom\tPos\tRef\tAlt\tLabel\n" +
                "chr2\t150\tG\tA\tnone\n";
        Assert.assertEquals(expected, TestUtils.runGorPipe("gor " + left + " | MAP -c Ref -not -m none " + map));
    }

    @Test
    public void mapNotOrderedKeepsOnlyTheRowsAbsentFromTheMap() throws IOException {
        String left = write("left.tsv", "#Ref\tId\nA\t1\nC\t2\nG\t3\n");
        String map = write("m.tsv", "#Ref\tLabel\nA\talpha\nC\tgamma\n");
        String expected = "ChromNOR\tPosNOR\tRef\tId\tLabel\n" +
                "chrN\t0\tG\t3\t\n";
        Assert.assertEquals(expected, TestUtils.runGorPipe("nor " + left + " | MAP -c Ref -not -ordered " + map));
        Assert.assertEquals(expected, TestUtils.runGorPipe("nor " + left + " | MAP -c Ref -not " + map));
    }

    @Test
    public void multimapNotKeepsOnlyTheRowsAbsentFromTheMap() throws IOException {
        String left = write("left.gor", LEFT);
        String map = write("map.tsv", "#Ref\tAnnot\nA\tx1\nA\tx2\nC\ty1\n");
        String expected = "Chrom\tPos\tRef\tAlt\tAnnot\n" +
                "chr2\t150\tG\tA\t\n";
        String result = TestUtils.runGorPipe("gor " + left + " | MULTIMAP -c Ref -not " + map);
        Assert.assertEquals(expected, result);
        assertRowsAsWideAsHeader(result);
    }
}
