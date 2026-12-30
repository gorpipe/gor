package org.gorpipe.gornew.bench.suite;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Compares a run against the committed baselines. */
public final class BenchReport {

    /** What a line compares: bytes allocated, or CPU time. */
    public enum Metric { HEAP, CPU }

    /**
     * One variant/model comparison of one metric: allocation in bytes, or CPU time in
     * milliseconds; a baseline below zero is none.
     */
    public record Line(String caseId, String variant, String model, Metric metric,
                       double baseline, double current, String verdict) {

        public double changePercent() {
            return baseline <= 0 ? 0 : (current - baseline) * 100.0 / baseline;
        }
    }

    private BenchReport() {}

    /**
     * Compares measured allocation against the baseline.
     *
     * A change counts only when it exceeds <em>both</em> the relative tolerance and an absolute
     * floor. The floor is there because the same query in two JVMs can differ by a few megabytes
     * with no change to the engine at all — the JIT's escape analysis eliminates some allocation in
     * one run and not the other, which is invisible on a large figure and is most of a small one.
     * Gating a 30 MB variant on 10% is meaningful; gating an 8 MB variant on 10% is gating noise.
     *
     * A variant with no baseline is reported as NEW rather than as a failure: a case is added
     * before its numbers are recorded, and the fix is to accept, not to change the engine.
     */
    public static List<Line> compare(BenchConfig config, List<BenchRunner.Measurement> measurements) {
        List<Line> out = new ArrayList<>();
        for (BenchRunner.Measurement m : measurements) {
            Map<String, Baselines.Entry> baseline = Baselines.read(config.baselineDir(), m.caseId());
            Baselines.Entry entry = baseline.get(m.variant());
            for (var e : m.heapBytesPerRun().entrySet()) {
                String model = e.getKey();
                Long base = entry == null ? null : entry.heapBytesPerRun().get(model);
                out.add(line(m, model, Metric.HEAP, base == null ? null : base.doubleValue(), e.getValue(),
                        config.tolerance(), config.floorBytes()));
            }
            if (!config.gateCpu()) continue;
            for (var e : m.cpuMillis().entrySet()) {
                String model = e.getKey();
                Double base = entry == null ? null : entry.cpuMillis().get(model);
                out.add(line(m, model, Metric.CPU, base, e.getValue(), config.cpuTolerance(),
                        config.cpuFloorMillis()));
            }
        }
        return out;
    }

    /**
     * A change counts only when it exceeds both the relative tolerance and the absolute floor.
     * For CPU time the tolerance is wide: even at a million rows a run on a shared machine
     * varies by a tenth or more, and what is worth failing on is a step change, not drift.
     */
    private static Line line(BenchRunner.Measurement m, String model, Metric metric, Double base,
                             double current, double tolerance, double floor) {
        if (base == null) return new Line(m.caseId(), m.variant(), model, metric, -1, current, "NEW");
        double change = base == 0 ? 0 : (current - base) / base;
        boolean material = Math.abs(change) > tolerance && Math.abs(current - base) > floor;
        String verdict = !material ? "ok" : (change > 0 ? "REGRESSED" : "IMPROVED");
        return new Line(m.caseId(), m.variant(), model, metric, base, current, verdict);
    }

    /** True when anything allocated, or in the timing tier took, materially more than its baseline. */
    public static boolean hasRegression(List<Line> lines) {
        return lines.stream().anyMatch(l -> l.verdict().equals("REGRESSED"));
    }

    public static String format(List<Line> lines, Path baselineDir) {
        StringBuilder sb = new StringBuilder();
        sb.append("baselines: ").append(baselineDir).append('\n');
        sb.append(String.format("%-22s %-20s %6s %-7s %10s %10s %9s %s%n",
                "case", "variant", "model", "metric", "baseline", "current", "change", "verdict"));
        for (Line l : lines) {
            double scale = l.metric() == Metric.HEAP ? 1048576.0 : 1.0;
            sb.append(String.format("%-22s %-20s %6s %-7s %10s %10s %8.1f%% %s%n",
                    l.caseId(), l.variant(), l.model(), l.metric() == Metric.HEAP ? "heap MB" : "cpu ms",
                    l.baseline() < 0 ? "-" : String.format("%.1f", l.baseline() / scale),
                    String.format("%.1f", l.current() / scale),
                    l.changePercent(),
                    l.verdict()));
        }
        return sb.toString();
    }
}
