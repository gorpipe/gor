package gorsat;

import org.gorpipe.gor.table.provider.ProviderMode;
import org.junit.AfterClass;
import org.junit.BeforeClass;

/**
 * ENGKNOW-4385: {@link UTestDictionary} with dictionary reads through a table provider.
 */
public class UTestDictionaryViaTableProvider extends UTestDictionary {

    @BeforeClass
    public static void enableProvider() {
        ProviderMode.enable();
    }

    @AfterClass
    public static void disableProvider() {
        ProviderMode.disableAndCheck();
    }
}
