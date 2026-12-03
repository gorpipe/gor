package org.gorpipe.gornew.arrow;

import org.apache.arrow.memory.AllocationListener;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;

import java.util.concurrent.atomic.LongAdder;

/**
 * Where gornew's Arrow memory comes from, and how much of it there has been.
 *
 * Arrow holds its data off the Java heap, so the heap figures a benchmark reads do not see it.
 * Every root allocator gornew makes comes from here and counts what is allocated from it — and
 * from every allocator below it, which inherit the count — so the off-heap bytes a query took
 * can be read as the difference across it. The count only grows; what is freed is not taken off.
 */
public final class ArrowMemory {

    private static final LongAdder ALLOCATED = new LongAdder();

    private static final AllocationListener COUNTING = new AllocationListener() {
        @Override
        public void onAllocation(long size) {
            ALLOCATED.add(size);
        }
    };

    private ArrowMemory() {}

    /** A new root allocator whose allocations are counted. */
    public static BufferAllocator newRoot() {
        return new RootAllocator(COUNTING, Long.MAX_VALUE);
    }

    /** Off-heap bytes allocated by gornew's Arrow allocators since the process started. */
    public static long allocatedBytes() {
        return ALLOCATED.sum();
    }
}
