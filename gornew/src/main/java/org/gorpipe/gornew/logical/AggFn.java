package org.gorpipe.gornew.logical;

/**
 * GROUP aggregate functions, matching old gorpipe's flag set.
 *
 * COUNT and CDIST are whole-group counters with fixed output names; the rest apply to one source
 * column each. AVG, STD and SUM are numeric-only — old gorpipe emits them for -ic and -fc columns
 * but not for -sc/-ac ones.
 */
public enum AggFn {
    COUNT,
    CDIST,
    MIN,
    MED,
    MAX,
    SET,
    LIS,
    DIS,
    AVG,
    STD,
    SUM;

    /** Column-name prefix old gorpipe uses, e.g. {@code sum_Depth}. */
    public String prefix() {
        return switch (this) {
            case COUNT -> "count";
            case CDIST -> "cdist";
            case MIN -> "min";
            case MED -> "med";
            case MAX -> "max";
            case SET -> "set";
            case LIS -> "lis";
            case DIS -> "dis";
            case AVG -> "avg";
            case STD -> "std";
            case SUM -> "sum";
        };
    }

    /** True for aggregates old gorpipe only emits on numeric (-ic / -fc) columns. */
    public boolean numericOnly() {
        return this == AVG || this == STD || this == SUM;
    }

    /**
     * Order in which old gorpipe emits aggregates for a single column: min, med, max, set, lis,
     * dis, then the numeric-only avg, std, sum.
     */
    public static final AggFn[] EMIT_ORDER = {MIN, MED, MAX, SET, LIS, DIS, AVG, STD, SUM};
}
