package org.gorpipe.compat;

import org.junit.Assert;
import org.junit.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

public class UTestCrashScan {

    @Test
    public void anInternalExceptionIsACrashAndAGorErrorIsNot() {
        Assert.assertTrue(CrashScan.isInternalCrash(
                "class java.lang.NullPointerException: Cannot read field \"pos\""));
        Assert.assertTrue(CrashScan.isInternalCrash("head of empty list"));
        Assert.assertTrue(CrashScan.isInternalCrash(
                "begin 0, end 3, length 2 (java.lang.StringIndexOutOfBoundsException)"));
        Assert.assertTrue(CrashScan.isInternalCrash("scala.MatchError: 3 (of class java.lang.Integer)"));
        // A refusal the engine words for the user is the behaviour we want.
        Assert.assertFalse(CrashScan.isInternalCrash("Column Foo is not in header"));
        Assert.assertFalse(CrashScan.isInternalCrash("Invalid arguments in JOIN. Argument(s) -q not a part of this command"));
        Assert.assertFalse(CrashScan.isInternalCrash(null));
        // An exception thrown without a message reaches the user as the text "null"
        // (LISTNTH one past the end of a list does this).
        Assert.assertTrue(CrashScan.isInternalCrash("null"));
        Assert.assertTrue(CrashScan.isInternalCrash("Error in step: CALC x listnth('a,b',3)\nnull"));
    }

    @Test
    public void theSignatureIgnoresNumbersPathsAndLaterLines() {
        String a = CrashScan.signature("class java.lang.NullPointerException: index 12 in ${ROOT}/a.gor\nat line 3");
        String b = CrashScan.signature("class java.lang.NullPointerException: index 7 in ${ROOT}/b.gor\nat line 9");
        Assert.assertEquals(a, b);
        Assert.assertNotEquals(a, CrashScan.signature("head of empty list"));
        // A nightly mutant changes the literals, not the defect.
        Assert.assertEquals(CrashScan.signature("Error in step: CALC a listnth('a,b,c',4)\nnull"),
                CrashScan.signature("Error in step: CALC a listnth('x,y',3)\nnull"));
    }

    @Test
    public void onlySignaturesMissingFromTheKnownListAreNew() {
        Map<String, List<String>> found = Map.of(
                CrashScan.signature("head of empty list"), List.of("cmd.tryselect.x"),
                CrashScan.signature("class java.lang.NullPointerException: x"), List.of("cmd.rank.y"));
        Set<String> known = Set.of(CrashScan.signature("head of empty list"));
        Map<String, List<String>> fresh = CrashScan.newCrashes(found, known);
        Assert.assertEquals(1, fresh.size());
        Assert.assertTrue(fresh.containsKey(CrashScan.signature("class java.lang.NullPointerException: x")));
    }
}
