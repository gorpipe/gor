package org.gorpipe.gornew.script;

import org.gorpipe.gornew.adapters.PartitionedGenomicDataSource;
import org.gorpipe.gornew.api.Partition;
import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.logical.LogicalPlanRewriter;
import org.gorpipe.gornew.logical.Scan;
import org.gorpipe.gornew.physical.PartitionedPlanExec;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.planner.QueryPlanner;
import org.gorpipe.gornew.sources.SinglePartitionDataSource;

import java.util.ArrayList;
import java.util.List;

/**
 * Detects PGOR sources in a logical plan and expands them into one sub-plan per chromosome partition.
 * Each sub-plan replaces the partitioned scan with a single-partition scan, so all downstream
 * stateful ops (top, group, sort, ...) apply per-partition — matching old gorpipe's PGOR semantics.
 */
public final class PgorExpansion {

    private PgorExpansion() {}

    public static PhysicalPlan plan(LogicalPlan logical, QueryPlanner planner) {
        Scan pgorScan = findPgorScan(logical);
        if (pgorScan == null) {
            return planner.plan(logical);
        }
        PartitionedGenomicDataSource pds = (PartitionedGenomicDataSource) pgorScan.source();
        List<Partition> parts = pds.partitions();
        List<PhysicalPlan> subPlans = new ArrayList<>(parts.size());
        for (Partition p : parts) {
            SinglePartitionDataSource singleDs = new SinglePartitionDataSource(p, pds.schema());
            Scan replacement = new Scan(pgorScan.path(), singleDs,
                    pgorScan.projection(), pgorScan.pushedFilter(), pgorScan.pushedLimit());
            LogicalPlan rewritten = LogicalPlanRewriter.replace(logical, pgorScan, replacement);
            subPlans.add(planner.plan(rewritten));
        }
        return new PartitionedPlanExec(subPlans, logical.schema());
    }

    private static Scan findPgorScan(LogicalPlan plan) {
        Scan s = LogicalPlanRewriter.findFirstScan(plan);
        if (s != null && s.source() instanceof PartitionedGenomicDataSource) return s;
        return null;
    }
}
