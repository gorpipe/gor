package gorsat;

import org.gorpipe.gor.table.provider.ProviderMode;
import org.junit.AfterClass;
import org.junit.BeforeClass;

/**
 * ENGKNOW-4385: {@link UTestGordReadBehaviour} with dictionary reads served by a table provider built on the table classes.
 */
public class UTestGordReadBehaviourStrictTableProvider extends UTestGordReadBehaviour {

    @BeforeClass
    public static void enableProvider() {
        ProviderMode.enable(true);
    }

    @AfterClass
    public static void disableProvider() {
        ProviderMode.disableAndCheck();
    }
}
