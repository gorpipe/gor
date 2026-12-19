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
    private static final Pattern URL_USERINFO = Pattern.compile("(?i)\\b([a-z][a-z0-9+.\\-]*://)[^/@\\s?#]+@");
    // ?query or #fragment of a URL with a scheme, up to whitespace or a quote.
    private static final Pattern URL_QUERY = Pattern.compile("(?i)(\\b[a-z][a-z0-9+.\\-]*://[^\\s?#'\"]*)[?#][^\\s'\"]*");
    // password=..., pwd=..., secret=..., token=... parameters (JDBC and other connection strings).
    private static final Pattern SECRET_PARAM = Pattern.compile(
            "(?i)\\b((?:password|passwd|pwd|secret|token|access_token|accesstoken|sig|signature|x-amz-signature|x-amz-security-token)=)[^;&\\s'\"]*");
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
        result = result.replaceAll("(?i)(:thin:)[^@/\\s]*/[^@\\s]*@", "$1" + REDACTED + "@");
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

    /**
     * Describe a secret value without revealing it: whether it is set and its length.
     */
    public static String describe(String secret) {
        return secret == null ? "null" : REDACTED + "(" + secret.length() + " chars)";
    }
}
