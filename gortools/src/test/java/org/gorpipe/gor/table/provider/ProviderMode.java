package org.gorpipe.gor.table.provider;

import org.junit.Assert;

/**
 * Runs a test class with {@link TableClassesTableProvider} registered, so GOR's dictionary reads go through the
 * provider path (ENGKNOW-4385).  Use from @BeforeClass / @AfterClass.
 */
public final class ProviderMode {

    private static TableClassesTableProvider provider;

    private ProviderMode() {}

    public static synchronized void enable() {
        enable(false);
    }

    /**
     * @param strict rethrow provider failures instead of falling back to the file, so divergences are not hidden.
     */
    public static synchronized void enable(boolean strict) {
        provider = new TableClassesTableProvider();
        TableProviders.resetCounters();
        TableProviders.setStrict(strict);
        TableProviders.register(provider);
    }

    /**
     * Unregister and check the provider was used and never failed.
     */
    public static synchronized void disableAndCheck() {
        TableProviders.unregister(provider);
        TableProviders.setStrict(false);
        long served = TableProviders.getServedCount();
        long errors = TableProviders.getErrorCount();
        System.out.printf("ProviderMode: served=%d (gord=%d, nord=%d) notServed=%d errors=%d%n",
                served, provider.gordServed.get(), provider.nordServed.get(), TableProviders.getNotServedCount(), errors);
        Assert.assertTrue("Provider was never used", served > 0);
        // Outside strict mode a failing provider falls back to the file read, so the queries would still pass.
        Assert.assertEquals("Provider errors", 0, errors);
    }
}
