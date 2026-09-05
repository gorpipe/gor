package org.gorpipe.gornew.logical;

public record AggSpec(AggFn fn, String sourceCol, String outCol) {

    public static AggSpec count() {
        return new AggSpec(AggFn.COUNT, null, "allCount");
    }

    public static AggSpec of(AggFn fn, String col) {
        String prefix = switch (fn) {
            case COUNT -> "count";
            case SUM -> "sum";
            case MIN -> "min";
            case MAX -> "max";
        };
        return new AggSpec(fn, col, prefix + "_" + col);
    }
}
