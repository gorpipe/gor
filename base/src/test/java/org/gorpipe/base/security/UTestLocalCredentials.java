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

import org.junit.After;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

public class UTestLocalCredentials {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private final AtomicLong clock = new AtomicLong(0);

    @After
    public void tearDown() {
        LocalCredentials.install(LocalCredentials.none());
    }

    // --- loading ----------------------------------------------------------------------------------------------

    @Test
    public void nothingConfiguredGivesNoCredentials() {
        LocalCredentials local = LocalCredentials.none();
        Assert.assertTrue(local.current().services().isEmpty());
    }

    @Test
    public void loadsBundleFromFile() throws IOException {
        Path file = writeFile(bundle(cred("s3data", "bucket-a", "key-a", "secret-a")));
        LocalCredentials local = new LocalCredentials(file, null, Duration.ofSeconds(60), clock::get);

        Credentials cred = only(local.current(), "s3data");
        Assert.assertEquals("bucket-a", cred.getLookupKey());
        Assert.assertEquals("key-a", cred.get(Credentials.Attr.KEY));
        Assert.assertEquals("secret-a", cred.get(Credentials.Attr.SECRET));
    }

    @Test
    public void loadsBundleFromJson() {
        LocalCredentials local = new LocalCredentials(null, bundle(cred("s3data", "bucket-a", "key-a", "secret-a")),
                Duration.ofSeconds(60), clock::get);

        Assert.assertEquals("key-a", only(local.current(), "s3data").get(Credentials.Attr.KEY));
    }

    @Test
    public void fileOverridesJsonPerService() throws IOException {
        Path file = writeFile(bundle(cred("s3data", "bucket-file", "key-file", "secret-file")));
        String json = bundle(cred("s3data", "bucket-env", "key-env", "secret-env"),
                cred("s3", "bucket-s3", "key-s3", "secret-s3"));
        LocalCredentials local = new LocalCredentials(file, json, Duration.ofSeconds(60), clock::get);

        // The file's s3data entry replaces the env's s3data entry (not added next to it) ...
        Assert.assertEquals("bucket-file", only(local.current(), "s3data").getLookupKey());
        // ... and services the file does not have still come from the env.
        Assert.assertEquals("key-s3", only(local.current(), "s3").get(Credentials.Attr.KEY));
    }

    @Test
    public void badJsonGivesNoCredentials() {
        LocalCredentials local = new LocalCredentials(null, "{not json", Duration.ofSeconds(60), clock::get);
        Assert.assertTrue(local.current().services().isEmpty());
    }

    @Test
    public void missingFileGivesNoCredentialsAndIsPickedUpWhenItAppears() throws IOException {
        Path file = tmp.getRoot().toPath().resolve("not-yet.json");
        LocalCredentials local = new LocalCredentials(file, null, Duration.ofSeconds(60), clock::get);
        Assert.assertTrue(local.current().services().isEmpty());

        Files.writeString(file, bundle(cred("s3data", "bucket-a", "key-a", "secret-a")));
        advance(Duration.ofSeconds(61));

        Assert.assertEquals("key-a", only(local.current(), "s3data").get(Credentials.Attr.KEY));
    }

    @Test
    public void processInstanceReadsTheFileNamedInGorConfig() throws IOException {
        Path file = writeFile(bundle(cred("s3data", "bucket-a", "key-a", "secret-a")));
        System.setProperty(LocalCredentials.FILE_PROPERTY, file.toString());
        try {
            LocalCredentials.install(null);
            Assert.assertEquals("key-a", only(LocalCredentials.get(), "s3data").get(Credentials.Attr.KEY));
        } finally {
            System.clearProperty(LocalCredentials.FILE_PROPERTY);
        }
    }

    @Test
    public void invalidEntryNamesTheFieldButNeverAValue() {
        String json = "{\"credentials\": [" + cred("s3data", "bucket-a", "key-a", "secret-a") + ","
                + " {\"service\": \"s3\", \"owner_type\": \"system\", \"credential_attributes\": {\"secret\": \"s3cr3t\"}}]}";
        try {
            LocalCredentials.parse(json);
            Assert.fail("Expected an invalid bundle");
        } catch (LocalCredentials.InvalidBundleException e) {
            Assert.assertTrue(e.getMessage(), e.getMessage().contains("credentials[1].owner_type"));
            Assert.assertFalse(e.getMessage(), e.getMessage().contains("s3cr3t"));
            Assert.assertFalse(e.getMessage(), e.getMessage().contains("system"));
        }
    }

