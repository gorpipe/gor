package org.gorpipe.gor.driver;

import org.gorpipe.base.config.ConfigManager;
import org.gorpipe.exceptions.GorResourceException;
import org.gorpipe.gor.driver.meta.SourceReference;
import org.gorpipe.gor.driver.providers.stream.sources.file.FileSourceProvider;
import org.gorpipe.gor.driver.providers.stream.sources.http.HTTPSourceProvider;
import org.gorpipe.gor.driver.providers.stream.sources.http.HTTPSourceType;
import org.junit.Test;

import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class UTestMissingDriver {

    /** All drivers are on the test classpath, so leave the cloud drivers out by hand. */
    private final PluggableGorDriver driver = new PluggableGorDriver(
            Set.of(new FileSourceProvider(), new HTTPSourceProvider()),
            ConfigManager.getPrefixConfig("gor", GorDriverConfig.class));

    private static String message(PluggableGorDriver driver, String url) {
        return assertThrows(GorResourceException.class, () -> driver.getDataSource(new SourceReference(url))).getMessage();
    }

    @Test
    public void namesTheModule() {
        assertEquals("No driver found for file s3://b/f.gor. Add the module gor-drivers-s3 to read it.",
                message(driver, "s3://b/f.gor").split("\n")[0]);

        for (String url : List.of("S3://b/f.gor", "s3data://shared/f.gor", "s3datafile://shared/f.gor", "s3region://shared/f.gor",
                "s3regionfile://shared/f.gor", "s3global://shared/f.gor", "s3globalfile://shared/f.gor")) {
            assertTrue(url, message(driver, url).contains("gor-drivers-s3"));
        }
        assertTrue(message(driver, "oci://b/f.gor").contains("gor-drivers-oci"));
        assertTrue(message(driver, "oc://b/f.gor").contains("gor-drivers-oci"));
        assertTrue(message(driver, "gs://b/f.gor").contains("gor-drivers-gcs"));
        assertTrue(message(driver, "az://b/f.gor").contains("gor-drivers-azure"));
    }

    @Test
    public void unknownSchemeGetsNoHint() {
        assertFalse(message(driver, "bla://b/f.gor").contains("gor-drivers"));
    }

    @Test
    public void installedDriverGetsNoHint() {
        assertFalse(message(PluggableGorDriver.instance(), "s3data://nosuch/f.gor").contains("gor-drivers"));
    }

    /** Public objects can be read over plain HTTP, so this address is not reported as missing a driver. */
    @Test
    public void ociHttpsAddressFallsBackToHttp() throws Exception {
        var source = driver.resolveDataSource(new SourceReference(
                "https://ns.objectstorage.us-ashburn-1.oci.customer-oci.com/n/ns/b/bucket/o/f.gor"));
        assertEquals(HTTPSourceType.HTTP, source.getSourceType());
    }
}
