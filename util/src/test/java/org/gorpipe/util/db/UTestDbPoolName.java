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

package org.gorpipe.util.db;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class UTestDbPoolName {

    @Test
    public void poolNameHoldsNoPassword() {
        String name = Db.poolName("jdbc:postgresql://db/gor?user=u&password=S3NTINEL", "u");
        assertFalse("password in Hikari pool name", name.contains("S3NTINEL"));
        assertTrue(name, name.startsWith("jdbc-postgresql-//db/gor"));
        assertFalse(Db.poolName("jdbc:postgresql://u:S3NTINEL@db/gor", "u").contains("S3NTINEL"));
        assertFalse(Db.poolName("jdbc:postgresql://u:pa/S3NTINEL@db/gor", "u").contains("S3NTINEL"));
        assertEquals("plain url unchanged", "jdbc-postgresql-//db/gor-u", Db.poolName("jdbc:postgresql://db/gor", "u"));
    }
}
