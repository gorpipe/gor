package org.gorpipe.gor.auth;

import org.gorpipe.base.security.BundledCredentials;
import org.gorpipe.base.security.Credentials;
import org.gorpipe.base.security.LocalCredentialsTestSupport;
import org.gorpipe.security.cred.CsaCredentialService;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class UTestCredentialsHandler {

    private static final GorAuthInfo JOE_IN_A = new GeneralAuthInfo("project_a", "joe", List.of());
    private static final GorAuthInfo JOE_IN_B = new GeneralAuthInfo("project_b", "joe", List.of());

    private final GorAuthFactory authFactory = mock(GorAuthFactory.class);
    private final CsaCredentialService csa = mock(CsaCredentialService.class);

    @Before
    public void setUp() {
        LocalCredentialsTestSupport.install("{\"credentials\": ["
                + "{\"service\": \"s3data\", \"lookup_key\": \"local-a\", \"owner_type\": \"Project\","
                + " \"owner_id\": \"project_a\", \"credential_attributes\": {\"key\": \"local-a\"}},"
                + "{\"service\": \"s3data\", \"lookup_key\": \"local-sys\", \"owner_type\": \"System\","
                + " \"credential_attributes\": {\"key\": \"local-sys\"}}]}");
    }

    @After
    public void tearDown() {
        LocalCredentialsTestSupport.reset();
    }

    @Test
    public void localCredentialsAreForTheProjectOfTheRequest() {
        Assert.assertEquals("local-a", s3data(JOE_IN_A, null, null));
        Assert.assertEquals("local-sys", s3data(JOE_IN_B, null, null));
    }

    @Test
    public void credentialServiceAndLocalAreCombinedByOwner() {
        when(csa.getCredentials(any(GorAuthInfo.class))).thenReturn(bundle(Credentials.OwnerType.System, "csa-sys"));
        Assert.assertEquals("local project before service system", "local-a", s3data(JOE_IN_A, csa, null));
        Assert.assertEquals("the service on a tie", "csa-sys", s3data(JOE_IN_B, csa, null));

        when(csa.getCredentials(any(GorAuthInfo.class))).thenReturn(bundle(Credentials.OwnerType.Project, "csa-project"));
        Assert.assertEquals("the service on a tie", "csa-project", s3data(JOE_IN_A, csa, null));
        Assert.assertEquals("service project before local system", "csa-project", s3data(JOE_IN_B, csa, null));
    }

    @Test
    public void credentialsOfTheRequestAreCombinedByOwner() {
        BundledCredentials system = bundle(Credentials.OwnerType.System, "request-sys");
        BundledCredentials project = bundle(Credentials.OwnerType.Project, "request-project");

        Assert.assertEquals("local project before request system", "local-a", s3data(JOE_IN_A, null, system));
        Assert.assertEquals("the request on a tie", "request-sys", s3data(JOE_IN_B, null, system));
        Assert.assertEquals("the request on a tie", "request-project", s3data(JOE_IN_A, null, project));

        when(csa.getCredentials(any(GorAuthInfo.class))).thenReturn(bundle(Credentials.OwnerType.Project, "csa-project"));
        Assert.assertEquals("service project before request system", "csa-project", s3data(JOE_IN_B, csa, system));
        Assert.assertEquals("the request on a tie", "request-project", s3data(JOE_IN_B, csa, project));
        Assert.assertEquals("no credentials in the request", "csa-project", s3data(JOE_IN_B, csa, BundledCredentials.emptyCredentials()));
    }

    @Test
    public void localAndRequestCredentialsAreUsedWhenTheCredentialServiceFails() {
        when(csa.getCredentials(any(GorAuthInfo.class))).thenThrow(new IllegalStateException("down"));

        Assert.assertEquals("local-a", s3data(JOE_IN_A, csa, null));
        Assert.assertEquals("local-sys", s3data(JOE_IN_B, csa, null));
        Assert.assertEquals("request", s3data(JOE_IN_A, csa, bundle(Credentials.OwnerType.Project, "request")));
    }

    @Test
    public void withoutLocalCredentialsNothingChanges() {
        LocalCredentialsTestSupport.reset();
        Assert.assertNull(s3data(JOE_IN_A, null, null));
        BundledCredentials fromCsa = bundle(Credentials.OwnerType.System, "csa-sys");
        Assert.assertSame(fromCsa, CredentialsHandler.withLocalCredentials(JOE_IN_A, fromCsa));
    }

    /**
     * The bucket s3data would use: the credential with the most specific owner in the security context.
     */
    private String s3data(GorAuthInfo info, CsaCredentialService service, BundledCredentials fromRequest) {
        String context = CredentialsHandler.makeSecurityContextString("dbscope=project_id#int#1", authFactory, info, service, fromRequest);
        return BundledCredentials.fromSecurityContext(context).getCredentialsForService("s3data").stream()
                .min(java.util.Comparator.comparing(Credentials::getOwnerType)).map(Credentials::getLookupKey).orElse(null);
    }

    private static BundledCredentials bundle(Credentials.OwnerType ownerType, String bucket) {
        return new BundledCredentials.Builder().addCredentials(new Credentials.Builder().service("s3data")
                .lookupKey(bucket).ownerType(ownerType).ownerId("x").set(Credentials.Attr.KEY, bucket).build()).build();
    }
}
