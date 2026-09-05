package org.gorpipe.gornew.api;

public interface SeekableDataSource {
    void setRange(String chr, int start, String endChr, int end);
}
