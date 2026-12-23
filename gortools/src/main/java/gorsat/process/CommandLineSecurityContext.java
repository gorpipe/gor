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

package gorsat.process;

import org.gorpipe.base.security.LocalCredentials;

import java.nio.file.Path;

/**
 * The security context of GOR run from the command line.
 */
public final class CommandLineSecurityContext {

    public static final String PROPERTY = "gor.security.context";

    private CommandLineSecurityContext() {
    }

    /**
     * The security context to use: the one given by the user, combined with the {@link LocalCredentials} of the OS user
     * in the project, see {@link LocalCredentials#addToSecurityContext}.  The project is the name of the project root folder, as the drivers that need one (e.g. s3data) take it.
     * <p>
     * Only for the main method of a command line program.  Code that a service also runs (e.g. CLIGorExecutionEngine or
     * the EXEC command) must use the security context of the request.
     *
     * @param option      the value of the program's security context option, null or empty to use the system property
     *                    {@value #PROPERTY}
     * @param projectRoot the project root given by the user, null or empty for the default
     * @return the security context, empty if there is none
     */
    public static String get(String option, String projectRoot) {
        String given = option != null && !option.isEmpty() ? option : System.getProperty(PROPERTY, "");
        if (given.isEmpty() && !LocalCredentials.isConfigured()) {
            return given;
        }
        // Normalized, so that e.g. "." gives the name of the folder.
        Path project = Path.of(GorSessionFactory.updateCommonRoot(projectRoot)).toAbsolutePath().normalize().getFileName();
        return LocalCredentials.addToSecurityContext(given, project != null ? project.toString() : null,
                System.getProperty("user.name"));
    }
}
