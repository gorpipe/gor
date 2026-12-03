package gorsat;

import org.gorpipe.gor.table.provider.ProviderMode;
import org.junit.AfterClass;
import org.junit.BeforeClass;

/**
 * ENGKNOW-4385: {@link UTestNor} with dictionary reads through a table provider.
 */
public class UTestNorViaTableProvider extends UTestNor {

    @BeforeClass
    public static void enableProvider() {
        ProviderMode.enable();
    }

    @AfterClass
    public static void disableProvider() {
        ProviderMode.disableAndCheck();
    }
}
