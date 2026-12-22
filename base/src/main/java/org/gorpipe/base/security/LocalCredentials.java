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

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.prometheus.metrics.core.metrics.Counter;
import org.gorpipe.base.config.ConfigManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Credentials that belong to the deployment (the process) rather than to a request.
 * <p>
 * Loaded from a credentials bundle in the same JSON format as the CSA credentials service returns
 * (<code>{"credentials": [...], "default_credentials": [...]}</code>), from:
 * <ul>
 * <li>the file named by the GOR config {@value #FILE_PROPERTY} (system property or gor.props) or the env var
 * {@value #FILE_ENV}, typically a k8s secret mounted as a volume, and</li>
 * <li>the env var {@value #JSON_ENV}, holding the bundle itself.</li>
 * </ul>
 * The file wins over the env var per service.
 * <p>
 * {@link BundledCredentials#fromSecurityContext(String)} falls back to these for every service the security context
 * has no credentials for, so they apply to every driver and the credentials from the security context
 * (e.g. the CSA credentials service) always win. They are never added to a security context string.
 * <p>
 * Rotation: the file is re-read at most once per {@value #RELOAD_PROPERTY} seconds (default
 * {@value #DEFAULT_RELOAD_SECONDS}) and its credentials replaced when its content has changed. A file that can not be
 * read or parsed keeps the last good credentials. A k8s secret mounted as a volume (not with subPath) is updated in
 * place by the kubelet, so a rotated secret is picked up without a restart. The env var is read once, at startup.
 * <p>
 * Nothing read from the file or the env var is ever logged, only the file path and the services found.
 */
public final class LocalCredentials {

    private static final Logger log = LoggerFactory.getLogger(LocalCredentials.class);

    public static final String FILE_PROPERTY = "gor.security.credentials.file";
    public static final String FILE_ENV = "GOR_CREDENTIALS_FILE";
    public static final String JSON_ENV = "GOR_CREDENTIALS";
    public static final String RELOAD_PROPERTY = "gor.security.credentials.reload.seconds";
    public static final long DEFAULT_RELOAD_SECONDS = 60;

    // prometheus-metrics appends _total to counters on exposition.
    static final Counter LOADS = Counter.builder()
            .name("gor_local_credentials_loads")
            .help("Deployment credentials loaded from the credentials file (at startup or after it changed)")
            .register();
    static final Counter LOAD_FAILURES = Counter.builder()
            .name("gor_local_credentials_load_failures")
            .help("Failed reads or parses of the deployment credentials file or env var; the last good credentials are kept")
            .register();

    private static final LocalCredentials NONE = new LocalCredentials(null, null, Duration.ofSeconds(DEFAULT_RELOAD_SECONDS), System::nanoTime);

    private static volatile LocalCredentials instance;

    private final Path file;
    private final BundledCredentials fromJson;
    private final long reloadNanos;
    private final LongSupplier nanoClock;
    private final AtomicLong nextCheck;

    private volatile BundledCredentials current;
    private byte[] lastFileContent;  // Guarded by the nextCheck CAS: only one thread reloads at a time.

    /**
     * Visible for testing.
     *
     * @param file           the credentials file, or null for none
     * @param json           the credentials bundle JSON (the env var's value), or null for none
     * @param reloadInterval how often to check the file for changes
     * @param nanoClock      time source, in nanoseconds
     */
    LocalCredentials(Path file, String json, Duration reloadInterval, LongSupplier nanoClock) {
        this.file = file;
        this.fromJson = parseEnvJson(json);
        this.reloadNanos = reloadInterval.toNanos();
        this.nanoClock = nanoClock;
        this.current = fromJson;
        this.nextCheck = new AtomicLong(nanoClock.getAsLong() + reloadNanos);
        if (file != null) {
            reload();
        }
    }

    /**
     * @return the deployment credentials of this process, empty if none are configured
     */
    public static BundledCredentials get() {
        return instance().current();
    }

    /**
     * @return the deployment credentials, re-reading the file first if the reload interval has passed
     */
    BundledCredentials current() {
        if (file != null) {
            long now = nanoClock.getAsLong();
            long next = nextCheck.get();
            if (now - next >= 0 && nextCheck.compareAndSet(next, now + reloadNanos)) {
                reload();
            }
        }
        return current;
    }

    static LocalCredentials none() {
        return NONE;
    }

    /**
     * Replace the process-wide instance.  Visible for testing.
     */
    static void install(LocalCredentials localCredentials) {
        instance = localCredentials;
    }

    private static LocalCredentials instance() {
        LocalCredentials result = instance;
        if (result == null) {
            synchronized (LocalCredentials.class) {
                result = instance;
                if (result == null) {
                    result = fromEnvironment();
                    instance = result;
                }
            }
        }
        return result;
    }

    private static LocalCredentials fromEnvironment() {
        LocalCredentialsConfig config = ConfigManager.createPrefixConfig("gor.security", LocalCredentialsConfig.class);
        String fileName = firstNonBlank(config.file(), System.getenv(FILE_ENV));
        String json = System.getenv(JSON_ENV);
        if (fileName == null && isBlank(json)) {
            return NONE;
        }
        long reloadSeconds = config.reloadSeconds();
        if (reloadSeconds < 1) {
            log.warn("{} must be at least 1, was {}; using {}", RELOAD_PROPERTY, reloadSeconds, DEFAULT_RELOAD_SECONDS);
            reloadSeconds = DEFAULT_RELOAD_SECONDS;
        }
        LocalCredentials result = new LocalCredentials(fileName != null ? Path.of(fileName) : null, json,
                Duration.ofSeconds(reloadSeconds), System::nanoTime);
        log.info("Deployment credentials configured (file: {}, env {}: {}, reload every {}s), services: {}",
                fileName != null ? fileName : "none", JSON_ENV, isBlank(json) ? "not set" : "set", reloadSeconds,
                result.current.services());
        return result;
    }

    private void reload() {
        byte[] content;
        try {
            content = Files.readAllBytes(file);
        } catch (IOException e) {
            LOAD_FAILURES.inc();
            log.error("Can not read the deployment credentials file {} ({}); keeping the last good credentials",
                    file, e.getClass().getSimpleName());
            return;
        }
        if (Arrays.equals(content, lastFileContent)) {
            return;
        }
        BundledCredentials fromFile;
        try {
            fromFile = parse(new String(content, java.nio.charset.StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            // The exception is not logged: parser messages quote the input, which holds secrets.
            LOAD_FAILURES.inc();
            log.error("Can not parse the deployment credentials file {} ({}); keeping the last good credentials",
                    file, describe(e));
            return;
        }
        lastFileContent = content;
        current = fromFile.withFallback(fromJson);
        LOADS.inc();
        log.info("Loaded deployment credentials from {}, services: {}", file, current.services());
    }

    private static BundledCredentials parseEnvJson(String json) {
        if (isBlank(json)) {
            return BundledCredentials.emptyCredentials();
        }
        try {
            return parse(json);
        } catch (RuntimeException e) {
            // The exception is not logged: parser messages quote the input, which holds secrets.
            LOAD_FAILURES.inc();
            log.error("Can not parse the deployment credentials in env var {} ({}); ignoring them",
                    JSON_ENV, describe(e));
            return BundledCredentials.emptyCredentials();
        }
    }

    /**
     * Parse a credentials bundle.  Visible for testing.
     *
     * @throws RuntimeException if the bundle is not valid; its message may quote the input
     */
    static BundledCredentials parse(String json) {
        Map<String, Object> bundle;
        try {
            bundle = new ObjectMapper().readValue(json, new TypeReference<Map<String, Object>>() {});
        } catch (IOException e) {
            throw new InvalidBundleException("not valid JSON", e);
        }
        if (bundle == null) {
            throw new InvalidBundleException("empty", null);
        }
        validate(bundle, "credentials");
        validate(bundle, "default_credentials");
        return new CredentialsParser().parseBundle(bundle);
    }

    /**
     * Check the entries CredentialsParser would fail on with an unhelpful error, naming the entry and field but
     * never a value.
     */
    private static void validate(Map<String, Object> bundle, String listName) {
        Object list = bundle.get(listName);
        if (list == null) {
            return;
        }
        if (!(list instanceof List<?> entries)) {
            throw new InvalidBundleException(listName + " must be a list", null);
        }
        for (int i = 0; i < entries.size(); i++) {
            String where = listName + "[" + i + "]";
            if (!(entries.get(i) instanceof Map<?, ?> entry)) {
                throw new InvalidBundleException(where + " must be an object", null);
            }
            if (!(entry.get("service") instanceof String service) || service.isBlank()) {
                throw new InvalidBundleException(where + ".service must be set", null);
            }
            if (!(entry.get("credential_attributes") instanceof Map<?, ?>)) {
                throw new InvalidBundleException(where + ".credential_attributes must be an object", null);
            }
            Object ownerType = entry.get("owner_type");
            if (ownerType != null && !(ownerType instanceof String s && s.isEmpty())) {
                boolean known = ownerType instanceof String
                        && Arrays.stream(Credentials.OwnerType.values()).anyMatch(t -> t.name().equals(ownerType));
                if (!known) {
                    throw new InvalidBundleException(where + ".owner_type must be one of "
                            + Arrays.toString(Credentials.OwnerType.values()), null);
                }
            }
            Object expires = entry.get("expires");
            if (expires != null && !(expires instanceof String)) {
                throw new InvalidBundleException(where + ".expires must be an ISO-8601 time", null);
            }
        }
    }

    /**
     * Describe a parse failure for the log without quoting the input: only our own messages are shown, parser
     * messages quote the input, which holds secrets.
     */
    private static String describe(RuntimeException e) {
        if (e instanceof InvalidBundleException) {
            return e.getMessage();
        }
        return e.getClass().getSimpleName();
    }

    /**
     * A credentials bundle that is not valid.  The message never holds a value from the bundle.
     */
    static final class InvalidBundleException extends IllegalArgumentException {
        InvalidBundleException(String message, Throwable cause) {
            super("Invalid credentials bundle: " + message, cause);
        }
    }

    private static String firstNonBlank(String a, String b) {
        if (!isBlank(a)) return a.trim();
        if (!isBlank(b)) return b.trim();
        return null;
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }
}
