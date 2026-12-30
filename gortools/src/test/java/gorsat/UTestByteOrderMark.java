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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * A UTF-8 byte order mark at the start of a text file is an encoding signature, not content: the header after it
 * must be read as the header.
 */
public class UTestByteOrderMark {

    private static final String BOM = "﻿";

    @Rule
    public TemporaryFolder workDir = new TemporaryFolder();

    private Path write(String name, String content) throws IOException {
        Path path = workDir.getRoot().toPath().resolve(name);
        Files.write(path, content.getBytes(StandardCharsets.UTF_8));
        return path;
    }

    @Test
    public void norReadsTsvHeaderAfterByteOrderMark() throws IOException {
        Path tsv = write("bom.tsv", BOM + "#A\tB\n1\t2\n");
        Assert.assertEquals("ChromNOR\tPosNOR\tA\tB\nchrN\t0\t1\t2\n", TestUtils.runGorPipe("nor " + tsv));
    }

    @Test
    public void norReadsCsvHeaderAfterByteOrderMark() throws IOException {
        Path csv = write("bom.csv", BOM + "#A,B\n1,2\n");
        Assert.assertEquals("ChromNOR\tPosNOR\tA\tB\nchrN\t0\t1\t2\n", TestUtils.runGorPipe("nor " + csv));
    }

    @Test
    public void norForcedHeaderAfterByteOrderMark() throws IOException {
        Path tsv = write("bom_noh.tsv", BOM + "A\tB\n1\t2\n");
        Assert.assertEquals("ChromNOR\tPosNOR\tA\tB\nchrN\t0\t1\t2\n", TestUtils.runGorPipe("nor -h " + tsv));
    }

    @Test
    public void norWithoutHeaderAfterByteOrderMark() throws IOException {
        Path tsv = write("bom_data.tsv", BOM + "1\t2\n");
        Assert.assertEquals("ChromNOR\tPosNOR\tcol1\tcol2\nchrN\t0\t1\t2\n", TestUtils.runGorPipe("nor " + tsv));
    }

    @Test
    public void gorReadsHeaderAfterByteOrderMark() throws IOException {
        Path gor = write("bom.gor", BOM + "#Chrom\tPos\tA\nchr1\t1\tx\nchr2\t5\ty\n");
        Assert.assertEquals("Chrom\tPos\tA\nchr1\t1\tx\nchr2\t5\ty\n", TestUtils.runGorPipe("gor " + gor));
        Assert.assertEquals("Chrom\tPos\nchr2\t5\n", TestUtils.runGorPipe("gor -p chr2 " + gor + " | select Chrom,Pos"));
    }

    @Test
    public void gorReadsTsvHeaderAfterByteOrderMark() throws IOException {
        Path tsv = write("bom_gor.tsv", BOM + "Chrom\tPos\tA\nchr1\t1\tx\n");
        Assert.assertEquals("Chrom\tPos\tA\nchr1\t1\tx\n", TestUtils.runGorPipe("gor " + tsv + " | select Chrom,Pos,A"));
    }
}
