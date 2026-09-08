package org.gorpipe.gornew.bench.suite;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Compares a run against the committed baselines. */
public final class BenchReport {

    /** One variant/model comparison. */
    public record Line(String caseId, String variant, String model,
                       long baselineBytes, long currentBytes, String verdict) {

        public double changePercent() {
            return baselineBytes <= 0 ? 0 : (currentBytes - baselineBytes) * 100.0 / baselineBytes;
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
                long current = e.getValue();
                Long base = entry == null ? null : entry.heapBytesPerRun().get(model);
                if (base == null) {
                    out.add(new Line(m.caseId(), m.variant(), model, -1, current, "NEW"));
                    continue;
                }
                double change = base == 0 ? 0 : (current - base) / (double) base;
                boolean material = Math.abs(change) > config.tolerance()
                        && Math.abs(current - base) > config.floorBytes();
                String verdict = !material ? "ok" : (change > 0 ? "REGRESSED" : "IMPROVED");
                out.add(new Line(m.caseId(), m.variant(), model, base, current, verdict));
            }
        }
        return out;
    }

    /** True when anything allocated materially more than its baseline. */
    public static boolean hasRegression(List<Line> lines) {
        return lines.stream().anyMatch(l -> l.verdict().equals("REGRESSED"));
    }

    public static String format(List<Line> lines, Path baselineDir) {
        StringBuilder sb = new StringBuilder();
        sb.append("baselines: ").append(baselineDir).append('\n');
        sb.append(String.format("%-22s %-20s %6s %13s %13s %9s %s%n",
                "case", "variant", "model", "baseline MB", "current MB", "change", "verdict"));
        for (Line l : lines) {
            sb.append(String.format("%-22s %-20s %6s %13s %13s %8.1f%% %s%n",
                    l.caseId(), l.variant(), l.model(),
                    l.baselineBytes() < 0 ? "-" : String.format("%.1f", l.baselineBytes() / 1048576.0),
                    String.format("%.1f", l.currentBytes() / 1048576.0),
                    l.changePercent(),
                    l.verdict()));
        }
        return sb.toString();
    }
}
