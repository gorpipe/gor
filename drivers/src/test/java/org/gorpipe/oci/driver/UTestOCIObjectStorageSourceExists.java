package org.gorpipe.oci.driver;

import com.oracle.bmc.model.BmcException;
import com.oracle.bmc.objectstorage.ObjectStorageAsync;
import com.oracle.bmc.objectstorage.requests.HeadObjectRequest;
import org.gorpipe.exceptions.GorResourceException;
import org.gorpipe.gor.driver.meta.SourceReference;
import org.junit.Test;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class UTestOCIObjectStorageSourceExists {

    /** The path is random because object metadata is cached between sources. */
    private static OCIObjectStorageSource sourceFailingWith(int statusCode) throws Exception {
        ObjectStorageAsync client = mock(ObjectStorageAsync.class);
        when(client.headObject(any(HeadObjectRequest.class), any()))
                .thenReturn(CompletableFuture.failedFuture(
                        new BmcException(statusCode, "TestServiceCode", "test", "test-opc-request-id")));
        return new OCIObjectStorageSource(client, new SourceReference(
                "https://ns.objectstorage.us-ashburn-1.oci.customer-oci.com/n/ns/b/thebucket/o/" + UUID.randomUUID()));
    }

    @Test
    public void missingObjectDoesNotExist() throws Exception {
        assertFalse(sourceFailingWith(404).exists());
    }

    @Test
    public void otherErrorsAreNotReportedAsMissing() throws Exception {
        var source = sourceFailingWith(403);
        assertThrows(GorResourceException.class, source::exists);
    }
}
