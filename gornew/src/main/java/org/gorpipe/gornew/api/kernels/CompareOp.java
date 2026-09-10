package org.gorpipe.gornew.api.kernels;

/**
 * The comparison a filter applies.
 *
 * Declared here rather than reusing the parser's operator so that a kernel — which is part of the
 * model contract — does not depend on the logical plan's types.
 */
public enum CompareOp {
    EQ, NE, LT, LE, GT, GE;

    /** Whether a comparison result of {@code cmp} satisfies this operator. */
    public boolean matches(int cmp) {
        return switch (this) {
            case EQ -> cmp == 0;
            case NE -> cmp != 0;
            case LT -> cmp < 0;
            case LE -> cmp <= 0;
            case GT -> cmp > 0;
            case GE -> cmp >= 0;
        };
    }
}
