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

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Helpers that make values safe to write to logs and exception messages.
 * <p>
 * Secrets reach logs through URLs (user:password@host, signed query strings such as S3 presigned URLs and Azure
 * SAS tokens), JDBC URLs (password=...), security contexts (cred_bundle=...) and session keys. Use these helpers
 * wherever such a value is logged or put into an exception message.
 */
public final class LogRedaction {

    public static final String REDACTED = "<redacted>";

    // scheme://user[:password]@host -> scheme://<redacted>@host
    // Scheme length is bounded and quantifiers are possessive so matching stays linear on any input.
    private static final Pattern URL_USERINFO = Pattern.compile("(?i)\\b([a-z][a-z0-9+.\\-]{0,30}+://)[^/@\\s?#]++@");
    // ?query or #fragment of a URL with a scheme, up to whitespace or a quote.
    private static final Pattern URL_QUERY = Pattern.compile("(?i)(\\b[a-z][a-z0-9+.\\-]{0,30}+://[^\\s?#'\"]*+)[?#][^\\s'\"]*+");
    // password=..., pwd=..., secret=..., token=... parameters (JDBC and other connection strings).
    private static final Pattern SECRET_PARAM = Pattern.compile(
            "(?i)\\b((?:password|passwd|pwd|secret|token|access_token|accesstoken|sig|signature|x-amz-signature|x-amz-security-token)=)(?:'[^']*+'|\"[^\"]*+\"|['\"][^\\s;&]*+|[^;&\\s'\"]++)");
    // Passwords in connection URLs: up to '&' in a query string (so a ';' inside the password is covered), or a
    // {braced} value or up to ';' in ';'-separated parameters (SQL Server style).
    private static final Pattern QUERY_PASSWORD = Pattern.compile("(?i)([?&](?:password|passwd|pwd)=)[^&\\s]*+");
    private static final Pattern SEMICOLON_PASSWORD =
            Pattern.compile("(?i)(;(?:password|passwd|pwd)=)(?:\\{[^}]*+}|[^;\\s]*+)");
    // cred_bundle=<base64>, up to the next ||| separator, whitespace or quote.
    private static final Pattern CRED_BUNDLE = Pattern.compile("(cred_bundle=)[^|\\s'\"]*");
    // JSON fields holding tokens or secrets, e.g. "access-token": "...".
    private static final Pattern JSON_SECRET = Pattern.compile(
            "(?i)(\"[a-z_\\-]*(?:token|secret|password|passwd|private[_\\-]?key|api[_\\-]?key|access[_\\-]?key)[a-z_\\-]*\"\\s*:\\s*\")[^\"]*(\")");
    // Session keys quoted by GorAuthFactory: "Session key (<key>)".
    private static final Pattern SESSION_KEY_IN_PARENS = Pattern.compile("(?i)(session key \\()[^)]*(\\))");

    // Where an authority (and so possibly user info) starts: after scheme:// or after Oracle's jdbc:oracle:thin:.
    private static final Pattern URL_SCHEME = Pattern.compile("(?i)\\b[a-z][a-z0-9+.\\-]{0,30}+://");
    private static final Pattern ORACLE_THIN = Pattern.compile("(?i):thin:");
    // An '@' that ends user info: followed by [//]host[:port] and then the end of the token, a path, query,
    // fragment, ';' parameter, ':' (Oracle sid) or ',' (host list). An '@' inside a query value
    // (?user=admin@server&...) is not followed by one.
    private static final Pattern USERINFO_END = Pattern.compile(
            "@(?://)?(?:\\[[0-9A-Fa-f:.]++]|[A-Za-z0-9._\\-]++)(?::\\d++)?(?=$|[/?#;:,])");

    private LogRedaction() {
    }

    /**
     * Replace the user info of every URL (or Oracle thin connect string) in {@code text}. The password may hold
     * '/', '?', '#' or '@', so the user info runs to the last '@' in the URL token that is followed by a host.
     */
    private static String stripUserInfo(String text, Pattern authorityStart) {
        Matcher start = authorityStart.matcher(text);
        Matcher end = USERINFO_END.matcher(text);
        StringBuilder out = null;
        int copied = 0;
        while (start.find()) {
            int from = start.end();
            if (from < copied) {
                continue;
            }
            int tokenEnd = from;
            while (tokenEnd < text.length() && !Character.isWhitespace(text.charAt(tokenEnd))
                    && text.charAt(tokenEnd) != '\'' && text.charAt(tokenEnd) != '"') {
                tokenEnd++;
            }
            end.region(from, tokenEnd);
            int at = -1;
            while (end.find()) {
                at = end.start();
            }
            if (at >= from) {
                if (out == null) {
                    out = new StringBuilder(text.length());
                }
                out.append(text, copied, from).append(REDACTED);
                copied = at;
            }
        }
        return out == null ? text : out.append(text, copied, text.length()).toString();
    }

