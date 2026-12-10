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
    /** Environment variables holding the account. Plain names, as dotted ones do not survive every shell. */
    String USER_ENV = "CSA_API_USER";
    String PASSWORD_ENV = "CSA_API_PASS";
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
    @DisableFeature({DisableableFeature.VARIABLE_EXPANSION, DisableableFeature.PARAMETER_FORMATTING})
    @Documentation("Deprecated, set the environment variables " + USER_ENV + " and " + PASSWORD_ENV + " instead; "
            + "they win over this. Username to authenticate against credential service. Used only together with a "
            + "password; without both the service falls back to a system app session, see "
            + ALLOW_SYSTEM_SESSION_KEY + ".")
    String getUser();

    // Taken as is: no variable expansion or formatting, so a password can hold any character.
    @Key(PASSWORD_KEY)
    @DisableFeature({DisableableFeature.VARIABLE_EXPANSION, DisableableFeature.PARAMETER_FORMATTING})
    @Documentation("Deprecated, see " + USER_KEY + ". Password to authenticate against credential service.")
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
