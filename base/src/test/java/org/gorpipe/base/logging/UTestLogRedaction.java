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

package org.gorpipe.base.logging;

import org.junit.Test;

import static org.junit.Assert.*;

public class UTestLogRedaction {

    private static final String SECRET = "s3cr3tSENTINEL";

    @Test
    public void withoutUserInfoOrQueryRemovesUserInfoQueryAndFragment() {
        assertEquals("https://<redacted>@host:5432/db", LogRedaction.withoutUserInfoOrQuery("https://user:" + SECRET + "@host:5432/db"));
        assertEquals("https://bucket.s3.amazonaws.com/a/b.gorz?<redacted>",
                LogRedaction.withoutUserInfoOrQuery("https://bucket.s3.amazonaws.com/a/b.gorz?X-Amz-Signature=" + SECRET + "&X-Amz-Expires=60"));
        assertEquals("redis://<redacted>@redis:6379", LogRedaction.withoutUserInfoOrQuery("redis://:" + SECRET + "@redis:6379"));
    }

    @Test
    public void withoutUserInfoOrQueryKeepsPlainPathsAndUrlsWithoutSecrets() {
        assertEquals("/mnt/data/file.gorz", LogRedaction.withoutUserInfoOrQuery("/mnt/data/file.gorz"));
        assertEquals("s3://bucket/path/file.gorz", LogRedaction.withoutUserInfoOrQuery("s3://bucket/path/file.gorz"));
        assertEquals("Reading s3://bucket/x.gor failed", LogRedaction.withoutUserInfoOrQuery("Reading s3://bucket/x.gor failed"));
        assertNull(LogRedaction.withoutUserInfoOrQuery(null));
    }

    @Test
    public void withoutUserInfoOrQueryRedactsEveryUrlInText() {
        String redacted = LogRedaction.withoutUserInfoOrQuery("from https://a/x?sig=" + SECRET + " to https://u:" + SECRET + "@b/y");
        assertFalse(redacted.contains(SECRET));
        assertTrue(redacted.contains("https://a/x?<redacted>"));
        assertTrue(redacted.contains("https://<redacted>@b/y"));
    }

    @Test
    public void safeConnectionUrlRedactsPasswords() {
        assertEquals("jdbc:postgresql://db:5432/gor?user=gor&password=<redacted>&ssl=true",
                LogRedaction.safeConnectionUrl("jdbc:postgresql://db:5432/gor?user=gor&password=" + SECRET + "&ssl=true"));
        assertEquals("jdbc:postgresql://<redacted>@db/gor",
                LogRedaction.safeConnectionUrl("jdbc:postgresql://gor:" + SECRET + "@db/gor"));
        assertEquals("jdbc:oracle:thin:<redacted>@db:1521/x",
                LogRedaction.safeConnectionUrl("jdbc:oracle:thin:gor/" + SECRET + "@db:1521/x"));
        assertEquals("jdbc:sqlserver://db;user=gor;password=<redacted>",
                LogRedaction.safeConnectionUrl("jdbc:sqlserver://db;user=gor;password=" + SECRET));
        assertEquals("jdbc:postgresql://db:5432/gor", LogRedaction.safeConnectionUrl("jdbc:postgresql://db:5432/gor"));
    }

    @Test
    public void scrubRedactsCredentialBundlesTokensAndSessionKeys() {
        String ctx = "dbscope=project_id#int#10|||cred_bundle=" + SECRET + "|||other=1";
        assertEquals("dbscope=project_id#int#10|||cred_bundle=<redacted>|||other=1", LogRedaction.scrub(ctx));

        String json = "{\"type\":\"platform\",\"access-token\":\"" + SECRET + "\",\"user\":\"u\"}";
        String redactedJson = LogRedaction.scrub(json);
        assertFalse(redactedJson.contains(SECRET));
        assertTrue(redactedJson.contains("\"user\":\"u\""));
        assertEquals("{\"lookup_key\":\"bucket\"}", LogRedaction.scrub("{\"lookup_key\":\"bucket\"}"));

        String msg = "Error:  Session key (" + SECRET + ") contains invalid security policy";
        assertEquals("Error:  Session key (<redacted>) contains invalid security policy", LogRedaction.scrub(msg));
    }

