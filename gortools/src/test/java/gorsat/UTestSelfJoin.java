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
import java.util.Arrays;

/**
 * Regression tests for SELFJOIN.
 */
public class UTestSelfJoin {

    @Rule
    public TemporaryFolder workDir = new TemporaryFolder();

    private String write(String name, String content) throws IOException {
        File f = new File(workDir.getRoot(), name);
        Files.writeString(f.toPath(), content);
        return f.getAbsolutePath();
    }

    private static String sortedRows(String result) {
        String[] lines = result.split("\n");
        String[] rows = Arrays.copyOfRange(lines, 1, lines.length);
        Arrays.sort(rows);
        return lines[0] + "\n" + String.join("\n", rows);
    }

    @Test
    public void fuzzDistanceIsRightPosMinusLeftPos() throws IOException {
        String file = write("sjx.gor", "Chrom\tPos\tTag\nchr1\t100\ta\nchr1\t103\ta\nchr1\t104\tb\nchr1\t107\ta\n");
        String expected = "Chrom\tPos\tTag\tdistance\tPosx\tTagx\n" +
                "chr1\t100\ta\t0\t100\ta\n" +
                "chr1\t100\ta\t3\t103\ta\n" +
                "chr1\t103\ta\t-3\t100\ta\n" +
                "chr1\t103\ta\t0\t103\ta\n" +
                "chr1\t104\tb\t0\t104\tb\n" +
                "chr1\t107\ta\t0\t107\ta\n";
        Assert.assertEquals(expected, TestUtils.runGorPipe("gor " + file + " | SELFJOIN -f 3 -x Tag"));
    }

    @Test
    public void fuzzDistanceAgreesWithJoinSnpsnp() throws IOException {
        StringBuilder sb = new StringBuilder("Chrom\tPos\tTag\n");
        // Few rows per bin: SELFJOIN compares the rows itself
        sb.append("chr1\t100\ta\nchr1\t102\tb\nchr1\t105\tc\n");
        // Many rows within reach of each other: SELFJOIN hands the bin to the JOIN engine
        for (int i = 0; i < 25; i++) {
            sb.append("chr1\t").append(1000 + i / 5).append("\tt").append(String.format("%02d", i)).append("\n");
        }
        String file = write("many.gor", sb.toString());
        String selfJoin = TestUtils.runGorPipe("gor " + file + " | SELFJOIN -f 3");
        String join = TestUtils.runGorPipe("gor " + file + " | JOIN -snpsnp -f 3 " + file);
        Assert.assertEquals(sortedRows(join), sortedRows(selfJoin));
    }

    @Test
    public void hHeaderDescribesTheJoinedColumns() throws IOException {
        String file = write("sjh.gor", "Chrom\tPos\tTag\nchr1\t100\ta\nchr1\t200\tc\n");
        String expected = "Chrom\tPos\tTag\tdistance\tPosx\tTagx\n" +
                "chr1\t100\ta\t0\t100\ta\n" +
                "chr1\t200\tc\t0\t200\tc\n";
        String result = TestUtils.runGorPipe("gor " + file + " | SELFJOIN -h");
        Assert.assertEquals(expected, result);
        // A later step can use the joined columns
        result = TestUtils.runGorPipe("gor " + file + " | SELFJOIN -h | select 1,2,Tagx");
        Assert.assertEquals("Chrom\tPos\tTagx\nchr1\t100\ta\nchr1\t200\tc\n", result);
        result = TestUtils.runGorPipe("gor " + file + " | SELFJOIN -h");
        Assert.assertEquals(expected, result);
        UTestMapNegateAndWidth.assertRowsAsWideAsHeader(result);
    }
}
