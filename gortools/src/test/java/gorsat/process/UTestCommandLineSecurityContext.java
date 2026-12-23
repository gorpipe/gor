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

import org.gorpipe.base.security.BundledCredentials;
import org.gorpipe.base.security.Credentials;
import org.gorpipe.base.security.LocalCredentialsTestSupport;
import org.gorpipe.gor.cli.GorExecCLI;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import picocli.CommandLine;

import java.nio.file.Path;
import java.util.List;

public class UTestCommandLineSecurityContext {

    @Before
    public void setUp() {
        String cwd = Path.of("").toAbsolutePath().getFileName().toString();
        LocalCredentialsTestSupport.install("{\"credentials\": ["
                + entry("project-bucket", "Project", "some_project") + ","
                + entry("cwd-bucket", "Project", cwd) + "]}");
    }

    @After
    public void tearDown() {
        LocalCredentialsTestSupport.reset();
        System.clearProperty(CommandLineSecurityContext.PROPERTY);
    }

    @Test
    public void projectIsTheNameOfTheProjectRoot() {
        for (String root : new String[]{"/projects/some_project", "/projects/some_project/"}) {
            Assert.assertEquals("project-bucket", bucket(CommandLineSecurityContext.get(null, root)));
        }
        Assert.assertEquals("", CommandLineSecurityContext.get(null, "/projects/other_project"));
        Assert.assertEquals("", CommandLineSecurityContext.get(null, "/"));
    }

    @Test
    public void defaultProjectRootIsTheWorkingFolder() {
        Assert.assertEquals("cwd-bucket", bucket(CommandLineSecurityContext.get(null, "")));
    }

    @Test
    public void relativeProjectRootGivesTheNameOfTheFolder() {
        String cwd = Path.of("").toAbsolutePath().getFileName().toString();
        for (String root : new String[]{".", "./", "../" + cwd, "src/.."}) {
            Assert.assertEquals(root, "cwd-bucket", bucket(CommandLineSecurityContext.get(null, root)));
        }
    }

    @Test
    public void userIsTheOsUser() {
        LocalCredentialsTestSupport.install("{\"credentials\": ["
                + entry("user-bucket", "User", System.getProperty("user.name")) + "]}");
        Assert.assertEquals("user-bucket", bucket(CommandLineSecurityContext.get("", "/projects/p")));
    }

    @Test
    public void optionIsUsedBeforeTheSystemProperty() {
        System.setProperty(CommandLineSecurityContext.PROPERTY, "from-property");
        for (boolean local : new boolean[]{true, false}) {
            if (!local) LocalCredentialsTestSupport.reset();
            Assert.assertEquals("from-option", CommandLineSecurityContext.get("from-option", "/projects/other"));
            Assert.assertEquals("from-property", CommandLineSecurityContext.get("", "/projects/other"));
            Assert.assertEquals("from-property", CommandLineSecurityContext.get(null, "/projects/other"));
        }
    }

    @Test
    public void commandRunWithinAQueryUsesOnlyTheQuerysContext() {
        // EXEC creates the CLI with the default constructor, in the services too.
        System.setProperty(CommandLineSecurityContext.PROPERTY, "of-the-process");
        GorExecCLI cli = new GorExecCLI();
        new CommandLine(cli).parseArgs("-p", "/projects/some_project");
        Assert.assertEquals("", cli.getSecurityContext());
    }

    private static String bucket(String context) {
        List<Credentials> creds = BundledCredentials.fromSecurityContext(context).getCredentialsForService("s3data");
        Assert.assertEquals(1, creds.size());
        return creds.get(0).getLookupKey();
    }

    private static String entry(String bucket, String ownerType, String ownerId) {
        return "{\"service\": \"s3data\", \"lookup_key\": \"" + bucket + "\", \"owner_type\": \"" + ownerType + "\","
                + " \"owner_id\": \"" + ownerId + "\", \"credential_attributes\": {\"key\": \"k\", \"secret\": \"s\"}}";
    }
}
