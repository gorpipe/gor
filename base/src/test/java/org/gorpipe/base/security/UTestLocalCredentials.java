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
import java.util.List;

public class UTestLocalCredentials {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @After
    public void tearDown() {
        LocalCredentials.install(NONE);
    }

    // --- loading ----------------------------------------------------------------------------------------------

    @Test
    public void nothingConfiguredGivesNoCredentials() {
        LocalCredentials local = NONE;
        Assert.assertTrue(select(local).isEmpty());
    }

    @Test
    public void loadsBundleFromFile() throws IOException {
        Path file = writeFile(bundle(cred("s3data", "bucket-a", "key-a", "secret-a")));
        LocalCredentials local = new LocalCredentials(file.toString(), null, 0);

        Credentials cred = only(select(local), "s3data");
        Assert.assertEquals("bucket-a", cred.getLookupKey());
        Assert.assertEquals("key-a", cred.get(Credentials.Attr.KEY));
        Assert.assertEquals("secret-a", cred.get(Credentials.Attr.SECRET));
    }

    @Test
    public void loadsBundleFromJson() {
        LocalCredentials local = new LocalCredentials(null, bundle(cred("s3data", "bucket-a", "key-a", "secret-a")), 0);

        Assert.assertEquals("key-a", only(select(local), "s3data").get(Credentials.Attr.KEY));
    }

    @Test
    public void fileWinsOverJsonForTheSameTypeOfOwner() throws IOException {
        Path file = writeFile(bundle(cred("s3data", "bucket-file", "key-file", "secret-file")));
        String json = bundle(cred("s3data", "bucket-env", "key-env", "secret-env"),
                cred("s3", "bucket-s3", "key-s3", "secret-s3"));
        LocalCredentials local = new LocalCredentials(file.toString(), json, 0);

        // Both buckets are there, s3data uses the file's ...
        Assert.assertEquals("bucket-file", mostSpecific(select(local)));
        Assert.assertEquals("key-env", key(select(local), "s3data", "bucket-env"));
        // ... and services the file does not have still come from the env.
        Assert.assertEquals("key-s3", only(select(local), "s3").get(Credentials.Attr.KEY));
    }

    @Test
    public void fileAndJsonAreCombinedByOwner() throws IOException {
        Path file = writeFile(bundle(owned("Project", "project_b", "s3data", "file-b", "k"),
                cred("s3data", "file-sys", "k", "s")));
        LocalCredentials local = new LocalCredentials(file.toString(), bundle(owned("Project", "project_a", "s3data", "env-a", "k"),
                owned("Project", "project_b", "s3data", "env-b", "k")), 0);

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
        LocalCredentials local = new LocalCredentials(null, "{not json", 0);
        Assert.assertTrue(select(local).isEmpty());
    }

