package org.gorpipe.security.cred;

import org.gorpipe.base.config.ConfigManager;
import org.gorpipe.gor.auth.AuthConfig;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

/**
 * How the CSA services authenticate themselves. The SYS_ app sessions in the CSA database belong to human
 * system admins, and CSA marks a session as active on every call made with it, so sending one as the system
 * identity blocks that admin's client launch. Configuring a user avoids it, and the fallback can be turned off.
 */
public class UTestCsaSystemAuth {

    private static final String ENDPOINT = "http://127.0.0.1:1/csa/";
    private static final String BORROWED_SESSION = "SYS_borrowed";

    @Test
    public void doesNotBorrowAppSessionWhenTurnedOff() {
        CsaApiService service = serviceWithSystemSession(config(null, null, "false"));

        service.initAuth();

        verify(service, never()).getSystemAppSession();
        Assert.assertEquals(ENDPOINT + "api/projects/p", service.makeUrl("api/projects/p"));
    }

    @Test
    public void configuredUserNeverBorrowsAppSession() {
        CsaApiService service = serviceWithSystemSession(config("svcUser", "svcPass", null));

        service.initAuth();

        verify(service, never()).getSystemAppSession();
        Assert.assertEquals(ENDPOINT + "api/projects/p", service.makeUrl("api/projects/p"));
    }

    @Test
    public void borrowsAppSessionByDefaultWithoutUser() {
        CsaApiService service = serviceWithSystemSession(config(null, null, null));

        service.initAuth();

        Assert.assertEquals(ENDPOINT + "api/projects/p?app_session=" + BORROWED_SESSION,
                service.makeUrl("api/projects/p"));
    }

    @Test
    public void emptyUserCountsAsUnset() {
        CsaApiService turnedOff = serviceWithSystemSession(config("", "", "false"));
        turnedOff.initAuth();
        verify(turnedOff, never()).getSystemAppSession();
        Assert.assertEquals(ENDPOINT + "api/projects/p", turnedOff.makeUrl("api/projects/p"));

        CsaApiService byDefault = serviceWithSystemSession(config("", "", null));
        byDefault.initAuth();
        Assert.assertEquals(ENDPOINT + "api/projects/p?app_session=" + BORROWED_SESSION,
                byDefault.makeUrl("api/projects/p"));
    }

    @Test
    public void userAndPasswordDefaultToEnvironmentVariables() {
        Map<String, String> env = Map.of(CsaAuthConfiguration.USER_ENV, "envUser",
                CsaAuthConfiguration.PASSWORD_ENV, "envPass");
        CsaAuthConfiguration config = ConfigManager.createConfig(CsaAuthConfiguration.class,
                Map.of(CsaAuthConfiguration.ENDPOINT_KEY, ENDPOINT), env);
        Assert.assertEquals("envUser", config.getUser());
        Assert.assertEquals("envPass", config.getPassword());

        CsaApiService service = serviceWithSystemSession(config);
        service.initAuth();
        verify(service, never()).getSystemAppSession();

        CsaAuthConfiguration explicit = ConfigManager.createConfig(CsaAuthConfiguration.class,
                Map.of(CsaAuthConfiguration.USER_KEY, "svcUser", CsaAuthConfiguration.PASSWORD_KEY, "svcPass"), env);
        Assert.assertEquals("svcUser", explicit.getUser());
        Assert.assertEquals("svcPass", explicit.getPassword());
    }

    @Test
    public void userWithoutPasswordCountsAsUnset() {
        CsaApiService service = serviceWithSystemSession(config("svcUser", "", null));

        service.initAuth();

        Assert.assertEquals(ENDPOINT + "api/projects/p?app_session=" + BORROWED_SESSION,
                service.makeUrl("api/projects/p"));
    }

    @Test
    public void retryWithoutSessionDropsOldSession() throws IOException {
        CsaApiService service = serviceWithSystemSession(config(null, null, "true"));
        service.initAuth();
        doReturn(null).when(service).getSystemAppSession();
        doReturn(Collections.emptyMap()).when(service).jsonGet("api/projects/p");

        service.initializeAndRetry("api/projects/p");

        Assert.assertEquals(ENDPOINT + "api/projects/p", service.makeUrl("api/projects/p"));
    }

    private static CsaApiService serviceWithSystemSession(CsaAuthConfiguration config) {
        CsaApiService service = spy(new CsaApiService(config, mock(AuthConfig.class)));
        doReturn(BORROWED_SESSION).when(service).getSystemAppSession();
        return service;
    }

    private static CsaAuthConfiguration config(String user, String password, String allowSystemSession) {
        Map<String, String> overrides = new HashMap<>();
        overrides.put(CsaAuthConfiguration.ENDPOINT_KEY, ENDPOINT);
        if (user != null) {
            overrides.put(CsaAuthConfiguration.USER_KEY, user);
            overrides.put(CsaAuthConfiguration.PASSWORD_KEY, password);
        }
        if (allowSystemSession != null) {
            overrides.put(CsaAuthConfiguration.ALLOW_SYSTEM_SESSION_KEY, allowSystemSession);
        }
        return ConfigManager.createConfig(CsaAuthConfiguration.class, overrides);
    }
}
