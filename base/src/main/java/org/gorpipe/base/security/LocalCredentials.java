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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Credentials configured locally, in a file or env var of the process, for any number of owners.
 * <p>
 * A source of credentials like the CSA credentials service: it holds the credentials of every user, project, system and
 * organization in the file, and {@link #get(String, String, String)} gives those available to one user in one project.
 * The caller combines them with the other sources' ({@link BundledCredentials#combineByOwner}) and passes them on in the
 * security context.  It needs no query: a service can ask with its own name as the user.
 * <p>
 * The format is the JSON the CSA credentials service returns
 * (<code>{"credentials": [...], "default_credentials": [...]}</code>).  Who an entry is for:
 * <ul>
 * <li><code>owner_type</code> User: <code>owner_id</code> is the username.</li>
 * <li><code>owner_type</code> Project: <code>owner_id</code> is the project name.</li>
 * <li><code>owner_type</code> Organization: <code>owner_id</code> is the organization id.</li>
 * <li><code>owner_type</code> System, or not set: everyone.</li>
 * </ul>
 * Ids are compared exactly, case included.  An entry with no <code>lookup_key</code> is a default for its service.
 * <p>
 * It is loaded from:
 * <ul>
 * <li>the file named by the GOR config {@value #FILE_PROPERTY} (system property or gor.props) or the env var
 * {@value #FILE_ENV}, typically a k8s secret mounted as a volume, and</li>
 * <li>the env var {@value #JSON_ENV}, holding the JSON itself.</li>
 * </ul>
 * Both are sources of their own, combined like any other: the most specific owner wins per service, the file on a tie.
 * <p>
 * Rotation: the file is re-read at most once per {@value #RELOAD_PROPERTY} seconds (default
 * {@value #DEFAULT_RELOAD_SECONDS}) and its credentials replaced when its content has changed. A file that can not be
 * read or parsed keeps the last good credentials. A k8s secret mounted as a volume (not with subPath) is updated in
 * place by the kubelet, so a rotated secret is picked up without a restart. The env var is read once, at startup.
 * A security context already made keeps the credentials it was made with, so a replaced key must stay valid until the
 * queries that started with it are done.
 * <p>
 * Credential values are never logged by this class.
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
            .help("Local credentials loaded from the credentials file (at startup or after it changed)")
            .register();
    static final Counter LOAD_FAILURES = Counter.builder()
            .name("gor_local_credentials_load_failures")
            .help("Failed reads or parses of the local credentials file or env var; the last good credentials are kept")
            .register();

    private static final LocalCredentials NONE = new LocalCredentials(null, null, Duration.ofSeconds(DEFAULT_RELOAD_SECONDS), System::nanoTime);

    private static volatile LocalCredentials instance;

    private final Path file;
    private final List<Entry> fromJson;
    private final long reloadNanos;
    private final LongSupplier nanoClock;
    private final AtomicLong nextCheck;

    private volatile List<Entry> fromFile = List.of();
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
        this.nextCheck = new AtomicLong(nanoClock.getAsLong() + reloadNanos);
        if (file != null) {
            reload();
        }
    }

    /**
     * The local credentials available to a user in a project.
     *
     * @param project        project name, null or empty for none
     * @param user           username, or a service's own name; null or empty for none
     * @param organizationId organization id, null or empty for none
     * @return for each service the credentials of the most specific owner; empty if there are none
     */
    public static BundledCredentials get(String project, String user, String organizationId) {
        return instance().select(project, user, organizationId);
    }

    /**
     * Whether this process has a local credentials file or env var.  True also when it holds no usable credentials.
     */
    public static boolean isConfigured() {
        return instance() != NONE;
    }

    /**
     * Combine the credentials of a security context given to this process with the local ones, for a user in a project.
     * <p>
     * The context is a source like the file: of its credentials only those of the user, the project and the system are
     * used.  The most specific owner then wins per service, the context on a tie
     * ({@link BundledCredentials#combineByOwner}).
     *
     * @return the security context, unchanged if there is nothing to select in it or add to it
     */
    public static String addToSecurityContext(String securityContext, String project, String user) {
        BundledCredentials local = get(project, user, null);
        Map<String, Object> bundle = BundledCredentials.bundleOf(securityContext);
        List<Entry> given = bundle != null ? toEntries(bundle) : List.of();
        if (local.isEmpty() && given.stream().allMatch(Entry::isForEveryone)) {
            return securityContext;
        }
        BundledCredentials own = select(given, e -> e.isFor(project, user, null));
        return BundledCredentials.combineByOwner(own, local).replaceInSecurityContext(securityContext);
    }

    BundledCredentials select(String project, String user, String organizationId) {
        Predicate<Entry> isMine = e -> e.isFor(project, user, organizationId);
        return BundledCredentials.combineByOwner(select(fileEntries(), isMine), select(fromJson, isMine));
    }

    private static BundledCredentials select(List<Entry> entries, Predicate<Entry> isMine) {
        // From the most specific owner to the least: the first entry of a lookup key, or default, is the one used.
        List<Entry> mine = entries.stream()
                .filter(e -> e.credentials.isValid() && isMine.test(e))
                .sorted(Comparator.comparing(e -> e.credentials.ownerTypeOrSystem()))
                .toList();
        if (mine.isEmpty()) {
            return BundledCredentials.emptyCredentials();
        }
        BundledCredentials.Builder builder = new BundledCredentials.Builder();
        mine.stream().filter(e -> e.isDefault).forEach(e -> builder.addDefaultCredentials(e.credentials));
        Set<List<String>> seen = new HashSet<>();
        for (Entry e : mine) {
            Credentials c = e.credentials;
            if (c.getLookupKey() != null && !e.defaultOnly && seen.add(List.of(c.getService(), c.getLookupKey()))) {
                builder.addCredentials(c);
            }
        }
        return builder.build();
    }

    /**
     * @return the entries of the file, re-reading the file first if the reload interval has passed
     */
    private List<Entry> fileEntries() {
        if (file != null) {
            long now = nanoClock.getAsLong();
            long next = nextCheck.get();
            if (now - next >= 0 && nextCheck.compareAndSet(next, now + reloadNanos)) {
                reload();
            }
        }
        return fromFile;
    }

    /**
     * An entry of the file or env var.
     *
     * @param isDefault   use for its service when no lookup key matches
     * @param defaultOnly not to be found by its lookup key
     */
    record Entry(Credentials credentials, boolean isDefault, boolean defaultOnly) {
        boolean isFor(String project, String user, String organizationId) {
            String owner = switch (credentials.ownerTypeOrSystem()) {
                case User -> user;
                case Project -> project;
                case Organization -> organizationId;
                case System -> null;
            };
            return isForEveryone()
                    || (!isBlank(owner) && owner.equals(credentials.getOwnerId()));
        }

        boolean isForEveryone() {
            return credentials.ownerTypeOrSystem() == Credentials.OwnerType.System;
        }

        @Override
        public String toString() {
            return "Entry(" + credentials.getService() + ")";  // Never the credentials: they print their secrets.
        }
    }

    private static Set<String> services(List<Entry> entries) {
        return entries.stream().map(e -> e.credentials.getService()).collect(Collectors.toCollection(TreeSet::new));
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
        log.info("Local credentials configured (file: {}, env {}: {}, reload every {}s), services: {}",
                fileName != null ? fileName : "none", JSON_ENV, isBlank(json) ? "not set" : "set", reloadSeconds,
                services(Stream.concat(result.fromFile.stream(), result.fromJson.stream()).toList()));
        return result;
    }

    private void reload() {
        byte[] content;
        try {
            content = Files.readAllBytes(file);
        } catch (IOException e) {
            LOAD_FAILURES.inc();
            log.error("Can not read the local credentials file {} ({}); keeping the last good credentials",
                    file, e.getClass().getSimpleName());
            return;
        }
        if (Arrays.equals(content, lastFileContent)) {
            return;
        }
        List<Entry> entries;
        try {
            entries = parse(new String(content, java.nio.charset.StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            // The exception is not logged: parser messages quote the input, which holds secrets.
            LOAD_FAILURES.inc();
            log.error("Can not parse the local credentials file {} ({}); keeping the last good credentials",
                    file, describe(e));
            return;
        }
        lastFileContent = content;
        fromFile = entries;
        LOADS.inc();
        log.info("Loaded local credentials from {}, services: {}", file, services(entries));
    }

    private static List<Entry> parseEnvJson(String json) {
        if (isBlank(json)) {
            return List.of();
        }
        try {
            return parse(json);
        } catch (RuntimeException e) {
            // The exception is not logged: parser messages quote the input, which holds secrets.
            LOAD_FAILURES.inc();
            log.error("Can not parse the local credentials in env var {} ({}); ignoring them",
                    JSON_ENV, describe(e));
            return List.of();
        }
    }

    /**
     * Parse a credentials bundle.  Visible for testing.
     *
     * @throws RuntimeException if the bundle is not valid; its message may quote the input
     */
    static List<Entry> parse(String json) {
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
        return toEntries(bundle);
    }

    private static List<Entry> toEntries(Map<String, Object> bundle) {
        List<Entry> entries = new ArrayList<>();
        for (Credentials c : credentials(bundle, "credentials")) {
            entries.add(new Entry(c, c.isUserDefault() || c.getLookupKey() == null, false));
        }
        for (Credentials c : credentials(bundle, "default_credentials")) {
            entries.add(new Entry(c, true, true));
        }
        return List.copyOf(entries);
    }

    @SuppressWarnings("unchecked")
    private static List<Credentials> credentials(Map<String, Object> bundle, String listName) {
        List<Map<String, Object>> list = (List<Map<String, Object>>) bundle.get(listName);
        CredentialsParser parser = new CredentialsParser();
        // Expired entries are kept here and left out when selected: the entries live longer than a request.
        return list == null ? List.of() : list.stream().map(entry -> {
            if (entry.get("owner_type") != null && !entry.get("owner_type").toString().isEmpty()) {
                return parser.parseFromJson(entry);
            }
            // Set, as the drivers compare owner types and do not expect one to be missing.
            Map<String, Object> system = new HashMap<>(entry);
            system.put("owner_type", Credentials.OwnerType.System.name());
            return parser.parseFromJson(system);
        }).toList();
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
                Object ownerId = entry.get("owner_id");
                if (!ownerType.equals(Credentials.OwnerType.System.name())
                        && (ownerId == null || isBlank(ownerId.toString()))) {
                    throw new InvalidBundleException(where + ".owner_id must be set for this owner_type", null);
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
