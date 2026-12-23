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

package org.gorpipe.s3.shared;

import org.gorpipe.base.config.ConfigManager;
import org.gorpipe.base.security.Credentials;
import org.gorpipe.base.security.BundledCredentials;
import org.gorpipe.base.security.LocalCredentials;
import org.gorpipe.base.security.LocalCredentialsTestSupport;
import org.gorpipe.gor.driver.DataSource;
import org.gorpipe.gor.driver.meta.SourceReference;
import org.gorpipe.gor.driver.meta.SourceReferenceBuilder;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.contrib.java.lang.system.EnvironmentVariables;

import java.io.IOException;

/**
 * s3data resolves with the deployment's own credentials (ENGKNOW-4537) when the security context has none.
 */
public class UTestS3SharedLocalCredentials {

    @Rule
    public final EnvironmentVariables environmentVariables = new EnvironmentVariables();

    @Before
    public void setUp() {
        // Fallback triggers call to exists (which needs mock or actual backend), turn that off.
        environmentVariables.set("GOR_S3_SHARED_USE_FALLBACK", "false");
        ConfigManager.clearPrefixConfigCache();
    }

    @After
    public void tearDown() {
        LocalCredentialsTestSupport.reset();
    }

    @Test
    public void eachProjectResolvesToItsOwnBucket() throws IOException {
        LocalCredentialsTestSupport.install("{\"credentials\": ["
                + entry("system_bucket", "\"System\"") + ","
                + entry("project_bucket", "\"Project\", \"owner_id\": \"some_project\"") + "]}");

        Assert.assertEquals("s3://project_bucket/projects/some_project/user_data/a/a.gor",
                resolve("some_project").getFullPath());
        Assert.assertEquals("s3://system_bucket/projects/other_project/user_data/a/a.gor",
                resolve("other_project").getFullPath());
    }

    @Test
    public void anotherProjectsCredentialsAreNotUsed() throws IOException {
        LocalCredentialsTestSupport.install("{\"credentials\": ["
                + entry("project_bucket", "\"Project\", \"owner_id\": \"some_project\"") + "]}");

        Assert.assertNull("no credentials, no source", resolve("other_project"));
    }

    @Test
    public void entryWithoutOwnerTypeIsForTheSystem() throws IOException {
        LocalCredentialsTestSupport.install("{\"credentials\": ["
                + entry("system_bucket", "null") + ","
                + entry("project_bucket", "\"Project\", \"owner_id\": \"some_project\"") + "]}");

        Assert.assertEquals("s3://project_bucket/projects/some_project/user_data/a/a.gor",
                resolve("some_project").getFullPath());
        Assert.assertEquals("s3://system_bucket/projects/other_project/user_data/a/a.gor",
                resolve("other_project").getFullPath());
    }

    @Test
    public void contextEntryWithoutOwnerTypeIsForTheSystem() throws IOException {
        String context = new BundledCredentials.Builder().addCredentials(new Credentials.Builder().service("s3data")
                .lookupKey("context_bucket").set(Credentials.Attr.KEY, "k").set(Credentials.Attr.SECRET, "s")
                .build()).build().addToSecurityContext("");
        LocalCredentialsTestSupport.install("{\"credentials\": ["
                + entry("project_bucket", "\"Project\", \"owner_id\": \"some_project\"") + "]}");

        Assert.assertEquals("s3://project_bucket/projects/some_project/user_data/a/a.gor",
                resolve(context, "some_project").getFullPath());
        Assert.assertEquals("s3://context_bucket/projects/other_project/user_data/a/a.gor",
                resolve(context, "other_project").getFullPath());
    }

    @Test
    public void theContextsBucketIsUsedWhenBothHaveOneForTheProject() throws IOException {
        // Several names: the order must not depend on them.
        for (String name : new String[]{"a", "b", "c", "d", "e", "f"}) {
            String context = new BundledCredentials.Builder().addCredentials(new Credentials.Builder().service("s3data")
                    .lookupKey("context_" + name).ownerType(Credentials.OwnerType.Project).ownerId("some_project")
                    .set(Credentials.Attr.KEY, "k").set(Credentials.Attr.SECRET, "s").build()).build().addToSecurityContext("");
            LocalCredentialsTestSupport.install("{\"credentials\": ["
                    + entry("local_" + name, "\"Project\", \"owner_id\": \"some_project\"") + "]}");

            Assert.assertEquals("s3://context_" + name + "/projects/some_project/user_data/a/a.gor",
                    resolve(context, "some_project").getFullPath());
        }
    }

    private static DataSource resolve(String project) throws IOException {
        return resolve("", project);
    }

    private static DataSource resolve(String context, String project) throws IOException {
        S3SharedSourceProvider provider = new S3ProjectDataSourceProvider();
        SourceReference sourceReference = new SourceReferenceBuilder(provider.getSharedUrlPrefix() + "user_data/a.gor")
                .commonRoot("projects/" + project)
                .securityContext(LocalCredentials.addToSecurityContext(context, project, "joe"))
                .build();
        return provider.resolveDataSource(sourceReference);
    }

    private static String entry(String bucket, String owner) {
        return "{\"service\": \"s3data\", \"lookup_key\": \"" + bucket + "\", \"owner_type\": " + owner + ","
                + " \"credential_attributes\": {\"key\": \"localkey\", \"secret\": \"localsecret\"}}";
    }
}
