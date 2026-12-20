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
            "(?i)\\b((?:password|passwd|pwd|secret|token|access_token|accesstoken|sig|signature|x-amz-signature|x-amz-security-token)=)(?:'[^']*'|\"[^\"]*\"|[^;&\\s'\"]+)");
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

    private LogRedaction() {
    }

    /**
     * Remove user info, query string and fragment from every URL in {@code text}. Text without a URL is returned
     * unchanged, so this is safe to call on plain file paths.
     */
    public static String url(String text) {
        if (text == null || !text.contains("://")) {
            return text;
        }
        String result = URL_USERINFO.matcher(text).replaceAll("$1" + REDACTED + "@");
        return URL_QUERY.matcher(result).replaceAll("$1?" + REDACTED);
    }

    /**
     * Remove user info and password-like parameters from a JDBC or other connection URL, keeping the host,
     * database and non-secret parameters.
     */
    public static String connectionUrl(String text) {
        if (text == null) {
            return null;
        }
        String result = URL_USERINFO.matcher(text).replaceAll("$1" + REDACTED + "@");
        // jdbc:oracle:thin:user/password@host
        result = result.replaceAll("(?i)(:thin:)[^@/\\s]*+/[^@\\s]*+@", "$1" + REDACTED + "@");
        result = QUERY_PASSWORD.matcher(result).replaceAll("$1" + REDACTED);
        result = SEMICOLON_PASSWORD.matcher(result).replaceAll("$1" + REDACTED);
        return SECRET_PARAM.matcher(result).replaceAll("$1" + REDACTED);
    }

    /**
     * Redact credentials, tokens and secret parameters from free text such as an exception message or a query.
     * Use for text that may quote a security context, session key or URL.
     */
    public static String text(String text) {
        if (text == null || !mayHoldSecret(text)) {
            return text;
        }
        String result = CRED_BUNDLE.matcher(text).replaceAll("$1" + REDACTED);
        result = JSON_SECRET.matcher(result).replaceAll("$1" + REDACTED + "$2");
        result = SESSION_KEY_IN_PARENS.matcher(result).replaceAll("$1" + REDACTED + "$2");
        result = SECRET_PARAM.matcher(result).replaceAll("$1" + REDACTED);
        return url(result);
    }

    private static boolean mayHoldSecret(String text) {
        // Cheap check so the regexes only run on text that can match one of them.
        return text.indexOf('=') >= 0 || text.contains("://") || text.indexOf('"') >= 0
                || text.toLowerCase().contains("session key (");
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
    public static Throwable redact(Throwable t) {
        return redact(t, 0);
    }

    private static Throwable redact(Throwable t, int depth) {
        if (t == null || depth > 20) {
            return t;
        }
        Throwable cause = t.getCause() == t ? null : t.getCause();
        Throwable redactedCause = redact(cause, depth + 1);
        String message = t.getMessage();
        String redactedMessage = text(message);
        if (redactedCause == cause && java.util.Objects.equals(message, redactedMessage)) {
            return t;
        }
        if (!MESSAGE_ONLY.contains(t.getClass())) {
            return t;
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
            copy.addSuppressed(redact(s, depth + 1));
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
    public static String describe(String secret) {
        return secret == null ? "null" : REDACTED + "(" + secret.length() + " chars)";
    }
}
