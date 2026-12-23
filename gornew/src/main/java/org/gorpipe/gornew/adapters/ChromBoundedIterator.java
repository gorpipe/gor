package org.gorpipe.gornew.adapters;

import org.gorpipe.gor.model.GenomicIterator;
import org.gorpipe.gor.model.Row;
import org.gorpipe.gor.session.GorContext;
import org.gorpipe.gor.session.GorSession;

/**
 * Wraps a GenomicIterator and stops at the first row whose chromosome is not the target.
 * Used by PartitionedGenomicDataSource to bound reads to a single chromosome partition.
 */
final class ChromBoundedIterator implements GenomicIterator {
    private final GenomicIterator inner;
    private final String targetChr;
    private Row peeked;
    private boolean done = false;

    ChromBoundedIterator(GenomicIterator inner, String targetChr) {
        this.inner = inner;
        this.targetChr = targetChr;
    }

    @Override public void init(GorSession session) { inner.init(session); }
    @Override public void setContext(GorContext context) { inner.setContext(context); }
    @Override public String getSourceName() { return inner.getSourceName(); }
    @Override public void setSourceName(String sourceName) { inner.setSourceName(sourceName); }
    @Override public boolean isSourceAlreadyInserted() { return inner.isSourceAlreadyInserted(); }
    @Override public void setSourceAlreadyInserted(boolean s) { inner.setSourceAlreadyInserted(s); }
    @Override public String getHeader() { return inner.getHeader(); }
    @Override public String[] getAdditionalInfo() { return inner.getAdditionalInfo(); }
    @Override public void setHeader(String header) { inner.setHeader(header); }
    @Override public String[] getTypes() { return inner.getTypes(); }
    @Override public void setTypes(String[] types) { inner.setTypes(types); }

    @Override
    public boolean hasNext() {
        if (done) return false;
        if (peeked != null) return true;
        if (!inner.hasNext()) { done = true; return false; }
        Row r = inner.next();
        if (!targetChr.equals(r.chr)) { done = true; return false; }
        peeked = r;
        return true;
    }

    @Override
    public Row next() {
        if (!hasNext()) throw new java.util.NoSuchElementException();
        Row r = peeked;
        peeked = null;
        return r;
    }

    @Override
    public boolean seek(String chr, int pos) {
        boolean ok = inner.seek(chr, pos);
        if (!targetChr.equals(chr)) done = true;
        return ok;
    }

    @Override
    public void close() {
        inner.close();
    }
}
