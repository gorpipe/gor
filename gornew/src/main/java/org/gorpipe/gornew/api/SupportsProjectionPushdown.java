package org.gorpipe.gornew.api;

public interface SupportsProjectionPushdown {
    boolean pushProjection(String[] columns);
}
