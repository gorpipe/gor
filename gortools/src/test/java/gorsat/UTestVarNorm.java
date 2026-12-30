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
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * ref_mini chr1 holds taaccc at 10001-10006 (one-based), so 10004-10006 is a CCC run.
 */
public class UTestVarNorm {
    private static final String CONFIG = "../tests/data/ref_mini/gor_config.txt";

    @Rule
    public TemporaryFolder workDir = new TemporaryFolder();

    private String varnorm(String content, String options) throws IOException {
        Path input = workDir.getRoot().toPath().resolve("input.gor");
        Files.writeString(input, content);
        return TestUtils.runGorPipe("gor " + input + " | VARNORM Ref Alt " + options, "-config", CONFIG);
    }

    @Test
    public void segReadsTheStartAsZeroBased() throws IOException {
        // Segment 10004-10006 is the one-based 10005-10006 CC; deleting one C of the CCC run left-normalises to
        // the one-based AC>A at 10003, i.e. the segment 10002-10004.
        String result = varnorm("Chrom\tbpStart\tbpStop\tRef\tAlt\nchr1\t10004\t10006\tCC\tC\n", "-seg");
        Assert.assertEquals("Chrom\tbpStart\tbpStop\tRef\tAlt\nchr1\t10002\t10004\tAC\tA\n", result);
    }

    @Test
    public void segAgreesWithThePositionForm() throws IOException {
        String pos = varnorm("Chrom\tPos\tRef\tAlt\nchr1\t10005\tCC\tC\n", "");
        Assert.assertEquals("Chrom\tPos\tRef\tAlt\nchr1\t10003\tAC\tA\n", pos);
    }
}
