package org.gorpipe.oci.driver;

import org.gorpipe.base.security.BundledCredentials;
import org.gorpipe.base.security.Credentials;

import static org.gorpipe.oci.driver.OCIUrl.DEFAULT_OCI_ENDPOINT;

class OCITestUtils {

    private OCITestUtils() {}

    static String securityContext(String tenant, String user, String secret, String fingerprint) {
        // Credentials for gor_unittest user in nextcode OCI account
        Credentials cred = new Credentials.Builder().service("oci")
                .lookupKey("gdb-gor-test-data-dev")
                .set(Credentials.Attr.API_ENDPOINT, DEFAULT_OCI_ENDPOINT)
                .set(Credentials.Attr.REALM, tenant)
                .set(Credentials.Attr.KEY, fingerprint)
                .set(Credentials.Attr.SECRET, secret)
                .set(Credentials.Attr.SCOPE, user)
                .build();
        Credentials bogus = new Credentials.Builder().service("oci")
                .lookupKey("bla")
                .set(Credentials.Attr.REALM, "DummyTenant")
                .set(Credentials.Attr.KEY, "DummyFingerprint")
                .set(Credentials.Attr.SECRET, "DummySecret")
                .set(Credentials.Attr.SCOPE, "DummyUser")
                .build();
        BundledCredentials creds = new BundledCredentials.Builder().addCredentials(bogus, cred).build();
        return creds.addToSecurityContext(null);
    }
}
