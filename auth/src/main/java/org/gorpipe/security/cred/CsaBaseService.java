package org.gorpipe.security.cred;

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

/**
 * Call csa auth api to get credentials and auth details stored in csa system.
 */
abstract class CsaBaseService extends HttpJsonServiceClient {
    private final static Logger log = LoggerFactory.getLogger(CsaBaseService.class);

    private CsaAuthConfiguration config;
    private AuthConfig authConfig;

    boolean initializedAuth = false;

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
            log.debug("Initializing with config: host: {}, user: {}", config.getAuthApiEndpoint(), config.getUser());
            if (isConfigured()) {
                setHttpPath(config.getAuthApiEndpoint());
                // The SYS_ sessions belong to human admins, see CsaAuthConfiguration.allowSystemSession.
                // Both or nothing: a user with no password is a half configured account, not one to send.
                boolean hasUser = !Strings.isNullOrEmpty(config.getUser());
                boolean basicAuth = hasUser && !Strings.isNullOrEmpty(config.getPassword());
                if (hasUser && !basicAuth) {
                    log.warn("CSA service has a user but no password, so the user is ignored. Configure {} or {}.",
                            CsaAuthConfiguration.PASSWORD_KEY, CsaAuthConfiguration.PASSWORD_ENV);
                }
                String token = !basicAuth && config.allowSystemSession() ? getSystemAppSession() : null;
                if (basicAuth) {
                    setBasicAuthentication(config.getUser(), config.getPassword());
                } else if (token != null) {
                    log.warn("CSA service authenticating with a system admin's app session. Configure {} and {} instead.",
                            CsaAuthConfiguration.USER_KEY, CsaAuthConfiguration.PASSWORD_KEY);
                } else {
                    log.warn("CSA Credentialservice active with no authentication information. Configure {} and {}.",
                            CsaAuthConfiguration.USER_KEY, CsaAuthConfiguration.PASSWORD_KEY);
                }
                // Set last and always, so a re-initialization never keeps a session from an earlier attempt.
                setParameterAuthentication(token == null ? null : "app_session", token);
            } else {
                log.warn("CSA Credentialservice not active");
            }
            initializedAuth = true;
        }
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
            return initializeAndRetry(path);
        }
    }

    Map<String, Object> initializeAndRetry(String path) throws IOException {
        // Reset and re-initialize under one lock, so a concurrent initAuth can't undo the reset.
        synchronized (this) {
            initializedAuth = false;
            initAuth();
        }
        return jsonGet(path);
    }

    public String getSystemAppSession() {
        try (Connection conn = Db.getPool(authConfig.sessioncheckerDbUrl(), authConfig.sessioncheckerUsername(), authConfig.sessioncheckerPassword()).getConnection()) {
            if (conn == null) {
                throw new SQLException("Unable to get a proper connection to database at " + authConfig.sessioncheckerDbUrl() + " with user " + authConfig.sessioncheckerUsername());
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
