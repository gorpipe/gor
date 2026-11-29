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
 * REGRESSION without -s or -imp reads the values column as one genotype character per sample,
 * '0', '1' or '2' (alt allele dosage) and '3' for missing.
 */
public class UTestRegressionDefaultValues {

    @Rule
    public TemporaryFolder workDir = new TemporaryFolder();

    private String write(String name, String content) throws IOException {
        File f = workDir.newFile(name);
        Files.writeString(f.toPath(), content);
        return f.getAbsolutePath();
    }

    @Test
    public void testLinearReadsCharacterCodedDosages() throws IOException {
        String gor = write("reg.gor", "Chrom\tPos\tvalues\nchr1\t100\t01213\n");
        String pheno = write("pheno.tsv", "#PN\tht\nS1\t1\nS2\t3\nS3\t4\nS4\t2\nS5\t10\n");

        // OLS on g=(0,1,2,1), y=(1,3,4,2) (S5 is missing): intercept 1.0, SE 0.43301; slope 1.5, SE 0.35355.
        String result = TestUtils.runGorPipe("gor " + gor + " | REGRESSION -linear " + pheno + " | hide P_value");
        Assert.assertEquals("Chrom\tPos\tPhenotype\tCovariate\tbeta\tStd_Error\tZ_stat\n" +
                "chr1\t100\tht\tIntercept\t1.0000\t0.43301\t2.3094\n" +
                "chr1\t100\tht\tGenotype\t1.5000\t0.35355\t4.2426\n", result);
    }

    @Test
    public void testDefaultValuesGiveTheSameResultAsSeparatedValues() throws IOException {
        String linear = write("linear.tsv", "#PN\tht\n" +
                "S1\t1.5\nS2\t2.0\nS3\t4.5\nS4\t3.0\nS5\t1.0\nS6\t5.5\n" +
                "S7\t0.5\nS8\t3.5\nS9\t2.5\nS10\t4.0\nS11\t2.0\nS12\t3.0\n");
        String logistic = write("logistic.tsv", "#PN\tcase\n" +
                "S1\t1\nS2\t1\nS3\t2\nS4\t2\nS5\t1\nS6\t2\n" +
                "S7\t1\nS8\t2\nS9\t1\nS10\t2\nS11\t2\nS12\t1\n");
        String chars = write("chars.gor", "Chrom\tPos\tvalues\nchr1\t100\t012102013121\n");
        String sep = write("sep.gor", "Chrom\tPos\tvalues\nchr1\t100\t0,1,2,1,0,2,0,1,,1,2,1\n");

        for (String[] typeAndPheno : new String[][]{{"-linear", linear}, {"-logistic", logistic}}) {
            String args = typeAndPheno[0] + " " + typeAndPheno[1];
            String fromChars = TestUtils.runGorPipe("gor " + chars + " | REGRESSION " + args);
            String fromSep = TestUtils.runGorPipe("gor " + sep + " | REGRESSION -s ',' " + args);
            Assert.assertEquals(typeAndPheno[0], fromSep, fromChars);
            Assert.assertEquals(typeAndPheno[0], 3, fromChars.split("\n").length);
        }
    }
}
