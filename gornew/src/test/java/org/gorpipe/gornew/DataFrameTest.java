package org.gorpipe.gornew;

import org.gorpipe.gornew.dataframe.DataFrame;
import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.logical.Projection;
import org.gorpipe.gornew.logical.Selection;
import org.gorpipe.gornew.support.TestSources;
import org.junit.Test;

import static org.gorpipe.gornew.dataframe.DataFrame.col;
import static org.gorpipe.gornew.dataframe.DataFrame.eq;
import static org.gorpipe.gornew.dataframe.DataFrame.lit;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class DataFrameTest {

    @Test
    public void builderProducesEquivalentPlan() {
        LogicalPlan plan = DataFrame.scan("mem", TestSources.sampleGor())
                .filter(eq(col("Chrom"), lit("chr1")))
                .limit(2)
                .select("Chrom", "Pos")
                .plan();
        assertTrue(plan instanceof Projection);
        Projection p = (Projection) plan;
        assertEquals(2, p.columns().size());
        assertTrue(p.input() instanceof org.gorpipe.gornew.logical.Limit);
        assertTrue(((org.gorpipe.gornew.logical.Limit) p.input()).input() instanceof Selection);
    }
}
