package org.gorpipe.gornew.execution;

import org.slf4j.MDC;

import java.util.UUID;

public final class QueryIdMdc {
    public static final String KEY = "gornewQueryId";

    private QueryIdMdc() {}

    public static String newQueryId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    public static AutoCloseable set(String queryId) {
        MDC.put(KEY, queryId);
        return () -> MDC.remove(KEY);
    }
}
