package org.gorpipe.gornew.script;

import org.gorpipe.gornew.adapters.PartitionedGenomicDataSource;
import org.gorpipe.gornew.adapters.RangeBoundedDataSource;
import org.gorpipe.gornew.api.Partition;
import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.logical.LogicalPlanRewriter;
import org.gorpipe.gornew.logical.Merge;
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
 *
 * The other sources a MERGE brings in are read for the partition's chromosome only, as old
 * gorpipe reads every source of a PGOR query for its partition's range. Read whole, every
 * partition merged in all of a MERGE's file: {@code pgor a.gor | merge b.gor} gave each row of
 * b.gor once per partition. A JOIN and the like seek their other source by the rows they match,
 * so they read only the partition's chromosome of it already.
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
            if (p.chromosome() != null) {
                rewritten = boundMergedSources(rewritten, replacement, p.chromosome());
            }
            subPlans.add(planner.plan(rewritten));
        }
        return new PartitionedPlanExec(subPlans, logical.schema());
    }

    /** The plan with the genomic sources a MERGE brings in, other than {@code own}, read for {@code chrom} only. */
    private static LogicalPlan boundMergedSources(LogicalPlan plan, Scan own, String chrom) {
        List<Scan> merged = new ArrayList<>();
        collectMerged(plan, own, merged, false);
        LogicalPlan out = plan;
        for (Scan s : merged) {
            Scan bounded = new Scan(s.path(),
                    new RangeBoundedDataSource(s.source(), chrom, 0, Integer.MAX_VALUE),
                    s.projection(), s.pushedFilter(), s.pushedLimit());
            out = LogicalPlanRewriter.replace(out, s, bounded);
        }
        return out;
    }

    private static void collectMerged(LogicalPlan plan, Scan own, List<Scan> out, boolean underMerge) {
        if (plan instanceof Scan s) {
            if (underMerge && s != own && s.source().schema().genomicOrdered()) out.add(s);
            return;
        }
        List<LogicalPlan> children = plan.children();
        for (int i = 0; i < children.size(); i++) {
            // Below a MERGE, every input but the one the partition's own rows come down is merged in.
            boolean merged = underMerge || (plan instanceof Merge && !contains(children.get(i), own));
            collectMerged(children.get(i), own, out, merged);
        }
    }

    private static boolean contains(LogicalPlan plan, Scan target) {
        if (plan == target) return true;
        for (LogicalPlan c : plan.children()) if (contains(c, target)) return true;
        return false;
    }

    private static Scan findPgorScan(LogicalPlan plan) {
        Scan s = LogicalPlanRewriter.findFirstScan(plan);
        if (s != null && s.source() instanceof PartitionedGenomicDataSource) return s;
        return null;
    }
}