    @Test
    public void entryWithoutAttributesIsInvalid() {
        try {
            LocalCredentials.parse("{\"credentials\": [{\"service\": \"s3data\", \"lookup_key\": \"b\"}]}");
            Assert.fail("Expected an invalid bundle");
        } catch (LocalCredentials.InvalidBundleException e) {
            Assert.assertTrue(e.getMessage(), e.getMessage().contains("credentials[0].credential_attributes"));
        }
    }

    // --- rotation ---------------------------------------------------------------------------------------------

    @Test
    public void changedFileIsReloadedAfterTheInterval() throws IOException {
        Path file = writeFile(bundle(cred("s3data", "bucket-a", "key-old", "secret-old")));
        LocalCredentials local = new LocalCredentials(file, null, Duration.ofSeconds(60), clock::get);
        Assert.assertEquals("key-old", only(local.current(), "s3data").get(Credentials.Attr.KEY));

        Files.writeString(file, bundle(cred("s3data", "bucket-a", "key-new", "secret-new")));

        advance(Duration.ofSeconds(30));
        Assert.assertEquals("not checked before the interval", "key-old",
                only(local.current(), "s3data").get(Credentials.Attr.KEY));

        advance(Duration.ofSeconds(31));
        Assert.assertEquals("key-new", only(local.current(), "s3data").get(Credentials.Attr.KEY));
    }

    @Test
    public void unchangedFileKeepsTheSameBundle() throws IOException {
        Path file = writeFile(bundle(cred("s3data", "bucket-a", "key-a", "secret-a")));
        LocalCredentials local = new LocalCredentials(file, null, Duration.ofSeconds(60), clock::get);
        BundledCredentials first = local.current();

        advance(Duration.ofSeconds(61));

        Assert.assertSame(first, local.current());
    }

    @Test
    public void brokenFileKeepsTheLastGoodCredentials() throws IOException {
        Path file = writeFile(bundle(cred("s3data", "bucket-a", "key-good", "secret-good")));
        LocalCredentials local = new LocalCredentials(file, null, Duration.ofSeconds(60), clock::get);

        Files.writeString(file, "{\"credentials\": [ half written");
        advance(Duration.ofSeconds(61));
        Assert.assertEquals("key-good", only(local.current(), "s3data").get(Credentials.Attr.KEY));

        Files.delete(file);
        advance(Duration.ofSeconds(61));
        Assert.assertEquals("key-good", only(local.current(), "s3data").get(Credentials.Attr.KEY));

        Files.writeString(file, bundle(cred("s3data", "bucket-a", "key-fixed", "secret-fixed")));
        advance(Duration.ofSeconds(61));
        Assert.assertEquals("key-fixed", only(local.current(), "s3data").get(Credentials.Attr.KEY));
    }

    // --- precedence in fromSecurityContext --------------------------------------------------------------------

    @Test
    public void securityContextWithoutCredentialsFallsBackToLocal() {
        installLocal(cred("s3data", "bucket-local", "key-local", "secret-local"));

        BundledCredentials creds = BundledCredentials.fromSecurityContext("");

        Assert.assertEquals("bucket-local", only(creds, "s3data").getLookupKey());
    }

    @Test
    public void securityContextCredentialsWinPerService() {
        installLocal(cred("s3data", "bucket-local", "key-local", "secret-local"),
                cred("s3", "bucket-s3", "key-s3", "secret-s3"));
        String context = contextWith(cred("s3data", "bucket-ctx", "key-ctx", "secret-ctx"));

        BundledCredentials creds = BundledCredentials.fromSecurityContext(context);

        // s3data comes only from the context: the local s3data entry is not added next to it, as s3data picks one
        // credential per service and uses its lookup key as the bucket.
        Assert.assertEquals("bucket-ctx", only(creds, "s3data").getLookupKey());
        // s3 is not in the context, so it falls back to local.
        Assert.assertEquals("key-s3", only(creds, "s3").get(Credentials.Attr.KEY));
    }

