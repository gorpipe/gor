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

package gorsat.parser;

import gorsat.TestUtils;
import org.junit.Assert;
import org.junit.Test;

public class UTestCatch {
    @Test
    public void catchListNthFailure() {
        var data = TestUtils.runGorPipeLines("norrows 10 | calc x '1,3,4' | calc y catch(listnth(x,4),'#{e}')");
        Assert.assertTrue(data[1].contains("NoSuchElementException"));
    }

    @Test
    public void catchReturnsAnIntegerValueAsAnInteger() {
        var result = TestUtils.runGorPipe("norrows 3 | calc a 7+rownum | calc b rownum-1 "
                + "| calc q catch(div(a,b),'undefined') | calc m catch(div(a,b),'err: #{e}') | select a,b,q,m");
        Assert.assertEquals("ChromNOR\tPosNOR\ta\tb\tq\tm\n" +
                "chrN\t0\t7\t-1\t-7\t-7\n" +
                "chrN\t0\t8\t0\tundefined\terr: / by zero\n" +
                "chrN\t0\t9\t1\t9\t9\n", result);
    }

    @Test
    public void catchKeepsDoubleAndStringValues() {
        TestUtils.assertCalculated("catch(7.5/2,'x')", "3.75");
        TestUtils.assertCalculated("catch(7/2,'x')", "3.5");
        TestUtils.assertCalculated("catch('abc','x')", "abc");
        TestUtils.assertCalculated("catch(3,'x')", "3");
    }
}
