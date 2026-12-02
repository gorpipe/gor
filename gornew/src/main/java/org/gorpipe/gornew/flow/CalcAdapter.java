package org.gorpipe.gornew.flow;

import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.logical.Calc;
import org.gorpipe.gornew.logical.Expressions;
import org.gorpipe.gornew.logical.LogicalPlan;

import java.util.ArrayList;
import java.util.List;

/** CALC: every column on, plus one it computes from the columns its expression reads. */
final class CalcAdapter implements CommandAdapter {

    @Override
    public StepFlow flow(LogicalPlan step, List<Schema> inputs) {
        if (!(step instanceof Calc c)) return OpaqueAdapter.INSTANCE.flow(step, inputs);
        Schema in = inputs.get(0);
        List<String> used = new ArrayList<>();
        Expressions.collectColumns(c.expr(), used);
        List<OutColumn> out = new ArrayList<>(Flows.carryAll(in, 0));
        out.add(OutColumn.produced(c.columnName()));
        return new StepFlow("calc", step.toString(),
                List.of(new InputFlow(Flows.names(in), Flows.inInputOrder(in, used))), out,
                RowEffect.PRESERVED);
    }
}