    @Test
    public void credentialsToStringHidesAttributeValues() {
        var creds = new org.gorpipe.base.security.Credentials("s3", "bucket",
                org.gorpipe.base.security.Credentials.OwnerType.System, "", null, false,
                java.util.Map.of("key", "AKIA_ID", "secret", SECRET));
        String s = creds.toString();
        assertFalse("credential secret in toString", s.contains(SECRET));
        assertTrue(s, s.contains("secret"));
    }

    @Test
    public void gorExceptionMessagesAreRedacted() {
        var e = new org.gorpipe.exceptions.GorResourceException(
                "Failed reading https://b/x.gorz?X-Amz-Signature=" + SECRET, "https://b/x.gorz?sig=" + SECRET);
        assertFalse("signed url in exception message", e.getMessage().contains(SECRET));
        var s = new org.gorpipe.exceptions.GorSystemException(
                "Error:  Session key (" + SECRET + ") contains invalid security policy", null);
        assertFalse("session key in exception message", s.getMessage().contains(SECRET));
        assertEquals("plain message", new org.gorpipe.exceptions.GorSystemException("plain message", null).getMessage());
    }

    @Test
    public void gorExceptionCauseChainIsRedacted() {
        java.io.IOException io = new java.io.FileNotFoundException(
                "Server returned HTTP response code: 403 for URL: https://b/x.gorz?X-Amz-Signature=" + SECRET);
        var e = org.gorpipe.exceptions.GorResourceException.fromIOException(io, "https://b/x.gorz");
        assertTrue("cause type is kept", e.getCause() instanceof java.io.FileNotFoundException);
        assertFalse("signed url in cause message", e.getCause().getMessage().contains(SECRET));
        assertArrayEquals(io.getStackTrace(), e.getCause().getStackTrace());

        var nested = new org.gorpipe.exceptions.GorSystemException("outer",
                new RuntimeException("wrapper", new java.io.IOException("password=" + SECRET)));
        for (Throwable t = nested; t != null; t = t.getCause()) {
            assertFalse("secret in nested cause message", String.valueOf(t.getMessage()).contains(SECRET));
        }
    }

    /** Stands in for SDK exceptions (e.g. OCI BmcException) that callers tell apart by type and fields. */
    static class StatefulException extends RuntimeException {
        final int status;
        StatefulException(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    @Test
    public void causeWithStateIsNeverReplaced() {
        var sdk = new StatefulException(404, "Not found, see https://docs.example/x?page=" + SECRET);
        var wrapped = new java.util.concurrent.ExecutionException(sdk);
        var e = new org.gorpipe.exceptions.GorResourceException("Failed to load metadata", "oci://b/x", wrapped);
        // The wrapper's own message quotes the cause, so it is rebuilt (same type); the stateful cause is kept as is.
        assertEquals(java.util.concurrent.ExecutionException.class, e.getCause().getClass());
        assertSame("cause with extra state is kept", sdk, e.getCause().getCause());

        var sql = new java.sql.SQLException("password=" + SECRET, "28P01", 0);
        var e2 = new org.gorpipe.exceptions.GorSystemException("db", sql);
        assertSame("SQLException keeps SQLState", sql, e2.getCause());
    }

    @Test
    public void safeConnectionUrlPasswordWithSeparatorsIsRedactedWhole() {
        assertEquals("jdbc:postgresql://db/q?password=<redacted>",
                LogRedaction.safeConnectionUrl("jdbc:postgresql://db/q?password=prefix;" + SECRET));
        assertEquals("jdbc:postgresql://db/q?user=u&password=<redacted>&ssl=true",
                LogRedaction.safeConnectionUrl("jdbc:postgresql://db/q?user=u&password=a;" + SECRET + "&ssl=true"));
        assertEquals("jdbc:sqlserver://db;user=u;password=<redacted>;encrypt=true",
                LogRedaction.safeConnectionUrl("jdbc:sqlserver://db;user=u;password={a;" + SECRET + "};encrypt=true"));
    }

    @Test(timeout = 60_000)
    public void urlRegexesRunInLinearTime() {
        for (String attack : new String[] {"ba".repeat(200_000) + "://", "a://".repeat(100_000),
                "a://b".repeat(50_000) + "@", "s3://x/".repeat(50_000) + "@h", "session key (".repeat(30_000),
                ":thin:".repeat(50_000), "?password=".repeat(40_000), "a://b ".repeat(200_000),
                ":thin:x ".repeat(100_000), "a://b:1/c ".repeat(100_000), "a://x,".repeat(100_000) + "@h",
                "\"" + "token".repeat(40_000), "\"token\":\"".repeat(30_000), "\"token\":\"" + "\\\"".repeat(100_000),
                ";password={".repeat(40_000), ";password={" + "}}".repeat(100_000),
                "a://b:1/c/".repeat(50_000), "a://b:1/c/".repeat(50_000) + "@h", "a://b:1/c,".repeat(50_000) + "@h",
                "secret_".repeat(50_000), "a-token.".repeat(50_000), "a-token".repeat(50_000) + "=",
                "token ".repeat(60_000), "a.sig-".repeat(60_000)}) {
            // Each call on these 200-600 KB inputs takes well under 100 ms; a quadratic path takes seconds.
            for (java.util.function.UnaryOperator<String> f : java.util.List.<java.util.function.UnaryOperator<String>>of(
                    LogRedaction::withoutUserInfoOrQuery, LogRedaction::scrub, LogRedaction::safeConnectionUrl)) {
                long start = System.nanoTime();
                f.apply(attack);
                long ms = (System.nanoTime() - start) / 1_000_000;
                assertTrue("took " + ms + " ms on input of " + attack.length() + " chars", ms < 1000);
            }
        }
    }

    private static void assertChainHasNoSecret(String what, Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            assertFalse(what + ": secret in " + t.getClass().getName(), String.valueOf(t.getMessage()).contains(SECRET));
        }
    }

