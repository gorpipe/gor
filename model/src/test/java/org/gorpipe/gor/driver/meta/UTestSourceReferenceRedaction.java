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

package org.gorpipe.gor.driver.meta;

import org.gorpipe.gor.model.DbCredentials;
import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class UTestSourceReferenceRedaction {

    private static final String SECRET = "s3cr3tSENTINEL";

    @Test
    public void toStringHidesSecurityContextAndSignedUrl() {
        SourceReference ref = new SourceReference("https://b/x.gorz?X-Amz-Signature=" + SECRET,
                "dbscope=project_id#int#1|||cred_bundle=" + SECRET, null, null, null, false);
        String s = ref.toString();
        assertFalse("secret in SourceReference.toString", s.contains(SECRET));
        assertTrue(s, s.contains("https://b/x.gorz"));
    }

    @Test
    public void dbCredentialsToStringHidesPassword() {
        String s = new DbCredentials("rda", "jdbc:postgresql://db/gor?password=" + SECRET, "gor", SECRET, "org.postgresql.Driver").toString();
        assertFalse("password in DbCredentials.toString", s.contains(SECRET));
        assertTrue(s, s.contains("jdbc:postgresql://db/gor"));
    }
}
