package org.gorpipe.gornew.api;

public interface SupportsFilterPushdown {
    boolean pushFilter(String gorWhereExpr);
}
