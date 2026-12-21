package org.gorpipe.security.cred;

import org.gorpipe.base.logging.LogRedaction;
import com.google.api.client.util.Strings;
import org.gorpipe.gor.auth.AuthConfig;
import org.gorpipe.gor.auth.GorAuthFactory;
import org.gorpipe.exceptions.GorSystemException;
import org.gorpipe.util.db.Db;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Call csa auth api to get credentials and auth details stored in csa system.
 */
abstract class CsaBaseService extends HttpJsonServiceClient {
    private final static Logger log = LoggerFactory.getLogger(CsaBaseService.class);

    private CsaAuthConfiguration config;
    private AuthConfig authConfig;

    boolean initializedAuth = false;
    private final Set<String> warned = ConcurrentHashMap.newKeySet();

    /**
     * Create csa credentials service object
     *
     * @param config configuration
     */
    public CsaBaseService(CsaAuthConfiguration config, AuthConfig authConfig) {
        super();
        this.config = config;
        this.authConfig = authConfig;
        setTimeouts(config.getConnectTimeoutMs(), config.getReadTimeoutMs());
    }

    //todo retry initialization in preemptive fashion
    //todo part of the initialization no requiring remote access should not happen lazily (like isConfigured() test) but fail fast instead.
    synchronized void initAuth() {
        if (!initializedAuth) {
            if (isConfigured()) {
                setHttpPath(config.getAuthApiEndpoint());
                String[] account;
                String token;
                try {
                    account = resolveAccount();
                    // The SYS_ sessions belong to human admins, see CsaAuthConfiguration.allowSystemSession.
                    token = account == null && config.allowSystemSession() ? getSystemAppSession() : null;
                } catch (RuntimeException e) {
                    // Never keep what an earlier attempt set when this one fails.
                    setBasicAuthentication(null, null);
                    setParameterAuthentication(null, null);
                    throw e;
                }
                log.debug("Initializing with config: host: {}, user: {}", config.getAuthApiEndpoint(),
                        account == null ? null : account[0]);
                if (account == null && token != null) {
                    warnOnce("CSA service authenticating with a system admin's app session. Set {} and {} instead.",
                            CsaAuthConfiguration.USER_ENV, CsaAuthConfiguration.PASSWORD_ENV);
                } else if (account == null) {
                    warnOnce("CSA Credentialservice active with no authentication information. Set {} and {}.",
                            CsaAuthConfiguration.USER_ENV, CsaAuthConfiguration.PASSWORD_ENV);
                }
                // Both set here and always, so a re-initialization never keeps what an earlier attempt set.
                setBasicAuthentication(account == null ? null : account[0], account == null ? null : account[1]);
                setParameterAuthentication(token == null ? null : "app_session", token);
            } else {
                log.warn("CSA Credentialservice not active");
            }
            initializedAuth = true;
        }
    }

    /**
     * The account to authenticate with as {user, password}, or null if there is none. The environment variables
     * win; the deprecated properties are the backup. Both or nothing: a user with no password is a half configured
     * account, not one to send.
     */
    private String[] resolveAccount() {
        String[] fromEnv = completeAccount(getenv(CsaAuthConfiguration.USER_ENV),
                getenv(CsaAuthConfiguration.PASSWORD_ENV), CsaAuthConfiguration.PASSWORD_ENV);
        if (fromEnv != null) {
            return fromEnv;
        }
        String[] fromProperties = completeAccount(config.getUser(), config.getPassword(),
                CsaAuthConfiguration.PASSWORD_KEY);
        if (fromProperties != null) {
            warnOnce("{} and {} are deprecated. Set {} and {} instead.",
                    CsaAuthConfiguration.USER_KEY, CsaAuthConfiguration.PASSWORD_KEY,
                    CsaAuthConfiguration.USER_ENV, CsaAuthConfiguration.PASSWORD_ENV);
        }
        return fromProperties;
    }

    private String[] completeAccount(String user, String password, String passwordName) {
        if (Strings.isNullOrEmpty(user)) {
            return null;
        }
        if (Strings.isNullOrEmpty(password)) {
            warnOnce("CSA service has a user but no password, so the user is ignored. Set {}.", passwordName);
            return null;
        }
        return new String[]{user, password};
    }

    /** Auth is re-initialized on every failed request, so each message is a warning only the first time. */
    private void warnOnce(String message, Object... args) {
        if (warned.add(message)) {
            log.warn(message, args);
        } else {
            log.debug(message, args);
        }
    }

    String getenv(String name) {
        return System.getenv(name);
    }

    /**
     * Get the path, retrying once with new auth on failure. A timeout is not retried: CSA is slow, not
     * misconfigured, and a retry would pin the caller for another full timeout.
     */
    Map<String, Object> jsonGetWithRetry(String path) throws IOException {
        initAuth();
        try {
            return jsonGet(path);
        } catch (SocketTimeoutException e) {
            throw e;
        } catch (IOException ioe) {
            return initializeAndRetry(path, ioe);
        }
    }

    Map<String, Object> initializeAndRetry(String path) throws IOException {
        return initializeAndRetry(path, null);
    }

    private Map<String, Object> initializeAndRetry(String path, IOException firstFailure) throws IOException {
        try {
            // Reset and re-initialize under one lock, so a concurrent initAuth can't undo the reset.
            synchronized (this) {
                initializedAuth = false;
                initAuth();
            }
            return jsonGet(path);
        } catch (IOException | RuntimeException e) {
            // Keep the failure that started the retry: it is the one that says what went wrong first.
            if (firstFailure != null && firstFailure != e) {
                e.addSuppressed(firstFailure);
            }
            throw e;
        }
    }

    public String getSystemAppSession() {
        try (Connection conn = Db.getPool(authConfig.sessioncheckerDbUrl(), authConfig.sessioncheckerUsername(), authConfig.sessioncheckerPassword()).getConnection()) {
            if (conn == null) {
                throw new SQLException("Unable to get a proper connection to database at " + LogRedaction.safeConnectionUrl(authConfig.sessioncheckerDbUrl()) + " with user " + authConfig.sessioncheckerUsername());
            }
            return GorAuthFactory.getSystemAppSession(conn, null);
        } catch (SQLException e) {
            throw new GorSystemException("Error reading project id from the db!", e);
        }
    }

    boolean isConfigured() {
        return !Strings.isNullOrEmpty(config.getAuthApiEndpoint());
    }


}