    @Test
    public void causesBehindWrappersAreRedacted() {
        var signed = new java.io.IOException("403 for URL: https://b/x?X-Amz-Signature=" + SECRET);
        var e = new org.gorpipe.exceptions.GorResourceException("Failed", "https://b/x",
                new java.util.concurrent.ExecutionException(signed));
        assertEquals("wrapper type is kept", java.util.concurrent.ExecutionException.class, e.getCause().getClass());
        assertTrue(e.getCause().getCause() instanceof java.io.IOException);
        assertChainHasNoSecret("ExecutionException", e);

        var c = new org.gorpipe.exceptions.GorSystemException("Failed",
                new java.util.concurrent.CompletionException(new java.io.IOException("password=" + SECRET)));
        assertTrue(c.getCause() instanceof java.util.concurrent.CompletionException);
        assertChainHasNoSecret("CompletionException", c);

        var g = new org.gorpipe.exceptions.GorSystemException("Failed",
                new com.google.common.util.concurrent.UncheckedExecutionException(new java.io.IOException("password=" + SECRET)));
        assertEquals(com.google.common.util.concurrent.UncheckedExecutionException.class, g.getCause().getClass());
        assertChainHasNoSecret("UncheckedExecutionException", g);

        var u = new org.gorpipe.exceptions.GorSystemException("Failed",
                new java.io.UncheckedIOException(new java.io.IOException("password=" + SECRET)));
        assertTrue(u.getCause() instanceof java.io.UncheckedIOException);
        assertChainHasNoSecret("UncheckedIOException", u);
    }

    @Test
    public void scrubbedRedactsEveryThrowable() {
        var sql = new java.sql.SQLTransientException("Connection to jdbc:postgresql://db/q?password=" + SECRET + " failed");
        Throwable logged = LogRedaction.scrubbed(new RuntimeException("wrap", sql));
        assertChainHasNoSecret("scrubbed", logged);
        assertTrue(logged.getCause().getMessage().startsWith(java.sql.SQLTransientException.class.getName()));
        assertArrayEquals(sql.getStackTrace(), logged.getCause().getStackTrace());
        var clean = new java.io.IOException("Connection refused");
        assertSame(clean, LogRedaction.scrubbed(clean));
    }

    @Test
    public void unclosedQuoteIsRedacted() {
        assertFalse(LogRedaction.scrub("token='" + SECRET + " next").contains(SECRET));
    }

    @Test
    public void sessionKeyIsRedactedUnderTurkishLocale() {
        java.util.Locale previous = java.util.Locale.getDefault();
        try {
            java.util.Locale.setDefault(java.util.Locale.forLanguageTag("tr-TR"));
            assertFalse(LogRedaction.scrub("SESSION KEY (" + SECRET + ") is invalid").contains(SECRET));
        } finally {
            java.util.Locale.setDefault(previous);
        }
    }

