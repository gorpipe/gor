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

package org.gorpipe.gor.model;

import org.gorpipe.exceptions.GorDataException;
import org.junit.Assert;
import org.junit.Test;

public class UTestQuoteSafeRowBase {

    @Test
    public void missingTrailingColumnIsReportedAsMissing() {
        // Header has five columns, the row only four: the last column is missing.
        Row row = new QuoteSafeRowBase("chrN\t0\t2\ty", 5);
        Assert.assertEquals("y", row.colAsString(3).toString());
        GorDataException e = Assert.assertThrows(GorDataException.class, () -> row.colAsString(4));
        Assert.assertTrue(e.getMessage(), e.getMessage().contains("Column 4 does not exist"));
    }

    @Test
    public void emptyTrailingColumnIsReadAsEmpty() {
        Row row = new QuoteSafeRowBase("chrN\t0\t2\t", 4);
        Assert.assertEquals("", row.colAsString(3).toString());
    }
}
