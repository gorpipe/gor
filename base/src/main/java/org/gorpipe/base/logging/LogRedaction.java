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

    // Names of parameters that hold a secret: any name that contains one of these words (sslpassword, client_secret,
    // refresh_token, aws_secret_access_key), also with '.' or '-' in it (oracle.net.wallet_password, x-api-key).
    // Bounded on both sides, so a long run of name characters is not rescanned from every position.
    private static final String SECRET_WORD =
            "(?:password|passwd|pwd|secret|token|private[_\\-]?key|api[_\\-]?key|access[_\\-]?key)";
    private static final String SECRET_NAME = "[a-z0-9_.\\-]{0,60}" + SECRET_WORD + "[a-z0-9_.\\-]{0,10}";
    // name=value in free text and connection strings. A name is only tried from its first character: from every '.'
    // and '-' in it, a long run of names took seconds.
    private static final Pattern SECRET_PARAM = Pattern.compile(
            "(?i)((?:(?<![a-z0-9_.\\-])[a-z0-9_.\\-]*" + SECRET_WORD + "[a-z0-9_.\\-]{0,10}|\\b(?:sig|signature|x-amz-signature))=)"
                    + "('[^']*+'|\"[^\"]*+\"|['\"][^\\s;&]*+|[^;&\\s'\"]++)");
    // Secrets in connection URLs: up to '&' in a query string (so a ';' inside the password is covered), or a
    // {braced} value ('}}' is an escaped '}') or up to ';' in ';'-separated parameters (SQL Server style). An
    // unclosed brace runs to the end, so a match never fails (which would make repeated openings quadratic).
    private static final Pattern QUERY_PASSWORD =
            Pattern.compile("(?i)([?&]" + SECRET_NAME + "=)([^&\\s]*+)");
    private static final Pattern SEMICOLON_PASSWORD =
            Pattern.compile("(?i)(;" + SECRET_NAME + "=)(\\{(?:[^}]++|}})*+}?|[^;\\s]*+)");
    // cred_bundle=<base64>, up to the next ||| separator, whitespace or quote.
    private static final Pattern CRED_BUNDLE = Pattern.compile("(cred_bundle=)([^|\\s'\"]*+)");
    // JSON fields holding tokens or secrets, e.g. "access-token": "...". The value may hold escaped quotes, and one
    // that is cut off runs to the end.
    private static final Pattern JSON_SECRET = Pattern.compile(
            "(?i)(\"[a-z0-9_\\-]{0,40}" + SECRET_WORD + "[a-z0-9_\\-]{0,40}\"\\s*+:\\s*+\")((?:[^\"\\\\]++|\\\\[\\s\\S])*+)");
    // Session keys quoted by GorAuthFactory: "Session key (<key>)". An unclosed one runs to the end, so a match
    // never fails (which would make repeated openings quadratic).
    private static final Pattern SESSION_KEY_IN_PARENS = Pattern.compile("(?i)(session key \\()([^)]*+)(\\)?)");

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

    /** Character ranges [start, end) of a text to replace with {@link #REDACTED}. */
    private static final class Spans {
        private final java.util.List<int[]> spans = new java.util.ArrayList<>();

        void add(int start, int end) {
            if (start < end) {
                spans.add(new int[] {start, end});
            }
        }

        void addGroups(Pattern pattern, String text, int group) {
            Matcher m = pattern.matcher(text);
            while (m.find()) {
                add(m.start(group), m.end(group));
            }
        }

        String apply(String text) {
            if (spans.isEmpty()) {
                return text;
            }
            spans.sort(java.util.Comparator.comparingInt(s -> s[0]));
            StringBuilder out = new StringBuilder(text.length());
            int copied = 0;
            for (int[] span : spans) {
                if (span[1] <= copied) {
                    continue;
                }
                if (span[0] >= copied) {
                    out.append(text, copied, span[0]).append(REDACTED);
                }
                copied = span[1];
            }
            return out.append(text, copied, text.length()).toString();
        }
    }

    private static int tokenEnd(String text, int from) {
        int end = from;
        while (end < text.length() && !Character.isWhitespace(text.charAt(end))
                && text.charAt(end) != '\'' && text.charAt(end) != '"') {
            end++;
        }
        return end;
    }

    private static int indexOfAny(String text, String chars, int from, int to) {
        for (int i = from; i < to; i++) {
            if (chars.indexOf(text.charAt(i)) >= 0) {
                return i;
            }
        }
        return -1;
    }

    /**
     * The '@' that ends the user info of the authority in [from, to), or -1. The password may hold '/', '?', '#'
     * or '@', so it is the last '@' followed by a host, preferably one before the first '?' or '#'. An '@' after
     * the first '/' only counts when the text before that '/' holds a ':' (user:password; a host:port is redacted
     * too, as a password may be all digits), so object paths such as s3://bucket/a@b/x are left alone. In Oracle's user/password@host form ({@code oracle}) the '/'
     * separates user and password, so it does not end the authority.
     */
    private static int userInfoEnd(String text, int from, int to, Matcher hostAt, boolean oracle) {
        int firstAt = indexOfAny(text, "@", from, to);
        if (firstAt < 0) {
            return -1;
        }
        int firstSlash = indexOfAny(text, "/", from, to);
        if (!oracle && firstSlash >= 0 && firstSlash < firstAt && indexOfAny(text, ":", from, firstSlash) < 0) {
            return -1;
        }
        int firstQuery = indexOfAny(text, "?#", from, to);
        int last = -1;
        int lastBeforeQuery = -1;
        hostAt.region(firstAt, to);
        while (hostAt.find()) {
            last = hostAt.start();
            if (firstQuery < 0 || last < firstQuery) {
                lastBeforeQuery = last;
            }
        }
        if (lastBeforeQuery >= 0) {
            return lastBeforeQuery;
        }
        if (last >= 0) {
            return last;
        }
        // No '@' followed by a recognisable host: fall back to the first '@' of the authority.
        int authorityEnd = indexOfAny(text, oracle ? "?#" : "/?#", from, to);
        return authorityEnd < 0 || firstAt < authorityEnd ? firstAt : -1;
    }


    /**
     * Add the user info (and, with {@code query}, the query string and fragment) of every URL in {@code text} that
     * starts after a match of {@code authorityStart}. Each URL token is scanned once, so this is linear in the text.
     */
    private static void addUrlSpans(Spans spans, String text, Pattern authorityStart, boolean query) {
        Matcher start = authorityStart.matcher(text);
        Matcher next = authorityStart.matcher(text).useTransparentBounds(true);
        Matcher hostAt = USERINFO_END.matcher(text);
        int from = 0;
        int currentTokenEnd = -1;
        while (from < text.length() && start.find(from)) {
            int authority = start.end();
            if (authority >= currentTokenEnd) {
                // Computed once per token, not once per URL in it.
                currentTokenEnd = tokenEnd(text, authority);
            }
            int end = currentTokenEnd;
            // Several URLs in one token (a://h/x,b://u:p@h): each ends where the next one starts. A scheme-like
            // match with no '/', '?' or '#' before it is still in this authority (a password such as p://x). So is
            // one after a '/' when a ':' comes before that '/' (u:pass/p://x@h, or host:port, which can not be told
            // apart), unless a list separator precedes it.
            next.region(authority, end);
            int checked = authority;
            boolean pastAuthority = false;
            boolean mayHoldUserInfo = false;
            while (next.find()) {
                if (!pastAuthority) {
                    int authorityEnd = indexOfAny(text, "/?#", checked, next.start());
                    if (authorityEnd >= 0) {
                        pastAuthority = true;
                        mayHoldUserInfo = indexOfAny(text, ":", authority, authorityEnd) >= 0;
                    }
                }
                if (pastAuthority && (!mayHoldUserInfo || ",;|()<>[]{}".indexOf(text.charAt(next.start() - 1)) >= 0)) {
                    end = next.start();
                    break;
                }
                checked = next.end();     // past the skipped match's own "//"
            }
            int at = userInfoEnd(text, authority, end, hostAt, authorityStart == ORACLE_THIN);
            spans.add(authority, at);
            if (query) {
                // From the first '?' or '#' of the URL, even one inside what was taken for user info: whether it
                // starts the query or is part of a password can not be told, so both are redacted.
                int q = indexOfAny(text, "?#", authority, end);
                if (q >= 0) {
                    // The query runs to the end of the token: a URL inside a query value is part of it.
                    spans.add(q + 1, currentTokenEnd);
                    end = currentTokenEnd;
                }
            }
            from = end > authority ? end : authority;
        }
    }

    /**
     * Remove user info, query string and fragment from every URL in {@code text} (and the user/password of an
     * Oracle thin connect string). Text without a URL is returned unchanged, so this is safe to call on plain file
     * paths.
     */
    public static String withoutUserInfoOrQuery(String text) {
        if (text == null || (!text.contains("://") && !text.contains(":thin:"))) {
            return text;
        }
        Spans spans = new Spans();
        addUrlSpans(spans, text, URL_SCHEME, true);
        addUrlSpans(spans, text, ORACLE_THIN, false);
        return spans.apply(text);
    }

    /**
     * Remove user info and password-like parameters from a JDBC or other connection URL, keeping the host,
     * database and non-secret parameters.
     */
    public static String safeConnectionUrl(String text) {
        if (text == null) {
            return null;
        }
        // All spans are found on the original text and redacted together, so neither an '@' inside a password
        // parameter nor a password parameter inside the user info can hide part of the other.
        Spans spans = new Spans();
        addUrlSpans(spans, text, URL_SCHEME, false);
        addUrlSpans(spans, text, ORACLE_THIN, false);
        spans.addGroups(QUERY_PASSWORD, text, 2);
        spans.addGroups(SEMICOLON_PASSWORD, text, 2);
        spans.addGroups(SECRET_PARAM, text, 2);
        return spans.apply(text);
    }

    /**
     * Redact credentials, tokens and secret parameters from free text such as an exception message or a query.
     * Use for text that may quote a security context, session key or URL.
     */
    public static String scrub(String text) {
        if (text == null || !mayHoldSecret(text)) {
            return text;
        }
        // Every span is found on the original text and redacted together, so no rule can hide part of a secret
        // from another (e.g. user info swallowing "password=" before the parameter rule sees it).
        Spans spans = new Spans();
        if (text.contains("://") || text.contains(":thin:")) {
            addUrlSpans(spans, text, URL_SCHEME, true);
            addUrlSpans(spans, text, ORACLE_THIN, false);
        }
        spans.addGroups(CRED_BUNDLE, text, 2);
        spans.addGroups(JSON_SECRET, text, 2);
        spans.addGroups(SESSION_KEY_IN_PARENS, text, 2);
        spans.addGroups(SECRET_PARAM, text, 2);
        return spans.apply(text);
    }

    private static boolean mayHoldSecret(String text) {
        // Cheap check so the regexes only run on text that can match one of them.
        return text.indexOf('=') >= 0 || text.contains("://") || text.contains(":thin:") || text.indexOf('"') >= 0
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
            Throwable wrapper = wrapperOf(t, redactedMessage, redactedCause);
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