    @Test
    public void resourceExceptionKeepsUriButPrintsItRedacted() {
        String uri = "https://b/x.gorz?sig=" + SECRET;
        var e = new org.gorpipe.exceptions.GorResourceException("Failed", uri);
        assertEquals("getUri is used as a path (bucket/key split, local file checks)", uri, e.getUri());
        assertFalse("secret in message", e.getMessage().contains(SECRET));
        assertFalse("secret in gorExceptionToString",
                org.gorpipe.exceptions.ExceptionUtilities.gorExceptionToString(e).contains(SECRET));
        assertFalse("secret in gorExceptionToJson",
                org.gorpipe.exceptions.ExceptionUtilities.gorExceptionToJson(e).contains(SECRET));
    }

    @Test
    public void objectPathsWithAtSignAreKept() {
        for (String path : new String[] {"s3://bkt/sample@v2/x.gorz", "s3://bucket/users/john@example.com/file.gor",
                "file:///home/a@b/x.gor", "https://host/p@x/y"}) {
            assertEquals(path, LogRedaction.withoutUserInfoOrQuery(path));
            assertEquals(path, LogRedaction.scrub(path));
        }
    }

    @Test
    public void userInfoAndQueryAreSeparated() {
        assertEquals("https://<redacted>@host/p?<redacted>",
                LogRedaction.withoutUserInfoOrQuery("https://u:" + SECRET + "@host/p?x=john@example.com"));
        assertEquals("https://b/x?<redacted>", LogRedaction.withoutUserInfoOrQuery("https://b/x?sig=a@" + SECRET));
        assertEquals("https://<redacted>@host/x", LogRedaction.scrub("https://u:p://" + SECRET + "@host/x"));
    }

    @Test
    public void wrapperWithSecretInOwnMessageIsRedacted() {
        var wrapped = new java.util.concurrent.ExecutionException(
                "load https://b/x?X-Amz-Signature=" + SECRET + " failed", new java.io.IOException("timeout"));
        var e = new org.gorpipe.exceptions.GorSystemException("Failed", wrapped);
        assertEquals(java.util.concurrent.ExecutionException.class, e.getCause().getClass());
        assertChainHasNoSecret("ExecutionException message", e);
    }

    @Test
    public void passwordParametersWithPrefixOrSuffixAreRedacted() {
        for (String url : new String[] {
                "jdbc:postgresql://db/gor?user=u&sslpassword=" + SECRET + "&password=P",
                "jdbc:sqlserver://db;user=u;trustStorePassword=" + SECRET + ";encrypt=true",
                "jdbc:mysql://db/gor?user=u&password1=" + SECRET}) {
            String out = LogRedaction.safeConnectionUrl(url);
            assertFalse(out, out.contains(SECRET));
            assertTrue(out, out.startsWith(url.substring(0, url.indexOf(SECRET) - 1).replaceAll("[^=]*$", "")));
        }
    }

    @Test
    public void userInfoAndPasswordParametersAreRedactedTogether() {
        // An '@' inside a password parameter, and a password parameter inside user info.
        assertFalse(LogRedaction.safeConnectionUrl("jdbc:postgresql://db/q?password=prefix@" + SECRET).contains(SECRET));
        assertFalse(LogRedaction.safeConnectionUrl("jdbc:postgresql://user:" + SECRET + "?password=x@db/q").contains(SECRET));
        assertFalse(LogRedaction.withoutUserInfoOrQuery("redis://:" + SECRET + "?x@host/0").contains(SECRET));
        assertFalse(LogRedaction.scrub("https://u:" + SECRET + "?token=x@host/p").contains(SECRET));
        assertFalse(LogRedaction.safeConnectionUrl("jdbc:oracle:thin:user/ab//" + SECRET + "@db-host:1521:orcl").contains(SECRET));
    }

