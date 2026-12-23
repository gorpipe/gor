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

import org.apache.commons.lang3.StringUtils;
import org.gorpipe.base.config.ConfigManager;
import org.gorpipe.base.security.Credentials.OwnerType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;

/**
 * Credentials from a local file ({@value #FILE_PROPERTY} or env var {@value #FILE_ENV}) and the env var
 * {@value #JSON_ENV}, in the JSON format of the CSA credentials service.
 * <p>
 * They can be for any number of owners: owner_id is the username, project name or organization id (exact match), and
 * entries with owner_type System, or none, are for everyone.  The file is re-read every minute, so it can be rotated
 * without a restart; if that fails the last good credentials are kept.
 */
public final class LocalCredentials {

    private static final Logger log = LoggerFactory.getLogger(LocalCredentials.class);

    static final String FILE_PROPERTY = "gor.security.credentials.file";
    static final String FILE_ENV = "GOR_CREDENTIALS_FILE";
    static final String JSON_ENV = "GOR_CREDENTIALS";
    static final long RELOAD_MILLIS = 60_000;

    private static LocalCredentials instance;

    private final Path file;
    private final long reloadMillis;
    private final Map<String, Object> fromEnv;
    private Map<String, Object> fromFile = Map.of();
    private long fileReadAt;

    LocalCredentials(String file, String json, long reloadMillis) {
        this.file = StringUtils.isBlank(file) ? null : Path.of(file.trim());
        this.reloadMillis = reloadMillis;
        this.fromEnv = StringUtils.isBlank(json) ? Map.of() : load(JSON_ENV, () -> json, Map.of());
    }

    /**
     * The local credentials available to a user (or a service, by its name) in a project.  Any of them can be null.
     */
    public static BundledCredentials get(String project, String user, String organizationId) {
        return instance().select(project, user, organizationId);
    }

    public static boolean isConfigured() {
        return instance().file != null || !instance().fromEnv.isEmpty();
    }

    /**
     * Combine the credentials of a security context given to this process with the local ones, for a user in a project.
     * Those of the context are selected by owner like the local ones, and win on a tie.
     */
    public static String addToSecurityContext(String securityContext, String project, String user) {
        BundledCredentials local = get(project, user, null);
        Map<String, Object> bundle = BundledCredentials.bundleOf(securityContext);
        Map<String, Object> given = bundle != null ? bundle : Map.of();
        if (local.isEmpty() && isForEveryone(given)) {
            return securityContext;
        }
        return BundledCredentials.combineByOwner(select(given, project, user, null), local)
                .replaceInSecurityContext(securityContext);
    }

    BundledCredentials select(String project, String user, String organizationId) {
        return BundledCredentials.combineByOwner(
                select(fromFile(), project, user, organizationId),
                select(fromEnv, project, user, organizationId));
    }

    private static BundledCredentials select(Map<String, Object> bundle, String project, String user, String organizationId) {
        BundledCredentials result = ownedBy(bundle, OwnerType.System, null);
        result = BundledCredentials.combineByOwner(result, ownedBy(bundle, OwnerType.User, user));
        result = BundledCredentials.combineByOwner(result, ownedBy(bundle, OwnerType.Project, project));
        return BundledCredentials.combineByOwner(result, ownedBy(bundle, OwnerType.Organization, organizationId));
    }

    private static BundledCredentials ownedBy(Map<String, Object> bundle, OwnerType type, String id) {
        List<Map<String, Object>> credentials = new ArrayList<>();
        List<Map<String, Object>> defaults = new ArrayList<>();
        for (String listName : List.of("credentials", "default_credentials")) {
            for (Map<String, Object> entry : entries(bundle, listName)) {
                if (ownerType(entry) != type || type != OwnerType.System
                        && (StringUtils.isBlank(id) || !id.equals(Objects.toString(entry.get("owner_id"), null)))) {
                    continue;
                }
                Map<String, Object> typed = new HashMap<>(entry);
                typed.put("owner_type", type.name());  // Can be missing for System, the drivers need it.
                boolean isDefault = listName.equals("default_credentials") || StringUtils.isEmpty((String) entry.get("lookup_key"));
                (isDefault ? defaults : credentials).add(typed);
            }
        }
        // Leaves out the expired ones.
        return new CredentialsParser().parseBundle(Map.of("credentials", credentials, "default_credentials", defaults));
    }

    private static boolean isForEveryone(Map<String, Object> bundle) {
        return entries(bundle, "credentials").stream().allMatch(e -> ownerType(e) == OwnerType.System)
                && entries(bundle, "default_credentials").stream().allMatch(e -> ownerType(e) == OwnerType.System);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> entries(Map<String, Object> bundle, String listName) {
        List<Map<String, Object>> entries = (List<Map<String, Object>>) bundle.get(listName);
        return entries != null ? entries : List.of();
    }

    private static OwnerType ownerType(Map<String, Object> entry) {
        String type = (String) entry.get("owner_type");
        return StringUtils.isEmpty(type) ? OwnerType.System : OwnerType.valueOf(type);
    }

    private synchronized Map<String, Object> fromFile() {
        long now = System.currentTimeMillis();
        if (file != null && now - fileReadAt >= reloadMillis) {
            fileReadAt = now;
            fromFile = load(file.toString(), () -> Files.readString(file), fromFile);
        }
        return fromFile;
    }

    private static Map<String, Object> load(String source, Callable<String> json, Map<String, Object> lastGood) {
        try {
            Map<String, Object> bundle = BundledCredentials.parseJson(json.call());
            new CredentialsParser().parseBundle(bundle);  // Fails if an entry is not valid.
            return bundle;
        } catch (Exception e) {
            // Only the type of the error: its message can quote the input, which holds secrets.
            log.error("Can not load local credentials from {} ({}), keeping the last good ones if any",
                    source, e.getClass().getSimpleName());
            return lastGood;
        }
    }

    private static synchronized LocalCredentials instance() {
        if (instance == null) {
            String file = ConfigManager.createPrefixConfig("gor.security", LocalCredentialsConfig.class).file();
            instance = new LocalCredentials(StringUtils.isBlank(file) ? System.getenv(FILE_ENV) : file,
                    System.getenv(JSON_ENV), RELOAD_MILLIS);
        }
        return instance;
    }

    /**
     * Replace the process-wide instance, null to load it again.  For tests.
     */
    static synchronized void install(LocalCredentials localCredentials) {
        instance = localCredentials;
    }
}
