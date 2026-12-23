package org.gorpipe.gornew.physical;

/**
 * Whether two variants carry the same alleles, as old gorpipe's VARJOIN decides it: its
 * {@code varSignature}, {@code allelesFoundVCF} and the helpers under them, in
 * {@code gorsat.parser.ParseUtilities}, ported line for line so the answers are the same.
 *
 * Two variants written differently — at different positions, with more or less of the reference
 * around them — are the same when they make the same sequence out of the reference they span
 * together. Bases that neither variant's Ref covers come from a reference sequence; gornew has
 * none, as old gorpipe has none in the sessions gornew opens for it, so they are {@code N}.
 */
public final class VariantAlleles {

    private VariantAlleles() {}

    /**
     * How a variant changes the count of each base: +1 for each in the Alt, -1 for each in the
     * Ref. Variants that can be the same have the same signature, so it keys the variants worth
     * comparing.
     */
    public static String signature(String ref, String alt) {
        int a = 0, g = 0, c = 0, t = 0;
        for (int i = 0; i < alt.length(); i++) {
            char ch = alt.charAt(i);
            if (ch == 'A') a++; else if (ch == 'G') g++; else if (ch == 'C') c++; else if (ch == 'T') t++;
        }
        for (int i = 0; i < ref.length(); i++) {
            char ch = ref.charAt(i);
            if (ch == 'A') a--; else if (ch == 'G') g--; else if (ch == 'C') c--; else if (ch == 'T') t--;
        }
        return "A" + a + "C" + c + "G" + g + "T" + t;
    }

    /**
     * How many of the first variant's alleles the second has: 0, 1 or 2. Alleles are separated by
     * {@code ,}, {@code /} or {@code |}.
     */
    public static int allelesFound(int pos1, String ref1, String alleles1,
                                   int pos2, String ref2, String alleles2) {
        if (pos2 > pos1 + 10000 || pos1 > pos2 + 10000) return 0;
        if (((pos2 > pos1 && pos1 + ref1.length() < pos2) || (pos1 > pos2 && pos2 + ref2.length() < pos1))
                && ref1.equals(alleles1) && ref2.equals(alleles2)) {
            return 0;
        }
        return compare(pos1, ref1, alleles1, pos2, ref2, alleles2);
    }

    static int compare(int pos1, String ref1, String alleles1, int pos2, String ref2, String alleles2) {
        // A reference call is the same only written the same way.
        if (ref1.equals(alleles1)) {
            return ref2.equals(alleles2) && pos1 == pos2 ? 1 : 0;
        }
        if (ref1.length() == 1 && alleles1.length() == 1 && ref2.length() == 1 && alleles2.length() == 1) {
            return pos1 == pos2 && alleles1.equals(alleles2) ? 1 : 0;
        }
        if (pos1 == pos2 && alleles1.equals(alleles2) && ref1.equals(ref2)) return 1;
        int[] allIndex1 = separators(alleles1);
        int[] allIndex2 = separators(alleles2);
        int mergePos = Math.min(pos1, pos2);
        String mergedRef = mergedReference(pos1, ref1, pos2, ref2);
        int ssame = 0;
        int tests = 0;
        for (int allOne = 0; allOne < allIndex1.length; allOne++) {
            int allOneStart = allOne == 0 ? 0 : allIndex1[allOne - 1] + 1;
            int nsame = 0;
            for (int allTwo = 0; allTwo < allIndex2.length; allTwo++) {
                int allTwoStart = allTwo == 0 ? 0 : allIndex2[allTwo - 1] + 1;
                String varSeq1 = varSeq(mergedRef, mergePos, ref1.length(), alleles1, pos1, allOneStart,
                        allIndex1[allOne]);
                if (sameVarSeqs(varSeq1, mergedRef, mergePos, ref2.length(), alleles2, pos2, allTwoStart,
                        allIndex2[allTwo])) {
                    nsame++;
                }
                tests++;
            }
            if (nsame > 0) ssame++;
        }
        if (tests > 2 && ssame > 1) return 2;
        if (tests == 2 && ssame > 1) return 1;
        if (ssame > 0) return 1;
        return 0;
    }

    /** Where each allele of a list ends: each separator's index, then the length. */
    static int[] separators(String s) {
        int cols = 1;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == ',' || ch == '/' || ch == '|') cols++;
        }
        int[] seps = new int[cols];
        int n = 0;
        int i = 0;
        while (i < s.length() && n < cols) {
            char ch = s.charAt(i);
            if (ch == ',' || ch == '/' || ch == '|') seps[n++] = i;
            i++;
        }
        seps[n] = i;
        return seps;
    }

    /** The reference the two variants span together; bases neither Ref covers are N. */
    static String mergedReference(int pos1, String ref1, int pos2, String ref2) {
        int start = Math.min(pos1, pos2);
        int stop = Math.max(pos1 + ref1.length() - 1, pos2 + ref2.length() - 1);
        char[] seq = new char[Math.max(0, stop - start + 1)];
        for (int p = start; p <= stop; p++) {
            if (p - pos1 >= 0 && p - pos1 < ref1.length()) seq[p - start] = ref1.charAt(p - pos1);
            else if (p - pos2 >= 0 && p - pos2 < ref2.length()) seq[p - start] = ref2.charAt(p - pos2);
            else seq[p - start] = 'N';
        }
        return new String(seq);
    }

    /** The sequence an allele makes of the reference. */
    static String varSeq(String refSeq, int refPos, int allRefSize, String alleles, int allelePos,
                         int alleleStart, int alleleStop) {
        int alleleLength = alleleStop - alleleStart;
        int startDiff = allelePos - refPos;
        int seqLength = Math.max(refSeq.length(), allRefSize) + alleleLength - allRefSize;
        int insSize = alleleLength - allRefSize;
        StringBuilder bases = new StringBuilder(Math.max(0, seqLength));
        int p = 0;
        while (p < startDiff) {
            bases.append(refSeq.charAt(p));
            p++;
        }
        while (p < alleleLength + startDiff) {
            bases.append(alleles.charAt(p - startDiff + alleleStart));
            p++;
        }
        while (p < seqLength) {
            bases.append(refSeq.charAt(p - insSize));
            p++;
        }
        return bases.toString();
    }

    /** Whether an allele makes {@code varSeq1} of the reference. */
    static boolean sameVarSeqs(String varSeq1, String refSeq, int refPos, int allRefSize, String alleles,
                               int allelePos, int alleleStart, int alleleStop) {
        int alleleLength = alleleStop - alleleStart;
        int startDiff = allelePos - refPos;
        int seqLength = Math.max(refSeq.length(), allRefSize) + alleleLength - allRefSize;
        int insSize = alleleLength - allRefSize;
        int p = 0;
        int p1 = 0;
        int vl = varSeq1.length() - 1;
        while (p < startDiff) {
            if (p1 > vl || varSeq1.charAt(p1) != refSeq.charAt(p)) return false;
            p++;
            p1++;
        }
        while (p < alleleLength + startDiff) {
            if (p1 > vl || varSeq1.charAt(p1) != alleles.charAt(p - startDiff + alleleStart)) return false;
            p++;
            p1++;
        }
        while (p < seqLength) {
            if (p1 > vl || varSeq1.charAt(p1) != refSeq.charAt(p - insSize)) return false;
            p++;
            p1++;
        }
        return p1 == varSeq1.length();
    }
}