    /**
     * Remove user info, query string and fragment from every URL in {@code text}. Text without a URL is returned
     * unchanged, so this is safe to call on plain file paths.
     */
    public static String withoutUserInfoOrQuery(String text) {
        if (text == null || !text.contains("://")) {
            return text;
        }
        // Query and fragment first: an '@' in a query value (?sig=a@b) must not be taken for the end of user info.
        // A password holding '?' or '#' then loses the host as well, which is still safe.
        String result = URL_QUERY.matcher(text).replaceAll("$1?" + REDACTED);
        result = stripUserInfo(result, URL_SCHEME);
        // Fallback for user info the host rule does not recognise (e.g. an unusual host): up to the first '@'.
        return URL_USERINFO.matcher(result).replaceAll("$1" + REDACTED + "@");
    }

    /**
     * Remove user info and password-like parameters from a JDBC or other connection URL, keeping the host,
     * database and non-secret parameters.
     */
    public static String safeConnectionUrl(String text) {
        if (text == null) {
            return null;
        }
        // Password parameters first: an '@' inside one (?password=a@b) must not be taken for the end of user info.
        String result = QUERY_PASSWORD.matcher(text).replaceAll("$1" + REDACTED);
        result = SEMICOLON_PASSWORD.matcher(result).replaceAll("$1" + REDACTED);
        result = SECRET_PARAM.matcher(result).replaceAll("$1" + REDACTED);
        result = stripUserInfo(stripUserInfo(result, URL_SCHEME), ORACLE_THIN);
        result = URL_USERINFO.matcher(result).replaceAll("$1" + REDACTED + "@");
        // jdbc:oracle:thin:user/password@host (fallback)
        return result.replaceAll("(?i)(:thin:)[^@/\\s]*+/[^@\\s]*+@", "$1" + REDACTED + "@");
    }

    /**
     * Redact credentials, tokens and secret parameters from free text such as an exception message or a query.
     * Use for text that may quote a security context, session key or URL.
     */
    public static String scrub(String text) {
        if (text == null || !mayHoldSecret(text)) {
            return text;
        }
        String result = CRED_BUNDLE.matcher(text).replaceAll("$1" + REDACTED);
        result = JSON_SECRET.matcher(result).replaceAll("$1" + REDACTED + "$2");
        result = SESSION_KEY_IN_PARENS.matcher(result).replaceAll("$1" + REDACTED + "$2");
        result = SECRET_PARAM.matcher(result).replaceAll("$1" + REDACTED);
        return withoutUserInfoOrQuery(result);
    }

    private static boolean mayHoldSecret(String text) {
        // Cheap check so the regexes only run on text that can match one of them.
        return text.indexOf('=') >= 0 || text.contains("://") || text.indexOf('"') >= 0
                || text.toLowerCase(java.util.Locale.ROOT).contains("session key (");
    }

    // Throwables whose only state is their message, so a copy is equivalent. Anything else (SDK exceptions with
    // status codes, SQLException with SQLState, FileSystemException with its file, ...) is never replaced: callers
    // tell those apart by type and fields.
    private static final java.util.Set<Class<?>> MESSAGE_ONLY = java.util.Set.of(
            Exception.class, RuntimeException.class, IllegalArgumentException.class, IllegalStateException.class,
            java.io.IOException.class, java.io.FileNotFoundException.class, java.net.ConnectException.class,
            java.net.SocketTimeoutException.class, java.net.UnknownHostException.class,
            java.net.MalformedURLException.class);

    /**
     * Return {@code t} with secrets redacted from its message and from every cause's message. Throwables whose
     * chain holds nothing to redact are returned as is. Only plain message-only throwables (see MESSAGE_ONLY) are
     * replaced, by a copy of the same class with the same stack trace; any other throwable is kept as is, with its
     * original cause, so redaction never changes how callers handle a failure.
     */
    public static Throwable scrubKeepingType(Throwable t) {
        return scrubKeepingType(t, 0);
    }

