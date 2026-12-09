package org.gorpipe.gornew.adapters.scalabridge;

import gorsat.Commands.Analysis;
import org.gorpipe.gor.model.Row;

import java.util.ArrayList;
import java.util.List;

/** Trailing Analysis that captures everything fed to it. */
public final class SinkAnalysis extends Analysis {
    private final ArrayList<Row> captured = new ArrayList<>();

    @Override
    public void process(Row r) {
        captured.add(r);
    }

    @Override
    public void finish() {
    }

    /** How many rows have been captured and not yet taken. */
    public int size() {
        return captured.size();
    }

    /** The {@code i}-th captured row. */
    public Row get(int i) {
        return captured.get(i);
    }

    /** Lets go of what was captured. */
    public void clear() {
        captured.clear();
    }

    /** Moves everything captured so far onto the end of {@code buf}. */
    public void drainTo(List<Row> buf) {
        if (!captured.isEmpty()) {
            buf.addAll(captured);
            captured.clear();
        }
    }

    /** Everything captured so far, let go of here. */
    public List<Row> takeAll() {
        if (captured.isEmpty()) return List.of();
        List<Row> out = new ArrayList<>(captured);
        captured.clear();
        return out;
    }
}
