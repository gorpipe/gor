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

package org.gorpipe.base.security;

import org.aeonbits.owner.Config;
import org.gorpipe.base.config.annotations.Documentation;

/**
 * Configuration of the deployment's own credentials, see {@link LocalCredentials}.
 */
public interface LocalCredentialsConfig extends Config {

    @Documentation("File with local credentials (CSA credentials JSON format), each for a user, project, "
            + "organization or the system. Combined per request with those from the credentials service. Empty = none.")
    @Key(LocalCredentials.FILE_PROPERTY)
    @DefaultValue("")
    String file();

    @Documentation("How often (seconds) the credentials file is checked for changes")
    @Key(LocalCredentials.RELOAD_PROPERTY)
    @DefaultValue("" + LocalCredentials.DEFAULT_RELOAD_SECONDS)
    long reloadSeconds();
}
