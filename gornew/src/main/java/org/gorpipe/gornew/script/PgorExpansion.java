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
 *
 * A WRITE that ends the query writes once, what the partitions gave between them, as old
 * gorpipe takes it off the query it runs per partition and writes the merged rows; copied into
 * each partition, every partition wrote the file anew and the last to finish was what was left.
 * Old gorpipe's WRITE to a dictionary folder ({@code -d}, a {@code .gord}) or of a file per value
 * ({@code -f}) is written per partition, as old gorpipe writes it.
 */
public final class PgorExpansion {

    private PgorExpansion() {}

    public static PhysicalPlan plan(LogicalPlan logical, QueryPlanner planner) {
        Scan pgorScan = findPgorScan(logical);
        if (pgorScan == null) {
            return planner.plan(logical);
        }
        LogicalPlan written = writtenOnce(logical);
        if (written != null) {
            return planner.planOver(logical, written, expand(written, pgorScan, planner));
        }
        return expand(logical, pgorScan, planner);
    }

    /** What the WRITE that ends {@code logical} writes, when it writes it once; else null. */
    private static LogicalPlan writtenOnce(LogicalPlan logical) {
        if (logical instanceof org.gorpipe.gornew.logical.Write w) return w.input();
        if (logical instanceof org.gorpipe.gornew.logical.OldCommand oc
                && oc.commandName().equalsIgnoreCase("write")) {
            for (String t : oc.args().trim().split("\\s+")) {
                String a = t.toLowerCase(java.util.Locale.ROOT).replace("'", "").replace("\"", "");
                if (a.equals("-d") || a.equals("-f") || a.endsWith(".gord") || a.endsWith(".gord/")) return null;
            }
            return oc.input();
        }
        return null;
    }

    private static PhysicalPlan expand(LogicalPlan logical, Scan pgorScan, QueryPlanner planner) {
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
