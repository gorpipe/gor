package org.gorpipe.gor.manager;

import org.gorpipe.gor.table.provider.ProviderMode;
import org.junit.AfterClass;
import org.junit.BeforeClass;

/**
 * ENGKNOW-4385: {@link UTestBucketManager} with dictionary reads through a table provider.
 */
public class UTestBucketManagerViaTableProvider extends UTestBucketManager {

    @BeforeClass
    public static void enableProvider() {
        ProviderMode.enable();
    }

    @AfterClass
    public static void disableProvider() {
        ProviderMode.disableAndCheck();
    }
}
