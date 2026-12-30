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

import gorsat.Analysis.VaastAnalysis;
import gorsat.Commands.CommandInfo;
import gorsat.Commands.CommandParsingResult;
import gorsat.process.GenericSessionFactory;
import gorsat.process.GorPipeCommands;
import gorsat.process.GorSessionFactory;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

/**
 * Created by sigmar on 12/06/2017.
 */
public class UTestGava {

    @Rule
    public TemporaryFolder workDir = new TemporaryFolder();

    @Before
    public void registerCommands() {
        GorPipeCommands.register();
    }

    @Test
    public void testGavaParsing1() {
        CommandInfo info = GorPipeCommands.getInfo("GAVA");
        GorSessionFactory factory = new GenericSessionFactory();

        CommandParsingResult result =  info.init(factory.create().getGorContext(), false, "Chrom\tstart\tstop\tGENE_SYMBOL\tPOS\tALT\tREF\tPN\tCALLCOPIES\tPHASE\tSCORE",
                "", "100 -caselist PN1,PN2 -ctrllist PN3,PN4".split(" "), null );

        Assert.assertNotNull(result.step());

        VaastAnalysis vaarStep = (VaastAnalysis)result.step();

        int[] expectedResult1 = {0,1,2,3};
        Assert.assertArrayEquals( expectedResult1,  vaarStep.geneSelArray());

        int[] expectedResult2 = {0,4, 6, 5};
        Assert.assertArrayEquals( expectedResult2,  vaarStep.varIdArray());

        int[] expectedResult3 = {7 ,8, 9, 10};
        Assert.assertArrayEquals( expectedResult3,  vaarStep.varSelArray());
    }

    @Test
    public void testGavaParsing2() {
        CommandInfo info = GorPipeCommands.getInfo("GAVA");
        GorSessionFactory factory = new GenericSessionFactory();

        CommandParsingResult result =  info.init(factory.create().getGorContext(), false, "Chrom\tstart\tstop\tGENE_SYMBOL\tPOS\tALT\tREF\tPN\tCALLCOPIES\tSCORE",
                "", "100 -caselist PN1,PN2 -ctrllist PN3,PN4".split(" "), null );

        Assert.assertNotNull(result.step());

        VaastAnalysis vaarStep = (VaastAnalysis)result.step();

        int[] expectedResult1 = {0,1,2,3};
        Assert.assertArrayEquals( expectedResult1,  vaarStep.geneSelArray());

        int[] expectedResult2 = {0,4, 6, 5};
        Assert.assertArrayEquals( expectedResult2,  vaarStep.varIdArray());

        int[] expectedResult3 = {7 ,8, 10, 9};
        Assert.assertArrayEquals( expectedResult3,  vaarStep.varSelArray());
    }

    /**
     * 4 cases, 4 controls and one variant with 6 case alleles and 1 control allele. The C(8,4) = 70
     * labellings are all tried once. Only the 3 labellings that also put 6 alleles in cases are at least
     * as extreme; a labelling in which no variant qualifies (pA <= pU) is an empty test with p = 1 and
     * must not count as a hit.
     */
    @Test
    public void testExhaustivePermutationPValueDoesNotCountEmptyTests() throws IOException {
        File gava = workDir.newFile("gava.gor");
        Files.writeString(gava.toPath(),
                "Chrom\tgene_start\tgene_end\tgene_symbol\tPos\tRef\tAlt\tPN\tCallCopies\tPhase\tScore\n" +
                "chr1\t100\t200\tGA\t150\tA\tG\tCASE1\t2\t0\t1\n" +
                "chr1\t100\t200\tGA\t150\tA\tG\tCASE2\t2\t0\t1\n" +
                "chr1\t100\t200\tGA\t150\tA\tG\tCASE3\t1\t0\t1\n" +
                "chr1\t100\t200\tGA\t150\tA\tG\tCASE4\t1\t0\t1\n" +
                "chr1\t100\t200\tGA\t150\tA\tG\tCTRL1\t1\t0\t1\n");
        String query = "gor " + gava.getAbsolutePath() +
                " | GAVA 1000 -caselist CASE1,CASE2,CASE3,CASE4 -ctrllist CTRL1,CTRL2,CTRL3,CTRL4 -maxAf 0.9" +
                " | calc chi6 form(chiPVal,1,6) | calc p6 form(pVal,1,6) | hide chiPVal,pVal";
        String result = TestUtils.runGorPipe(query);
        Assert.assertEquals("Chrom\tgene_start\tgene_end\tgene_symbol\tIterations\tchi6\tp6\n" +
                "chr1\t100\t200\tGA\t70\t0.008599\t0.042857\n", result);
    }
}
