package org.gorpipe.security.cred;

import org.gorpipe.base.config.annotations.Documentation;
import org.aeonbits.owner.Config;

/**
 * Configuration for CSA auth service
 * <p>
 * Created by villi on 02/04/16.
 */
public interface CsaAuthConfiguration extends Config {
    String ENDPOINT_KEY = "csa.auth.service.endpoint";
    String USER_KEY = "csa.auth.service.user";
    String PASSWORD_KEY = "csa.auth.service.password";
    String ALLOW_SYSTEM_SESSION_KEY = "csa.auth.service.allow.system.session";
    String CONNECT_TIMEOUT_KEY = "csa.auth.service.connect.timeout.ms";
    String READ_TIMEOUT_KEY = "csa.auth.service.read.timeout.ms";

    String[] KEYS = {ENDPOINT_KEY, USER_KEY, PASSWORD_KEY};

    /**
     * Api endpoint prefix - including protocol and trailing slash (e.g. https://dev.nextcode.com/csa/)
     */
    @Key(ENDPOINT_KEY)
    @Documentation("Api endpoint for credential service including protocol and trailing slash - e.g. https://dev.nextcode.com/csa/")
    String getAuthApiEndpoint();

    @Key(USER_KEY)
    @Documentation("Username to authenticate against credential service. Not needed if system can authenticate itself.")
    String getUser();

    @Key(PASSWORD_KEY)
    @Documentation("Password to authenticate  against credential service. Not needed if system can authenticate itself.")
    String getPassword();

    @Key(ALLOW_SYSTEM_SESSION_KEY)
    @DefaultValue("true")
    @Documentation("When no user is configured, authenticate with a system admin's SYS_ app session read from the "
            + "CSA database. Those sessions belong to human admins, and CSA treats every call made with one as that "
            + "admin's client being active, so configure a user and password instead. Still on by default, so "
            + "deployments can be configured before the fallback is turned off.")
    default boolean allowSystemSession() {
        // Only for hand-written implementations; a config built by ConfigManager reads the key above.
        return true;
    }

    @Key(CONNECT_TIMEOUT_KEY)
    @DefaultValue("5000")
    @Documentation("Connect timeout in milliseconds for calls to the credential service. Non-positive values use the default.")
    int getConnectTimeoutMs();

    @Key(READ_TIMEOUT_KEY)
    @DefaultValue("10000")
    @Documentation("Read timeout in milliseconds for calls to the credential service. Non-positive values use the default.")
    int getReadTimeoutMs();
}
