package gorsat;

import org.gorpipe.gor.table.provider.ProviderMode;
import org.junit.AfterClass;
import org.junit.BeforeClass;

/**
 * ENGKNOW-4385: {@link UTestNordReadBehaviour} with dictionary reads served by a table provider built on the table classes.
 */
public class UTestNordReadBehaviourStrictTableProvider extends UTestNordReadBehaviour {

    @BeforeClass
    public static void enableProvider() {
        ProviderMode.enable(true);
    }

    @AfterClass
    public static void disableProvider() {
        ProviderMode.disableAndCheck();
    }
}