    @Test
    public void userInfoWithReservedCharactersIsRedacted() {
        for (String pw : new String[] {"pa/" + SECRET, "pa@" + SECRET, "pa?" + SECRET, "pa#" + SECRET, "a/b?c@" + SECRET}) {
            String jdbc = LogRedaction.safeConnectionUrl("jdbc:postgresql://u:" + pw + "@db:5432/gor");
            assertFalse("safeConnectionUrl", jdbc.contains(SECRET));
            assertTrue(jdbc, jdbc.endsWith("@db:5432/gor"));
            String redis = LogRedaction.withoutUserInfoOrQuery("redis://:" + pw + "@host:6379/0");
            assertFalse("url", redis.contains(SECRET));
            if (!pw.contains("?") && !pw.contains("#")) {
                // A '?' or '#' in the password may be the query start, so the rest goes as well.
                assertTrue(redis, redis.endsWith("@host:6379/0"));
            }
            assertFalse("text", LogRedaction.scrub("connect to s3://k:" + pw + "@bucket/x failed").contains(SECRET));
        }
        assertFalse(LogRedaction.withoutUserInfoOrQuery("redis://:p@" + SECRET + "@h1,h2/0").contains(SECRET));
        assertFalse(LogRedaction.safeConnectionUrl("jdbc:oracle:thin:u/pa@" + SECRET + "@db:1521:orcl").contains(SECRET));
        assertFalse(LogRedaction.safeConnectionUrl("jdbc:oracle:thin:u/" + SECRET + "@//db:1521/svc").contains(SECRET));
        String pq = LogRedaction.safeConnectionUrl("jdbc:postgresql://db/q?password=prefix@" + SECRET);
        assertFalse(pq, pq.contains(SECRET));
        assertTrue(pq, pq.startsWith("jdbc:postgresql://db/q?password="));
        assertFalse(LogRedaction.withoutUserInfoOrQuery("https://b/x?sig=a@" + SECRET).contains(SECRET));
        assertFalse(LogRedaction.withoutUserInfoOrQuery("https://b/x#a@" + SECRET).contains(SECRET));
        String azure = "jdbc:postgresql://db:5432/q?user=admin@server&ssl=true";
        assertEquals(azure, LogRedaction.safeConnectionUrl(azure));
    }

    /**
     * Every connection-string shape against passwords built from reserved characters, with the secret both after
     * and before them: nothing of the secret may survive. Shapes that cannot hold a character unescaped skip it.
     */
    @Test
    public void passwordMatrixLeavesNoSecret() {
        String[][] templates = {
                {"redis://:{P}@host:6379/0", ""},
                {"s3://k:{P}@bucket/x.gorz", ""},
                {"jdbc:postgresql://u:{P}@db:5432/gor", ""},
                {"jdbc:oracle:thin:u/{P}@db:1521:orcl", ""},
                {"jdbc:oracle:thin:u/{P}@//db:1521/svc", ""},
                {"jdbc:postgresql://db/gor?user=u&password={P}&ssl=true", "&"},
                {"jdbc:postgresql://db/gor?password={P}", "&"},
                {"jdbc:postgresql://db/gor?user=u&sslpassword={P}&password=x", "&"},
                {"jdbc:sqlserver://db;user=u;password={P};encrypt=true", ";&"},
                {"a://h1/x,https://u:{P}@h2/y", ""},
                {"a://h1,https://u:{P}@h2/y", ""},
                {"jdbc:oracle:thin:@tcps://db:1522/svc?oracle.net.wallet_password={P}", "&"},
                {"jdbc:postgresql://db/gor?user=u&javax.net.ssl.trustStorePassword={P}", "&"},
                {"jdbc:mysql://db/gor?ssl-password={P}", "&"},
                {"jdbc:sqlserver://db;user=u;key-store.password={P};encrypt=true", ";&"},
                {"failed to open s3://k:{P}@bucket/x.gorz: denied", ""},
        };
        java.util.List<String> passwords = new java.util.ArrayList<>();
        for (char c : "/?#@:;&=".toCharArray()) {
            for (String prefix : new String[] {"", "pa", "123", "2024/"}) {
                passwords.add(prefix + c + SECRET);
                passwords.add(SECRET + c + prefix + "z");
            }
        }
        passwords.add("a/b?c#d@e:f;g=" + SECRET);
        passwords.add("1:2/" + SECRET);
        passwords.add("p://" + SECRET);
        passwords.add(SECRET + "://x");
        passwords.add("u:p://" + SECRET + "/y");
        passwords.add(SECRET + "/p://x");
        passwords.add("a/p://" + SECRET);
        for (String[] template : templates) {
            for (String password : passwords) {
                if (password.chars().anyMatch(ch -> template[1].indexOf(ch) >= 0)) {
                    continue;
                }
                String text = template[0].replace("{P}", password);
                String shape = template[0] + " with " + password.replace(SECRET, "<S>");
                assertFalse("safeConnectionUrl: " + shape, LogRedaction.safeConnectionUrl(text).contains(SECRET));
                assertFalse("scrub: " + shape, LogRedaction.scrub(text).contains(SECRET));
                if (!template[0].contains(";password=") && !template[0].contains("password={P}")) {
                    assertFalse("withoutUserInfoOrQuery: " + shape,
                            LogRedaction.withoutUserInfoOrQuery(text).contains(SECRET));
                }
            }
        }
    }