    @Test
    public void localDefaultIsNotUsedForAServiceTheContextHas() {
        installLocalDefault(cred("s3", null, "key-local-default", "secret-local-default"));
        String context = contextWith(cred("s3", "bucket-ctx", "key-ctx", "secret-ctx"));

        List<Credentials> creds = BundledCredentials.fromSecurityContext(context).getCredentials("s3", "bucket-ctx");

        Assert.assertEquals(1, creds.size());
        Assert.assertEquals("key-ctx", creds.get(0).get(Credentials.Attr.KEY));
    }

    @Test
    public void noLocalCredentialsLeavesSecurityContextAsIs() {
        String context = contextWith(cred("s3data", "bucket-ctx", "key-ctx", "secret-ctx"));

        Assert.assertEquals(BundledCredentials.parseSecurityContext(context),
                BundledCredentials.fromSecurityContext(context));
        Assert.assertTrue(BundledCredentials.fromSecurityContext("").services().isEmpty());
    }

    @Test
    public void addToSecurityContextDoesNotCarryLocalCredentials() {
        installLocal(cred("s3data", "bucket-local", "key-local", "secret-local"));
        BundledCredentials request = new BundledCredentials.Builder()
                .addCredentials(credentials(cred("s3", "bucket-req", "key-req", "secret-req"))).build();

        String context = request.addToSecurityContext("");

        BundledCredentials carried = BundledCredentials.parseSecurityContext(context);
        Assert.assertEquals(java.util.Set.of("s3"), carried.services());
        Assert.assertFalse(context.contains(java.util.Base64.getUrlEncoder()
                .encodeToString("key-local".getBytes(StandardCharsets.UTF_8))));
    }

    @Test
    public void addToSecurityContextOfAContextWithoutCredentialsCarriesNoLocalCredentials() {
        installLocal(cred("s3data", "bucket-local", "key-local", "secret-local"));

        String context = BundledCredentials.emptyCredentials().addToSecurityContext("-u user");

        Assert.assertTrue(BundledCredentials.parseSecurityContext(context).services().isEmpty());
    }

    // --- helpers ----------------------------------------------------------------------------------------------

    private void advance(Duration d) {
        clock.addAndGet(d.toNanos());
    }

    private Path writeFile(String content) throws IOException {
        Path file = tmp.newFile("credentials.json").toPath();
        Files.writeString(file, content);
        return file;
    }

    private void installLocal(String... creds) {
        LocalCredentials.install(new LocalCredentials(null, bundle(creds), Duration.ofSeconds(60), clock::get));
    }

    private void installLocalDefault(String cred) {
        String json = "{\"credentials\": [], \"default_credentials\": [" + cred + "]}";
        LocalCredentials.install(new LocalCredentials(null, json, Duration.ofSeconds(60), clock::get));
    }

    private static String contextWith(String... creds) {
        return new BundledCredentials.Builder().addCredentials(credentials(creds)).build().addToSecurityContext("");
    }

    private static Credentials[] credentials(String... creds) {
        BundledCredentials bundle = LocalCredentials.parse(bundle(creds));
        return bundle.services().stream()
                .flatMap(s -> bundle.getCredentialsForService(s).stream())
                .toArray(Credentials[]::new);
    }

    private static Credentials only(BundledCredentials bundle, String service) {
        List<Credentials> creds = bundle.getCredentialsForService(service);
        Assert.assertEquals("credentials for " + service, 1, creds.size());
        return creds.get(0);
    }

    private static String bundle(String... creds) {
        return "{\"credentials\": [" + String.join(",", creds) + "]}";
    }

    private static String cred(String service, String lookupKey, String key, String secret) {
        return "{\"service\": \"" + service + "\","
                + (lookupKey != null ? " \"lookup_key\": \"" + lookupKey + "\"," : "")
                + " \"owner_type\": \"System\","
                + " \"credential_attributes\": {\"key\": \"" + key + "\", \"secret\": \"" + secret + "\","
                + " \"api_endpoint\": \"https://objectstorage.example.com\"}}";
    }
}
