package org.gorpipe.gornew.logical;

/**
 * One aggregate in a GROUP.
 *
 * @param sourceCol column being aggregated, or null for the whole-group counters
 * @param colKind   how the source column was selected, which decides both the result type and
 *                  which aggregates are legal on it
 */
public record AggSpec(AggFn fn, String sourceCol, String outCol, ColKind colKind) {

    /** How a column was selected: -ic integer, -fc float, or -sc/-ac any (treated as text). */
    public enum ColKind { INT, FLOAT, ANY }

    public static AggSpec count() {
        return new AggSpec(AggFn.COUNT, null, "allCount", ColKind.ANY);
    }

    public static AggSpec cdist() {
        return new AggSpec(AggFn.CDIST, null, "distCount", ColKind.ANY);
    }

    public static AggSpec of(AggFn fn, String col, ColKind kind) {
        return new AggSpec(fn, col, fn.prefix() + "_" + col, kind);
    }

    /** gornew's own spelling, {@code group 1000 -sum Depth}, where the kind is inferred. */
    public static AggSpec of(AggFn fn, String col) {
        return of(fn, col, ColKind.FLOAT);
    }

    public boolean isNumeric() {
        return colKind == ColKind.INT || colKind == ColKind.FLOAT;
    }
}
