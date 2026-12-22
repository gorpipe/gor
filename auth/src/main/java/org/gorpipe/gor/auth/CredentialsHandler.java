package org.gorpipe.gor.auth;

import org.gorpipe.security.cred.CsaCredentialService;
import org.gorpipe.exceptions.GorSystemException;
import org.gorpipe.base.security.BundledCredentials;
import org.gorpipe.base.security.LocalCredentials;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class CredentialsHandler {

    private static final Logger log = LoggerFactory.getLogger(CredentialsHandler.class);

    private CredentialsHandler() {
        //not called
    }

    public static String makeSecurityContextString(String securityContext, GorAuthFactory gorAuthFactory, GorAuthInfo info,
                                                   CsaCredentialService csaSecurityService, BundledCredentials bundledCredentialsFromRequest) {
        BundledCredentials bundledCredentials = getBundledCredentials(gorAuthFactory, info, csaSecurityService, securityContext, bundledCredentialsFromRequest);
        return " -Z '" + bundledCredentials.addToSecurityContext(securityContext) + "'";
    }

    private static BundledCredentials getBundledCredentials(GorAuthFactory gorAuthFactory, GorAuthInfo info, CsaCredentialService csaSecurityService, String securityContext, BundledCredentials bundledCredentialsFromRequest) {
        BundledCredentials bundledCredentialsFromCredService = null;
        boolean credServiceFailed = false;
        if (!gorAuthFactory.isNoneSecurityPolicy() && csaSecurityService != null) {
            try {
                bundledCredentialsFromCredService = csaSecurityService.getCredentials(info);
            } catch (Exception e) {
                credServiceFailed = true;
                log.error("Error getting credentials from credentials service.  Will continue with credentials from security context.", e);
            }
        }

        // Without the Credential Service's answer we do not know if it has more specific credentials than the local
        // ones, and using the wrong ones could read from or write to the wrong bucket.
        if (!credServiceFailed) {
            bundledCredentialsFromCredService = withLocalCredentials(info, bundledCredentialsFromCredService);
        }

        // The credentials from the request take precedence over the ones from the Credential Service and local ones
        BundledCredentials bundledCredentials = BundledCredentials.mergeBundledCredentials(bundledCredentialsFromCredService, bundledCredentialsFromRequest);

        if (bundledCredentials == null) {
            bundledCredentials = BundledCredentials.fromSecurityContext(securityContext);
        }

        return bundledCredentials;
    }

    /**
     * Combine the credentials the Credential Service has for a user in a project with the local ones
     * ({@link LocalCredentials}).  The most specific owner wins, the Credential Service if both have the same.
     *
     * @param info        the user (or a service, by its name) and project
     * @param credentials the credentials from the Credential Service, null if there are none
     * @return the combined credentials, <code>credentials</code> itself if there are no local ones
     */
    public static BundledCredentials withLocalCredentials(GorAuthInfo info, BundledCredentials credentials) {
        if (info == null) {
            return credentials;
        }
        String organizationId = info.getOrganizationId() > 0 ? String.valueOf(info.getOrganizationId()) : null;
        BundledCredentials local = LocalCredentials.get(info.getProject(), info.getUsername(), organizationId);
        return local.isEmpty() ? credentials : BundledCredentials.combineByOwner(credentials, local);
    }
}