    @Test
    public void secretAndTokenParametersWithPrefixAreRedacted() {
        for (String name : new String[] {"client_secret", "clientSecret", "refresh_token", "id_token", "access_token",
                "aws_secret_access_key", "api_key", "apikey", "api-key", "x-api-key", "private_key", "secret", "token"}) {
            assertEquals(name + "=<redacted>&x=1", LogRedaction.scrub(name + "=" + SECRET + "&x=1"));
            assertFalse(name, LogRedaction.safeConnectionUrl("jdbc:x://db/q?" + name + "=a;" + SECRET).contains(SECRET));
        }
    }

    @Test
    public void secretParametersAreFoundInsideLongNamesAndText() {
        assertEquals("a".repeat(100) + ".token=<redacted>", LogRedaction.scrub("a".repeat(100) + ".token=" + SECRET));
        assertEquals("x-sig=<redacted> a,token=<redacted>", LogRedaction.scrub("x-sig=" + SECRET + " a,token=" + SECRET));
        assertEquals("(password=<redacted> url?sig=<redacted>", LogRedaction.scrub("(password=" + SECRET + " url?sig=" + SECRET));
    }

    @Test
    public void jsonSecretsWithEscapedQuotesAreRedacted() {
        assertEquals("{\"password\":\"<redacted>\"}", LogRedaction.scrub("{\"password\":\"ab\\\"" + SECRET + "\"}"));
        assertEquals("{\"key2_secret\":\"<redacted>\",\"a\":\"b\"}",
                LogRedaction.scrub("{\"key2_secret\":\"x\\\\" + SECRET + "\",\"a\":\"b\"}"));
        assertFalse("truncated json", LogRedaction.scrub("{\"token\":\"" + SECRET).contains(SECRET));
    }

    @Test
    public void slashBeforeSchemeInPasswordIsRedacted() {
        assertEquals("https://<redacted>@host/y", LogRedaction.scrub("https://u:" + SECRET + "/p://x@host/y"));
        assertEquals("a://h1:1/x,https://<redacted>@h2/y", LogRedaction.scrub("a://h1:1/x,https://u:" + SECRET + "@h2/y"));
    }

    @Test
    public void bracedPasswordWithEscapedBraceIsRedacted() {
        assertEquals("jdbc:sqlserver://db;password=<redacted>;encrypt=true",
                LogRedaction.safeConnectionUrl("jdbc:sqlserver://db;password={a}}" + SECRET + "};encrypt=true"));
    }

    @Test
    public void plainValuesAreKept() {
        for (String text : new String[] {"s3://bkt/sample@v2/x.gorz", "s3://bucket/users/john@example.com/file.gor",
                "file:///home/a@b/x.gor", "https://host/path/x.gorz", "/mnt/data/a@b/x.gor", "gor #dbsnp# | top 10"}) {
            assertEquals(text, LogRedaction.withoutUserInfoOrQuery(text));
            assertEquals(text, LogRedaction.scrub(text));
        }
        String azure = "jdbc:postgresql://db:5432/q?user=admin@server&ssl=true";
        assertEquals(azure, LogRedaction.safeConnectionUrl(azure));
        assertEquals("jdbc:postgresql://db:5432/gor", LogRedaction.safeConnectionUrl("jdbc:postgresql://db:5432/gor"));
    }

    @Test
    public void causeWithoutSecretIsKept() {
        java.io.IOException io = new java.io.IOException("Connection refused");
        var e = org.gorpipe.exceptions.GorResourceException.fromIOException(io, "https://b/x.gorz");
        assertSame(io, e.getCause());
    }

    @Test
    public void secretParamsAreRedactedWithoutMangling() {
        assertEquals("token=<redacted> next", LogRedaction.scrub("token='" + SECRET + "' next"));
        assertEquals("password=<redacted>;x=1", LogRedaction.scrub("password=\"" + SECRET + "\";x=1"));
        assertEquals("token= next", LogRedaction.scrub("token= next"));
    }

    @Test
    public void scrubLeavesOrdinaryMessagesAlone() {
        String query = "gor x.gor | where x='a=b' and token_count > 2";
        assertEquals(query, LogRedaction.scrub(query));
        assertEquals("Column y not found", LogRedaction.scrub("Column y not found"));
    }

    @Test
    public void describeHidesValue() {
        assertEquals("<redacted>(14 chars)", LogRedaction.describeSecret(SECRET));
        assertEquals("null", LogRedaction.describeSecret(null));
    }
}
