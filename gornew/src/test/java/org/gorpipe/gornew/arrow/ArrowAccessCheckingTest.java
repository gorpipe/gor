package org.gorpipe.gornew.arrow;

import org.apache.arrow.memory.BoundsChecking;
import org.apache.arrow.memory.BufferAllocator;
import org.junit.Test;

import static org.junit.Assert.assertFalse;

/** gornew's Arrow buffers are read without Arrow checking each access. */
public class ArrowAccessCheckingTest {

    @Test
    public void arrowDoesNotCheckEveryAccess() {
        try (BufferAllocator root = ArrowMemory.newRoot()) {
            root.buffer(8).close();
        }
        assertFalse(BoundsChecking.BOUNDS_CHECKING_ENABLED);
    }
}
