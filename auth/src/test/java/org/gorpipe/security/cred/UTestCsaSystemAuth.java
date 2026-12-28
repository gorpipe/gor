package org.gorpipe.security.cred;

import org.gorpipe.base.config.ConfigManager;
import org.gorpipe.exceptions.GorSystemException;
import org.gorpipe.gor.auth.AuthConfig;
import org.junit.Assert;
import org.junit.Test;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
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
    public void accountFromEnvironmentNeverBorrowsAppSession() {
        CsaApiService service = serviceWithSystemSession(config(null, null, null));
        setEnv(service, "envUser", "envPass");

        service.initAuth();

        verify(service).setBasicAuthentication("envUser", "envPass");
        verify(service, never()).getSystemAppSession();
        Assert.assertEquals(ENDPOINT + "api/projects/p", service.makeUrl("api/projects/p"));
    }

    @Test
    public void environmentWinsOverDeprecatedProperties() {
        CsaApiService service = serviceWithSystemSession(config("svcUser", "svcPass", null));
        setEnv(service, "envUser", "envPass");

        service.initAuth();

        verify(service).setBasicAuthentication("envUser", "envPass");
        verify(service, never()).setBasicAuthentication("svcUser", "svcPass");
    }

    @Test
    public void halfAccountInEnvironmentFallsBackToProperties() {
        CsaApiService service = serviceWithSystemSession(config("svcUser", "svcPass", null));
        setEnv(service, "envUser", null);

        service.initAuth();

        verify(service).setBasicAuthentication("svcUser", "svcPass");
    }

    @Test
    public void passwordIsTakenAsIs() {
        String password = "50%off ${HOME} %s {0}";
        CsaApiService fromProperty = serviceWithSystemSession(config("svcUser", password, null));
        fromProperty.initAuth();
        verify(fromProperty).setBasicAuthentication("svcUser", password);

        CsaApiService fromEnv = serviceWithSystemSession(config(null, null, null));
        setEnv(fromEnv, "envUser", password);
        fromEnv.initAuth();
        verify(fromEnv).setBasicAuthentication("envUser", password);
    }

    @Test
    public void accountReplacesSessionFromEarlierAttempt() throws IOException {
        CsaApiService service = serviceWithSystemSession(config(null, null, null));
        service.initAuth();
        Assert.assertEquals(ENDPOINT + "api/projects/p?app_session=" + BORROWED_SESSION,
                service.makeUrl("api/projects/p"));
        setEnv(service, "envUser", "envPass");
        doReturn(Collections.emptyMap()).when(service).jsonGet("api/projects/p");

        service.initializeAndRetry("api/projects/p");

        Assert.assertEquals(ENDPOINT + "api/projects/p", service.makeUrl("api/projects/p"));
    }

    @Test
    public void failedSessionLookupOnRetryDropsOldSessionAndKeepsFirstFailure() throws IOException {
        CsaApiService service = serviceWithSystemSession(config(null, null, null));
        IOException first = new IOException("first");
        doThrow(first).when(service).jsonGet("api/projects/p");
        service.initAuth();
        doThrow(new GorSystemException("db down", null)).when(service).getSystemAppSession();

        try {
            service.jsonGetWithRetry("api/projects/p");
            Assert.fail("expected the lookup failure");
        } catch (GorSystemException e) {
            Assert.assertArrayEquals(new Throwable[]{first}, e.getSuppressed());
        }
        Assert.assertEquals(ENDPOINT + "api/projects/p", service.makeUrl("api/projects/p"));
    }

    @Test
    public void failureMessageHoldsNoQueryString() {
        IOException clean = HttpJsonServiceClient.withoutQueryString(
                new IOException("Server returned HTTP response code: 500 for URL: http://h/csa/api/p?app_session=SYS_x"));
        Assert.assertFalse(clean.getMessage(), clean.getMessage().contains("SYS_x"));
        Assert.assertTrue(clean.getMessage(), clean.getMessage().contains("http://h/csa/api/p"));

        IOException refused = new java.net.ConnectException("Connection refused");
        Assert.assertSame(refused, HttpJsonServiceClient.withoutQueryString(refused));

        IOException notFound = HttpJsonServiceClient.withoutQueryString(
                new FileNotFoundException("http://h/csa/api/p?app_session=SYS_x"));
        Assert.assertTrue(notFound instanceof FileNotFoundException);
        Assert.assertFalse(notFound.getMessage(), notFound.getMessage().contains("SYS_x"));
    }

    @Test
    public void appSessionKeyIsRedactedFromPathsAndFailures() {
        Assert.assertEquals("api/app_sessions/...", HttpJsonServiceClient.redactPath("api/app_sessions/SESSION_SENTINEL"));
        Assert.assertEquals("api/projects/p", HttpJsonServiceClient.redactPath("api/projects/p"));

        IOException clean = HttpJsonServiceClient.withoutQueryString(
                new IOException("Server returned HTTP response code: 500 for URL: http://h/csa/api/app_sessions/SESSION_SENTINEL"));
        Assert.assertFalse("app session key in failure message", clean.getMessage().contains("SESSION_SENTINEL"));
        Assert.assertTrue(clean.getMessage(), clean.getMessage().contains("http://h/csa/api/app_sessions/"));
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
        // Never the environment of the machine running the test.
        setEnv(service, null, null);
        return service;
    }

    private static void setEnv(CsaApiService service, String user, String password) {
        doReturn(user).when(service).getenv(CsaAuthConfiguration.USER_ENV);
        doReturn(password).when(service).getenv(CsaAuthConfiguration.PASSWORD_ENV);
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
