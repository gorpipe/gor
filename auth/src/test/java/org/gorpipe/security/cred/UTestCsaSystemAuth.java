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
 * identity blocks that admin's client launch. A service must only do so when explicitly told to.
 */
public class UTestCsaSystemAuth {

    private static final String ENDPOINT = "http://127.0.0.1:1/csa/";
    private static final String BORROWED_SESSION = "SYS_borrowed";

    @Test
    public void doesNotBorrowAppSessionByDefault() {
        CsaApiService service = serviceWithSystemSession(config(null, null, null));

        service.initAuth();

        verify(service, never()).getSystemAppSession();
        Assert.assertEquals(ENDPOINT + "api/projects/p", service.makeUrl("api/projects/p"));
    }

    @Test
    public void configuredUserWinsOverAllowedAppSession() {
        CsaApiService service = serviceWithSystemSession(config("svcUser", "svcPass", "true"));

        service.initAuth();

        verify(service, never()).getSystemAppSession();
        Assert.assertEquals(ENDPOINT + "api/projects/p", service.makeUrl("api/projects/p"));
    }

    @Test
    public void borrowsAppSessionOnlyWhenExplicitlyAllowed() {
        CsaApiService service = serviceWithSystemSession(config(null, null, "true"));

        service.initAuth();

        Assert.assertEquals(ENDPOINT + "api/projects/p?app_session=" + BORROWED_SESSION,
                service.makeUrl("api/projects/p"));
    }

    @Test
    public void emptyUserCountsAsUnset() {
        CsaApiService notAllowed = serviceWithSystemSession(config("", "", null));
        notAllowed.initAuth();
        verify(notAllowed, never()).getSystemAppSession();
        Assert.assertEquals(ENDPOINT + "api/projects/p", notAllowed.makeUrl("api/projects/p"));

        CsaApiService allowed = serviceWithSystemSession(config("", "", "true"));
        allowed.initAuth();
        Assert.assertEquals(ENDPOINT + "api/projects/p?app_session=" + BORROWED_SESSION,
                allowed.makeUrl("api/projects/p"));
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
