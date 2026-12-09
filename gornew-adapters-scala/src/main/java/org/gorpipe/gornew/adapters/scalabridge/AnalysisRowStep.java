package org.gorpipe.gornew.adapters.scalabridge;

import gorsat.Commands.Analysis;
import gorsat.Commands.RowHeader;
import org.gorpipe.gor.model.Row;
import org.gorpipe.gornew.physical.RowViewExec;

import java.util.List;

/**
 * An old gorpipe command, as a {@link RowViewExec.RowStep}: rows go in through its own
 * {@code process}, and whatever it passes on is caught at the end of the pipe.
 *
 * The command is set up against the header it was built for — the columns the step reads and the
 * row id, with their types — since old commands such as WHERE compile their expressions against
 * those types before the first row arrives.
 */
public final class AnalysisRowStep implements RowViewExec.RowStep {

    private final Analysis analysis;
    private final SinkAnalysis sink = new SinkAnalysis();
    private boolean finished = false;

    public AnalysisRowStep(Analysis analysis, RowHeader header) {
        this.analysis = analysis;
        analysis.$bar(sink);
        analysis.setRowHeader(header);
        analysis.securedSetup(null);
    }

    @Override
    public void process(Row row) {
        analysis.process(row);
    }

    @Override
    public boolean wantsNoMore() {
        return analysis.wantsNoMore();
    }

    @Override
    public void finish() {
        if (!finished) {
            finished = true;
            analysis.securedFinish(null);
        }
    }

    @Override
    public List<Row> drain() {
        return new java.util.ArrayList<>(sink.takeAll());
    }

    /** Finishing is also how an old command lets go of what it holds, such as SORT's spill files. */
    @Override
    public void close() {
        finish();
    }
}
