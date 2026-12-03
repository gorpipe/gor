package gorsat;

import org.gorpipe.gor.table.provider.ProviderMode;
import org.junit.AfterClass;
import org.junit.BeforeClass;

/**
 * ENGKNOW-4385: {@link UTestDictionary} through a table provider, no fallback (strict).
 */
public class UTestDictionaryStrictTableProvider extends UTestDictionary {

    @BeforeClass
    public static void enableProvider() {
        ProviderMode.enable(true);
    }

    @AfterClass
    public static void disableProvider() {
        ProviderMode.disableAndCheck();
    }
}
