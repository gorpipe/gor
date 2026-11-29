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
import org.junit.Test;

/**
 * ref_mini chr17 starts with AAGCTTCTCACC.
 */
public class UTestSeq {
    private static final String CONFIG = "../tests/data/ref_mini/gor_config.txt";

    @Test
    public void flankInsideTheChromosome() {
        String result = TestUtils.runGorPipe("gorrow chr17,5 | SEQ -l 3", "-config", CONFIG);
        Assert.assertEquals("chrom\tpos\trefSeq\nchr17\t5\tAGC(T)TCT\n", result);
    }

    @Test
    public void flankAtTheChromosomeStartIsPaddedWithN() {
        // Positions -1 and 0 do not exist: the flank keeps its documented length 2*l+1.
        String result = TestUtils.runGorPipe("gorrow chr17,2 | SEQ -l 3", "-config", CONFIG);
        Assert.assertEquals("chrom\tpos\trefSeq\nchr17\t2\tNNA(A)GCT\n", result);
    }

    @Test
    public void flankEndingAtTheChromosomeStart() {
        String result = TestUtils.runGorPipe("gorrow chr17,3 | SEQ -l 3", "-config", CONFIG);
        Assert.assertEquals("chrom\tpos\trefSeq\nchr17\t3\tNAA(G)CTT\n", result);
    }
}