    private static Throwable scrubKeepingType(Throwable t, int depth) {
        if (t == null || depth > 20) {
            return t;
        }
        Throwable cause = t.getCause() == t ? null : t.getCause();
        Throwable redactedCause = scrubKeepingType(cause, depth + 1);
        String message = t.getMessage();
        String redactedMessage = scrub(message);
        if (redactedCause == cause && java.util.Objects.equals(message, redactedMessage)) {
            return t;
        }
        if (!MESSAGE_ONLY.contains(t.getClass())) {
            // Wrappers that hold only a message and a cause are rebuilt around the redacted cause.
            Throwable wrapper = redactedCause != cause ? wrapperOf(t, redactedMessage, redactedCause) : null;
            if (wrapper == null) {
                return t;
            }
            wrapper.setStackTrace(t.getStackTrace());
            for (Throwable s : t.getSuppressed()) {
                wrapper.addSuppressed(scrubKeepingType(s, depth + 1));
            }
            return wrapper;
        }
        Throwable copy = copyOf(t, redactedMessage);
        if (redactedCause != null && copy.getCause() == null) {
            try {
                copy.initCause(redactedCause);
            } catch (IllegalStateException | IllegalArgumentException ignored) {
                // The copy set its own cause; keep it.
            }
        }
        copy.setStackTrace(t.getStackTrace());
        for (Throwable s : t.getSuppressed()) {
            copy.addSuppressed(scrubKeepingType(s, depth + 1));
        }
        return copy;
    }

    /**
     * A copy of a message-and-cause wrapper (ExecutionException, CompletionException, UncheckedIOException,
     * Guava's UncheckedExecutionException) around {@code cause}, or null when {@code t} is not one of those.
     */
    private static Throwable wrapperOf(Throwable t, String message, Throwable cause) {
        Class<?> c = t.getClass();
        if (c == java.util.concurrent.ExecutionException.class) {
            return new java.util.concurrent.ExecutionException(message, cause);
        }
        if (c == java.util.concurrent.CompletionException.class) {
            return new java.util.concurrent.CompletionException(message, cause);
        }
        if (c == java.io.UncheckedIOException.class && cause instanceof java.io.IOException io) {
            return new java.io.UncheckedIOException(message, io);
        }
        if (c.getName().equals("com.google.common.util.concurrent.UncheckedExecutionException")) {
            try {
                var ctor = c.getDeclaredConstructor(String.class, Throwable.class);
                ctor.setAccessible(true);
                return (Throwable) ctor.newInstance(message, cause);
            } catch (ReflectiveOperationException | RuntimeException e) {
                return null;
            }
        }
        return null;
    }

    /**
     * For logging only: {@code t} with every message in its chain redacted, whatever the throwable types. Unlike
     * {@link #scrubKeepingType(Throwable)} the result may change types (a throwable that needs redacting becomes a
     * RuntimeException whose message starts with the original class name, with the original stack trace), so
     * never throw it or hand it to code that inspects causes. Returns {@code t} itself when nothing needs redacting.
     */
    public static Throwable scrubbed(Throwable t) {
        return scrubbed(t, 0);
    }

    private static Throwable scrubbed(Throwable t, int depth) {
        if (t == null || depth > 20) {
            return t;
        }
        Throwable cause = t.getCause() == t ? null : t.getCause();
        Throwable loggedCause = scrubbed(cause, depth + 1);
        String message = t.getMessage();
        String redactedMessage = scrub(message);
        boolean suppressedChanged = false;
        Throwable[] suppressed = t.getSuppressed();
        Throwable[] loggedSuppressed = new Throwable[suppressed.length];
        for (int i = 0; i < suppressed.length; i++) {
            loggedSuppressed[i] = scrubbed(suppressed[i], depth + 1);
            suppressedChanged |= loggedSuppressed[i] != suppressed[i];
        }
        if (loggedCause == cause && !suppressedChanged && java.util.Objects.equals(message, redactedMessage)) {
            return t;
        }
        Throwable copy = new RuntimeException(t.getClass().getName()
                + (redactedMessage == null ? "" : ": " + redactedMessage), loggedCause);
        copy.setStackTrace(t.getStackTrace());
        for (Throwable s : loggedSuppressed) {
            copy.addSuppressed(s);
        }
        return copy;
    }

    private static Throwable copyOf(Throwable t, String message) {
        try {
            return t.getClass().getConstructor(String.class).newInstance(message);
        } catch (ReflectiveOperationException e) {
            // Every MESSAGE_ONLY class has a public (String) constructor.
            throw new IllegalStateException("No (String) constructor for " + t.getClass().getName(), e);
        }
    }

    /**
     * Describe a secret value without revealing it: whether it is set and its length.
     */
    public static String describeSecret(String secret) {
        return secret == null ? "null" : REDACTED + "(" + secret.length() + " chars)";
    }
}
