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

package gorsat.Commands;

import org.junit.Assert;
import org.junit.Test;

public class UTestAnalysisSecuredFinish {

    @Test
    public void finishErrorIsKeptWithTheFailureThatIsRethrown() {
        RuntimeException finishError = new RuntimeException("finish failed");
        Analysis failing = new Analysis() {
            @Override
            public void finish() {
                throw finishError;
            }
        };
        RecordingAnalysis next = new RecordingAnalysis();
        failing.$bar(next);
        RuntimeException failure = new RuntimeException("query failed");

        RuntimeException thrown = Assert.assertThrows(RuntimeException.class, () -> failing.securedFinish(failure));

        Assert.assertSame(failure, thrown);
        Assert.assertArrayEquals(new Throwable[]{finishError}, failure.getSuppressed());
        Assert.assertSame("the next step still finishes, with the original failure", failure, next.finishCause());
    }

    @Test
    public void finishCauseIsTheFailureOrNull() {
        RecordingAnalysis failed = new RecordingAnalysis();
        RuntimeException failure = new RuntimeException("query failed");
        failed.securedFinish(failure);
        Assert.assertSame(failure, failed.finishCause());
        Assert.assertTrue(failed.isInErrorState());

        RecordingAnalysis ok = new RecordingAnalysis();
        ok.securedFinish(null);
        Assert.assertNull(ok.finishCause());
        Assert.assertFalse(ok.isInErrorState());
    }

    private static class RecordingAnalysis extends Analysis {
    }
}
