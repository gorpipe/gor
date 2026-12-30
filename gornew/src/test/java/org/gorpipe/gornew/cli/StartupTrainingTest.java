package org.gorpipe.gornew.cli;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;

/**
 * The launcher trains its class archive on these queries; one that stops running would leave the
 * classes it loads out of the archive without anyone noticing.
 */
public class StartupTrainingTest {

    @Test
    public void everyTrainingQueryRunsNativelyAndOnOldGorpipeUnderEveryRowModel() {
        assertEquals(List.of(), StartupTraining.run());
    }
}
