package org.gorpipe.gornew.adapters.scalabridge;

import gorsat.parser.ParseUtilities;
import org.gorpipe.gornew.physical.VariantAlleles;
import org.junit.Test;

import java.util.Random;

import static org.junit.Assert.assertEquals;

/**
 * gornew's port of old gorpipe's allele comparison answers as the original does, on random
 * variants: indels, mixed case, lists of alleles, reference calls, near and far apart. Old gorpipe
 * runs here with no reference sequence, as gornew's sessions open it, so bases neither variant
 * covers are N on both sides.
 */
public class VariantAllelesTest {

    private static final String BASES = "ACGTacgN";
    private static final String SEPARATORS = ",/|";

    @Test
    public void allelesFoundAndSignatureAnswerAsOldGorpipe() {
        Random random = new Random(20261206L);
        int compared = 0;
        int found = 0;
        for (int i = 0; i < 200_000; i++) {
            int pos1 = 1 + random.nextInt(200);
            int pos2 = random.nextInt(10) == 0 ? pos1 + random.nextInt(20_000) : 1 + random.nextInt(200);
            String ref1 = seq(random, 1 + random.nextInt(random.nextInt(8) == 0 ? 30 : 4));
            String ref2 = seq(random, 1 + random.nextInt(random.nextInt(8) == 0 ? 30 : 4));
            String alt1 = alleles(random, ref1);
            String alt2 = alleles(random, ref2);
            String expected = outcome(() -> ParseUtilities.allelesFoundVCF(pos1, ref1, alt1, pos2, ref2, alt2,
                    null, "chr1"));
            String actual = outcome(() -> VariantAlleles.allelesFound(pos1, ref1, alt1, pos2, ref2, alt2));
            String args = pos1 + " " + ref1 + ">" + alt1 + " vs " + pos2 + " " + ref2 + ">" + alt2;
            assertEquals(args, expected, actual);
            assertEquals(args, ParseUtilities.varSignature(ref1, alt1), VariantAlleles.signature(ref1, alt1));
            compared++;
            if (!expected.equals("0")) found++;
        }
        // Enough of them the same variant to mean something.
        org.junit.Assert.assertTrue("found " + found + " of " + compared, found > compared / 50);
    }

    private static String seq(Random random, int length) {
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) sb.append(BASES.charAt(random.nextInt(BASES.length())));
        return sb.toString();
    }

    /** One allele or a list of them, often the Ref itself or a small change to it. */
    private static String alleles(Random random, String ref) {
        int count = random.nextInt(4) == 0 ? 2 + random.nextInt(2) : 1;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < count; i++) {
            if (i > 0) sb.append(SEPARATORS.charAt(random.nextInt(SEPARATORS.length())));
            switch (random.nextInt(5)) {
                case 0 -> sb.append(ref);
                case 1 -> sb.append(ref.charAt(0));                                  // a deletion
                case 2 -> sb.append(ref).append(seq(random, 1 + random.nextInt(3))); // an insertion
                case 3 -> sb.append(seq(random, ref.length()));                      // a substitution
                default -> sb.append(seq(random, 1 + random.nextInt(4)));
            }
        }
        return sb.toString();
    }

    private static String outcome(java.util.function.IntSupplier call) {
        try {
            return Integer.toString(call.getAsInt());
        } catch (RuntimeException e) {
            return e.getClass().getSimpleName();
        }
    }
}
