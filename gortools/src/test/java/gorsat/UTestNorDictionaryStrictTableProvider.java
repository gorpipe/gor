package gorsat;

import org.gorpipe.gor.table.provider.ProviderMode;
import org.junit.AfterClass;
import org.junit.BeforeClass;

/**
 * ENGKNOW-4385: {@link UTestNorDictionary} through a table provider, no fallback (strict).
 */
public class UTestNorDictionaryStrictTableProvider extends UTestNorDictionary {

    @BeforeClass
    public static void enableProvider() {
        ProviderMode.enable(true);
    }

    @AfterClass
    public static void disableProvider() {
        ProviderMode.disableAndCheck();
    }
}