    @Test
    public void missingFileGivesNoCredentialsAndIsPickedUpWhenItAppears() throws IOException {
        Path file = tmp.getRoot().toPath().resolve("not-yet.json");
        LocalCredentials local = new LocalCredentials(file.toString(), null, 0);
        Assert.assertTrue(select(local).isEmpty());

        Files.writeString(file, bundle(cred("s3data", "bucket-a", "key-a", "secret-a")));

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
    public void oneInvalidEntryMakesTheWholeSourceInvalid() {
        String good = cred("s3data", "bucket-a", "key-a", "secret-a");
        for (String bad : new String[]{"{\"service\": \"s3\", \"lookup_key\": \"b\"}", "{\"credential_attributes\": {}}",
                good.replace("System", "system"), "7"}) {
            Assert.assertTrue(bad, select(local(good, bad)).isEmpty());
        }
        Assert.assertTrue(select(new LocalCredentials(null, "null", 0)).isEmpty());
    }

    // --- rotation ---------------------------------------------------------------------------------------------

    @Test
    public void changedFileIsReloadedAfterTheInterval() throws IOException {
        Path file = writeFile(bundle(cred("s3data", "bucket-a", "key-old", "secret-old")));
        LocalCredentials always = new LocalCredentials(file.toString(), null, 0);
        LocalCredentials hourly = new LocalCredentials(file.toString(), null, 3_600_000);
        Assert.assertEquals("key-old", only(select(always), "s3data").get(Credentials.Attr.KEY));
        Assert.assertEquals("key-old", only(select(hourly), "s3data").get(Credentials.Attr.KEY));

        Files.writeString(file, bundle(cred("s3data", "bucket-a", "key-new", "secret-new")));

        Assert.assertEquals("key-new", only(select(always), "s3data").get(Credentials.Attr.KEY));
        Assert.assertEquals("key-old", only(select(hourly), "s3data").get(Credentials.Attr.KEY));
    }

    @Test
    public void brokenFileKeepsTheLastGoodCredentials() throws IOException {
        Path file = writeFile(bundle(cred("s3data", "bucket-a", "key-good", "secret-good")));
        LocalCredentials local = new LocalCredentials(file.toString(), null, 0);
        Assert.assertEquals("key-good", only(select(local), "s3data").get(Credentials.Attr.KEY));

        Files.writeString(file, "{\"credentials\": [ half written");
        Assert.assertEquals("key-good", only(select(local), "s3data").get(Credentials.Attr.KEY));

        Files.delete(file);
        Assert.assertEquals("key-good", only(select(local), "s3data").get(Credentials.Attr.KEY));

        Files.writeString(file, bundle(cred("s3data", "bucket-a", "key-fixed", "secret-fixed")));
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
        LocalCredentials local = new LocalCredentials(null, json, 0);

        // An entry with no lookup key is a default, as from the CSA credentials service.
        Assert.assertEquals("key-project", key(local.select("project_a", "joe", null), "s3", "any"));
        Assert.assertEquals("key-sys", key(local.select("project_b", "joe", null), "s3", "any"));
    }

    @Test
    public void entryWithoutOwnerIdIsForNobodyUnlessSystem() {
        String noId = cred("s3data", "bucket-a", "key-a", "secret-a").replace("System", "Project");
        Assert.assertTrue(local(noId).select(null, "joe", null).isEmpty());
        Assert.assertTrue(local(noId).select("null", "joe", null).isEmpty());
        Assert.assertEquals("bucket-a", only(select(local(noId.replace("\"owner_type\": \"Project\",", ""))), "s3data").getLookupKey());
    }

    @Test
    public void entryIsNotUsedAfterItExpires() {
        String expired = cred("s3data", "bucket-a", "key-a", "secret-a")
                .replaceFirst("\\{", "{\"expires\": \"2001-01-01T00:00:00Z\", ");
        Assert.assertTrue(local(expired).select("project_a", "joe", null).isEmpty());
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
        Assert.assertEquals("bucket-ctx", mostSpecific(creds));
        Assert.assertEquals("key-local", key(creds, "s3data", "bucket-local"));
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
    public void credentialsOfTheContextAreNotSelectedByName() {
        // As from the CSA credentials service, which has selected them: the owner ids are database ids.
        String context = rawContext(owned("Project", "123", "s3", "bucket-project", "key-project"),
                owned("User", "45", "s3", "bucket-user", "key-user"),
                owned("Organization", "6", "s3", "bucket-org", "key-org"));

        LocalCredentials.install(NONE);
        Assert.assertSame(context, LocalCredentials.addToSecurityContext(context, "project_a", "joe"));

        installLocal(owned("Project", "project_a", "s3", "bucket-local", "key-local"));
        BundledCredentials creds = BundledCredentials.fromSecurityContext(
                LocalCredentials.addToSecurityContext(context, "project_a", "joe"));
        Assert.assertEquals("key-project", key(creds, "s3", "bucket-project"));
        Assert.assertEquals("key-user", key(creds, "s3", "bucket-user"));
        Assert.assertEquals("key-org", key(creds, "s3", "bucket-org"));
        Assert.assertEquals("key-local", key(creds, "s3", "bucket-local"));
    }

    private static String rawContext(String... creds) {
        String json = "{\"credentials\": [" + String.join(",", creds) + "]}";
        return "cred_bundle=" + java.util.Base64.getUrlEncoder().encodeToString(json.getBytes());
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
    public void differentBucketsOfTheSameTypeOfOwnerAreAllKept() {
        for (String service : new String[]{"s3", "s3data"}) {
            BundledCredentials x = bundled(owned("Project", "project_a", service, "bucket-x", "key-x"));
            BundledCredentials y = bundled(owned("Project", "project_a", service, "bucket-y", "key-y"));

            BundledCredentials combined = BundledCredentials.combineByOwner(x, y);
            Assert.assertEquals("key-x", key(combined, service, "bucket-x"));
            Assert.assertEquals("key-y", key(combined, service, "bucket-y"));

            // In the order of the sources, also once in a security context.
            Assert.assertEquals(List.of("bucket-x", "bucket-y"), buckets(combined, service));
            Assert.assertEquals(List.of("bucket-y", "bucket-x"), buckets(BundledCredentials.combineByOwner(y, x), service));
        }
    }

    @Test
    public void firstSourceWinsForTheSameBucketAndTypeOfOwner() {
        BundledCredentials csa = bundled(cred("s3", "shared", "key-csa", "secret"));
        BundledCredentials local = bundled(cred("s3", "shared", "key-local", "secret"));

        Assert.assertEquals("key-csa", key(BundledCredentials.combineByOwner(csa, local), "s3", "shared"));
        Assert.assertEquals("key-local", key(BundledCredentials.combineByOwner(local, csa), "s3", "shared"));
    }

    @Test
    public void firstSourceWinsATieAlsoWhenTheSecondReplacedItsLessSpecificBucket() {
        BundledCredentials csa = bundled(cred("s3data", "bucket-x", "key-csa-x", "secret"),
                owned("Project", "123", "s3data", "bucket-y", "key-csa-y"));
        BundledCredentials local = bundled(owned("Project", "project_a", "s3data", "bucket-x", "key-local-x"));

        BundledCredentials combined = BundledCredentials.combineByOwner(csa, local);
        Assert.assertEquals("key-local-x", key(combined, "s3data", "bucket-x"));
        // Both are now the project's: s3data takes the first, which must be CSA's.
        Assert.assertEquals(List.of("bucket-y", "bucket-x"), buckets(combined, "s3data"));
        Assert.assertEquals("bucket-y", mostSpecific(combined));
    }

    private static List<String> buckets(BundledCredentials bundle, String service) {
        return BundledCredentials.fromSecurityContext(bundle.addToSecurityContext("")).getCredentialsForService(service)
                .stream().map(Credentials::getLookupKey).toList();
    }

    @Test
    public void combiningWithNothingGivesTheOther() {
        BundledCredentials some = bundled(cred("s3data", "b", "k", "s"));
        Assert.assertSame(some, BundledCredentials.combineByOwner(some, null));
        Assert.assertSame(some, BundledCredentials.combineByOwner(null, some));
        Assert.assertNull(BundledCredentials.combineByOwner(null, null));
    }

    // --- helpers ----------------------------------------------------------------------------------------------

    private static final LocalCredentials NONE = new LocalCredentials(null, null, 0);

    private Path writeFile(String content) throws IOException {
        Path file = tmp.newFile("credentials.json").toPath();
        Files.writeString(file, content);
        return file;
    }

    private void installLocal(String... creds) {
        LocalCredentials.install(local(creds));
    }

    private LocalCredentials local(String... creds) {
        return new LocalCredentials(null, bundle(creds), 0);
    }

    private static BundledCredentials select(LocalCredentials local) {
        return local.select("some_project", "some_user", null);
    }

    private static BundledCredentials bundled(String... creds) {
        return BundledCredentials.fromSecurityContext(rawContext(creds));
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
