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
import org.gorpipe.base.security.BundledCredentials;
import org.gorpipe.base.security.Credentials;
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
    public void resolvesWithLocalCredentialsWhenTheContextHasNone() throws IOException {
        LocalCredentialsTestSupport.install(bundle("s3data", "local_bucket"));

        DataSource source = resolve("");

        Assert.assertNotNull("Source should be resolved", source);
        Assert.assertEquals("s3://local_bucket/projects/some_project/user_data/a/a.gor", source.getFullPath());
    }

    @Test
    public void contextCredentialsWinOverLocal() throws IOException {
        LocalCredentialsTestSupport.install(bundle("s3data", "local_bucket"));

        DataSource source = resolve(contextWith("s3data", "context_bucket"));

        Assert.assertNotNull("Source should be resolved", source);
        Assert.assertEquals("s3://context_bucket/projects/some_project/user_data/a/a.gor", source.getFullPath());
    }

    @Test
    public void localCredentialsForAnotherServiceAreNotUsed() throws IOException {
        LocalCredentialsTestSupport.install(bundle("s3", "local_bucket"));

        Assert.assertNull("No s3data credentials: no source, as before", resolve(""));
    }

    @Test
    public void withoutAnyCredentialsNothingResolvesAsBefore() throws IOException {
        Assert.assertNull(resolve(""));
    }

    private static DataSource resolve(String securityContext) throws IOException {
        S3SharedSourceProvider provider = new S3ProjectDataSourceProvider();
        SourceReference sourceReference = new SourceReferenceBuilder(provider.getSharedUrlPrefix() + "user_data/a.gor")
                .commonRoot("projects/some_project")
                .securityContext(securityContext)
                .build();
        return provider.resolveDataSource(sourceReference);
    }

    private static String contextWith(String service, String bucket) {
        Credentials creds = new Credentials.Builder().service(service).lookupKey(bucket)
                .ownerType(Credentials.OwnerType.System).ownerId("some_env")
                .set("key", "dummykey")
                .set("secret", "dummysecret")
                .build();
        return new BundledCredentials.Builder().addCredentials(creds).build().addToSecurityContext("");
    }

    private static String bundle(String service, String bucket) {
        return "{\"credentials\": [{\"service\": \"" + service + "\", \"lookup_key\": \"" + bucket + "\","
                + " \"owner_type\": \"System\", \"owner_id\": \"some_env\","
                + " \"credential_attributes\": {\"key\": \"localkey\", \"secret\": \"localsecret\"}}]}";
    }
}
