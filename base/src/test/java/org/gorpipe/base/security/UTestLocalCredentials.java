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
        Assert.assertTrue(select(local).isEmpty());
    }

    @Test
    public void loadsBundleFromFile() throws IOException {
        Path file = writeFile(bundle(cred("s3data", "bucket-a", "key-a", "secret-a")));
        LocalCredentials local = new LocalCredentials(file, null, Duration.ofSeconds(60), clock::get);

        Credentials cred = only(select(local), "s3data");
        Assert.assertEquals("bucket-a", cred.getLookupKey());
        Assert.assertEquals("key-a", cred.get(Credentials.Attr.KEY));
        Assert.assertEquals("secret-a", cred.get(Credentials.Attr.SECRET));
    }

    @Test
    public void loadsBundleFromJson() {
        LocalCredentials local = new LocalCredentials(null, bundle(cred("s3data", "bucket-a", "key-a", "secret-a")),
                Duration.ofSeconds(60), clock::get);

        Assert.assertEquals("key-a", only(select(local), "s3data").get(Credentials.Attr.KEY));
    }

    @Test
    public void fileWinsOverJsonForTheSameTypeOfOwner() throws IOException {
        Path file = writeFile(bundle(cred("s3data", "bucket-file", "key-file", "secret-file")));
        String json = bundle(cred("s3data", "bucket-env", "key-env", "secret-env"),
                cred("s3", "bucket-s3", "key-s3", "secret-s3"));
        LocalCredentials local = new LocalCredentials(file, json, Duration.ofSeconds(60), clock::get);

        // The file's s3data entry replaces the env's s3data entry (not added next to it) ...
        Assert.assertEquals("bucket-file", only(select(local), "s3data").getLookupKey());
        // ... and services the file does not have still come from the env.
        Assert.assertEquals("key-s3", only(select(local), "s3").get(Credentials.Attr.KEY));
    }

    @Test
    public void fileAndJsonAreCombinedByOwner() throws IOException {
        Path file = writeFile(bundle(owned("Project", "project_b", "s3data", "file-b", "k"),
                cred("s3data", "file-sys", "k", "s")));
        LocalCredentials local = new LocalCredentials(file, bundle(owned("Project", "project_a", "s3data", "env-a", "k"),
                owned("Project", "project_b", "s3data", "env-b", "k")), Duration.ofSeconds(60), clock::get);

        Assert.assertEquals("env project before file system", "env-a", mostSpecific(local.select("project_a", "joe", null)));
        Assert.assertEquals("the file on a tie", "file-b", mostSpecific(local.select("project_b", "joe", null)));
        Assert.assertEquals("file-sys", mostSpecific(local.select("project_c", "joe", null)));
    }

    private static String mostSpecific(BundledCredentials bundle) {
        return bundle.getCredentialsForService("s3data").stream()
                .min(java.util.Comparator.comparing(Credentials::ownerTypeOrSystem)).orElseThrow().getLookupKey();
    }

    @Test
    public void badJsonGivesNoCredentials() {
        LocalCredentials local = new LocalCredentials(null, "{not json", Duration.ofSeconds(60), clock::get);
        Assert.assertTrue(select(local).isEmpty());
    }

    @Test
    public void missingFileGivesNoCredentialsAndIsPickedUpWhenItAppears() throws IOException {
        Path file = tmp.getRoot().toPath().resolve("not-yet.json");
        LocalCredentials local = new LocalCredentials(file, null, Duration.ofSeconds(60), clock::get);
        Assert.assertTrue(select(local).isEmpty());

        Files.writeString(file, bundle(cred("s3data", "bucket-a", "key-a", "secret-a")));
        advance(Duration.ofSeconds(61));

        Assert.assertEquals("key-a", only(select(local), "s3data").get(Credentials.Attr.KEY));
    }

    @Test
    public void processInstanceReadsTheFileNamedInGorConfig() throws IOException {
        Path file = writeFile(bundle(cred("s3data", "bucket-a", "key-a", "secret-a")));
        System.setProperty(LocalCredentials.FILE_PROPERTY, file.toString());
        try {
            LocalCredentials.install(null);
            Assert.assertEquals("key-a", only(LocalCredentials.get(null, null, null), "s3data").get(Credentials.Attr.KEY));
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
        Assert.assertEquals("key-old", only(select(local), "s3data").get(Credentials.Attr.KEY));

        Files.writeString(file, bundle(cred("s3data", "bucket-a", "key-new", "secret-new")));

        advance(Duration.ofSeconds(30));
        Assert.assertEquals("not checked before the interval", "key-old",
                only(select(local), "s3data").get(Credentials.Attr.KEY));

        advance(Duration.ofSeconds(31));
        Assert.assertEquals("key-new", only(select(local), "s3data").get(Credentials.Attr.KEY));
    }

    @Test
    public void brokenFileKeepsTheLastGoodCredentials() throws IOException {
        Path file = writeFile(bundle(cred("s3data", "bucket-a", "key-good", "secret-good")));
        LocalCredentials local = new LocalCredentials(file, null, Duration.ofSeconds(60), clock::get);

        Files.writeString(file, "{\"credentials\": [ half written");
        advance(Duration.ofSeconds(61));
        Assert.assertEquals("key-good", only(select(local), "s3data").get(Credentials.Attr.KEY));

        Files.delete(file);
        advance(Duration.ofSeconds(61));
        Assert.assertEquals("key-good", only(select(local), "s3data").get(Credentials.Attr.KEY));

        Files.writeString(file, bundle(cred("s3data", "bucket-a", "key-fixed", "secret-fixed")));
        advance(Duration.ofSeconds(61));
        Assert.assertEquals("key-fixed", only(select(local), "s3data").get(Credentials.Attr.KEY));
    }

    // --- who an entry is for ----------------------------------------------------------------------------------

    @Test
    public void projectCredentialsAreOnlyForThatProject() {
        LocalCredentials local = local(owned("Project", "project_a", "s3data", "bucket-a", "key-a"));

        Assert.assertEquals("bucket-a", only(local.select("project_a", "joe", null), "s3data").getLookupKey());
        Assert.assertTrue(local.select("project_b", "joe", null).isEmpty());
        Assert.assertTrue("exact match", local.select("PROJECT_A", "joe", null).isEmpty());
        Assert.assertTrue(local.select(null, "joe", null).isEmpty());
        Assert.assertTrue("a user named as the project", local.select("other", "project_a", null).isEmpty());
    }

    @Test
    public void userCredentialsAreOnlyForThatUser() {
        LocalCredentials local = local(owned("User", "joe", "s3data", "bucket-joe", "key-joe"));

        Assert.assertEquals("bucket-joe", only(local.select("project_a", "joe", null), "s3data").getLookupKey());
        Assert.assertTrue(local.select("project_a", "ann", null).isEmpty());
        Assert.assertTrue(local.select("project_a", null, null).isEmpty());
        Assert.assertTrue(local.select("project_a", "", null).isEmpty());
    }

    @Test
    public void organizationCredentialsAreOnlyForThatOrganization() {
        LocalCredentials local = local(owned("Organization", "7", "s3data", "bucket-org", "key-org"));

        Assert.assertEquals("bucket-org", only(local.select("project_a", "joe", "7"), "s3data").getLookupKey());
        Assert.assertTrue(local.select("project_a", "joe", "8").isEmpty());
        Assert.assertTrue(local.select("project_a", "joe", null).isEmpty());
    }

    @Test
    public void systemCredentialsAreForEveryone() {
        LocalCredentials local = local(cred("s3data", "bucket-sys", "key-sys", "secret-sys"));

        Assert.assertEquals("bucket-sys", only(local.select("project_a", "joe", null), "s3data").getLookupKey());
        Assert.assertEquals("bucket-sys", only(local.select(null, null, null), "s3data").getLookupKey());
    }

    @Test
    public void sameLookupKeyUsesTheMostSpecificOwnerWhateverTheOrder() {
        String system = cred("s3", "shared", "key-sys", "secret");
        String project = owned("Project", "project_a", "s3", "shared", "key-project");
        String user = owned("User", "joe", "s3", "shared", "key-joe");
        for (String[] order : new String[][]{{system, project, user}, {user, project, system}, {project, user, system}}) {
            LocalCredentials local = local(order);
            Assert.assertEquals("key-joe", key(local.select("project_a", "joe", null), "s3", "shared"));
            Assert.assertEquals("key-project", key(local.select("project_a", "ann", null), "s3", "shared"));
            Assert.assertEquals("key-sys", key(local.select("project_b", "ann", null), "s3", "shared"));
        }
    }

    @Test
    public void defaultCredentialsAreScopedToo() {
        String json = "{\"credentials\": [" + owned("Project", "project_a", "s3", null, "key-project") + "],"
                + " \"default_credentials\": [" + cred("s3", null, "key-sys", "secret") + "]}";
        LocalCredentials local = new LocalCredentials(null, json, Duration.ofSeconds(60), clock::get);

        // An entry with no lookup key is a default, as from the CSA credentials service.
        Assert.assertEquals("key-project", key(local.select("project_a", "joe", null), "s3", "any"));
        Assert.assertEquals("key-sys", key(local.select("project_b", "joe", null), "s3", "any"));
    }

    @Test
    public void entryIsNotUsedAfterItExpires() {
        String expired = cred("s3data", "bucket-a", "key-a", "secret-a")
                .replaceFirst("\\{", "{\"expires\": \"2001-01-01T00:00:00Z\", ");
        Assert.assertTrue(local(expired).select("project_a", "joe", null).isEmpty());
    }

    @Test
    public void ownerIdIsRequiredExceptForSystem() {
        String noOwner = "{\"credentials\": [{\"service\": \"s3data\", \"owner_type\": \"Project\","
                + " \"credential_attributes\": {\"key\": \"k\"}}]}";
        try {
            LocalCredentials.parse(noOwner);
            Assert.fail("Expected an invalid bundle");
        } catch (LocalCredentials.InvalidBundleException e) {
            Assert.assertTrue(e.getMessage(), e.getMessage().contains("credentials[0].owner_id"));
        }
    }

    // --- adding to a security context -------------------------------------------------------------------------

    @Test
    public void addsTheCredentialsOfTheProjectToAContext() {
        installLocal(owned("Project", "project_a", "s3data", "bucket-a", "key-a"));

        for (String context : new String[]{null, "", " -Z 'dbscope=project_id#int#5'"}) {
            BundledCredentials creds = BundledCredentials.fromSecurityContext(
                    LocalCredentials.addToSecurityContext(context, "project_a", "joe"));
            Assert.assertEquals("bucket-a", only(creds, "s3data").getLookupKey());
        }
    }

    @Test
    public void contextIsUnchangedWhenThereIsNothingToAdd() {
        installLocal(owned("Project", "project_a", "s3data", "bucket-a", "key-a"));

        Assert.assertNull(LocalCredentials.addToSecurityContext(null, "project_b", "joe"));
        Assert.assertEquals("abc", LocalCredentials.addToSecurityContext("abc", "project_b", "joe"));
    }

    @Test
    public void contextIsCombinedByOwner() {
        installLocal(owned("Project", "project_a", "s3data", "bucket-local", "key-local"),
                cred("s3", "bucket-s3", "key-s3", "secret-s3"));
        String context = " -Z 'dbscope=project_id#int#5" + contextWith(
                owned("Project", "project_a", "s3data", "bucket-ctx", "key-ctx")) + "'";

        String result = LocalCredentials.addToSecurityContext(context, "project_a", "joe");

        BundledCredentials creds = BundledCredentials.fromSecurityContext(result);
        Assert.assertEquals("bucket-ctx", only(creds, "s3data").getLookupKey());
        Assert.assertEquals("key-s3", only(creds, "s3").get(Credentials.Attr.KEY));
        Assert.assertTrue(result, result.startsWith(" -Z 'dbscope=project_id#int#5|||cred_bundle="));
        Assert.assertTrue("quote kept", result.endsWith("'"));
    }

    @Test
    public void localCredentialsOfAMoreSpecificOwnerWinOverTheContext() {
        installLocal(owned("Project", "project_a", "s3", "shared", "key-local"));
        String context = contextWith(cred("s3", "shared", "key-ctx", "secret-ctx"));

        Assert.assertEquals("key-local", key(BundledCredentials.fromSecurityContext(
                LocalCredentials.addToSecurityContext(context, "project_a", "joe")), "s3", "shared"));
        Assert.assertEquals("key-ctx", key(BundledCredentials.fromSecurityContext(
                LocalCredentials.addToSecurityContext(context, "project_b", "joe")), "s3", "shared"));
    }

    @Test
    public void credentialsOfTheContextAreSelectedByOwnerToo() {
        LocalCredentials.install(LocalCredentials.none());
        // In both orders: the entries have the same lookup key, and only one can be kept.
        for (String context : new String[]{
                rawContext(owned("Project", "project_a", "s3", "shared", "key-a"), owned("Project", "project_b", "s3", "shared", "key-b"), owned("User", "ann", "s3", "shared", "key-ann")),
                rawContext(owned("User", "ann", "s3", "shared", "key-ann"), owned("Project", "project_b", "s3", "shared", "key-b"), owned("Project", "project_a", "s3", "shared", "key-a"))}) {
            Assert.assertEquals("key-a", key(selected(context, "project_a", "joe"), "s3", "shared"));
            Assert.assertEquals("key-b", key(selected(context, "project_b", "joe"), "s3", "shared"));
            Assert.assertEquals("key-ann", key(selected(context, "project_a", "ann"), "s3", "shared"));
            Assert.assertTrue(selected(context, "project_c", "joe").isEmpty());
        }
    }

    @Test
    public void systemCredentialsOfTheContextAreForEveryone() {
        String context = rawContext(cred("s3data", "bucket-ctx", "key-ctx", "secret-ctx"));
        LocalCredentials.install(LocalCredentials.none());

        Assert.assertSame(context, LocalCredentials.addToSecurityContext(context, "project_a", "joe"));
    }

    private static BundledCredentials selected(String context, String project, String user) {
        return BundledCredentials.fromSecurityContext(LocalCredentials.addToSecurityContext(context, project, user));
    }

    private static String rawContext(String... creds) {
        String json = "{\"credentials\": [" + String.join(",", creds) + "]}";
        return "cred_bundle=" + java.util.Base64.getUrlEncoder().encodeToString(json.getBytes());
    }

    @Test
    public void securityContextIsReadWithoutLocalCredentials() {
        installLocal(cred("s3data", "bucket-local", "key-local", "secret-local"));

        // Nothing says who the request is for there.
        Assert.assertTrue(BundledCredentials.fromSecurityContext("").isEmpty());
    }

    // --- combining two sources --------------------------------------------------------------------------------

    @Test
    public void mostSpecificOwnerWinsAcrossSources() {
        BundledCredentials csa = bundled(cred("s3", "shared", "key-csa-sys", "secret"));
        BundledCredentials local = bundled(owned("Project", "project_a", "s3", "shared", "key-local-project"));

        Assert.assertEquals("key-local-project", key(BundledCredentials.combineByOwner(csa, local), "s3", "shared"));
        Assert.assertEquals("key-local-project", key(BundledCredentials.combineByOwner(local, csa), "s3", "shared"));
    }

    @Test
    public void firstSourceWinsForTheSameTypeOfOwner() {
        BundledCredentials csa = bundled(cred("s3data", "bucket-csa", "key-csa", "secret"));
        BundledCredentials local = bundled(cred("s3data", "bucket-local", "key-local", "secret"),
                cred("s3", "bucket-s3", "key-s3", "secret"));

        BundledCredentials combined = BundledCredentials.combineByOwner(csa, local);

        // Not both: s3data picks one per service and could not tell them apart.
        Assert.assertEquals("bucket-csa", only(combined, "s3data").getLookupKey());
        Assert.assertEquals("bucket-s3", only(combined, "s3").getLookupKey());
    }

    @Test
    public void combiningWithNothingGivesTheOther() {
        BundledCredentials some = bundled(cred("s3data", "b", "k", "s"));
        Assert.assertSame(some, BundledCredentials.combineByOwner(some, null));
        Assert.assertSame(some, BundledCredentials.combineByOwner(null, some));
        Assert.assertNull(BundledCredentials.combineByOwner(null, null));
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
        LocalCredentials.install(local(creds));
    }

    private LocalCredentials local(String... creds) {
        return new LocalCredentials(null, bundle(creds), Duration.ofSeconds(60), clock::get);
    }

    private static BundledCredentials select(LocalCredentials local) {
        return local.select("some_project", "some_user", null);
    }

    private static BundledCredentials bundled(String... creds) {
        return new BundledCredentials.Builder().addCredentials(LocalCredentials.parse(bundle(creds)).stream()
                .map(LocalCredentials.Entry::credentials).toArray(Credentials[]::new)).build();
    }

    private static String contextWith(String... creds) {
        return bundled(creds).addToSecurityContext("");
    }

    private static String key(BundledCredentials bundle, String service, String lookupKey) {
        return bundle.getCredentials(service, lookupKey).get(0).get(Credentials.Attr.KEY);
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

    private static String owned(String ownerType, String ownerId, String service, String lookupKey, String key) {
        return cred(service, lookupKey, key, "secret").replace("\"owner_type\": \"System\"",
                "\"owner_type\": \"" + ownerType + "\", \"owner_id\": \"" + ownerId + "\"");
    }
}
