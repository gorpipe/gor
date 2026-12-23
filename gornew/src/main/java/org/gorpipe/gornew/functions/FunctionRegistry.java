package org.gorpipe.gornew.functions;

import java.util.HashMap;
import java.util.Map;

public final class FunctionRegistry {
    private static final Map<String, GorFunction> FUNCTIONS = new HashMap<>();

    static {
        register(new UpperFn());
        register(new LowerFn());
        register(new LenFn());
        register(new SubstrFn());
        register(new IfFn());
        register(new NotFn());
        register(new InFn());
        register(new FloatFn());
        register(new IntFn());
        register(IsNumberFn.isInt());
        register(IsNumberFn.isFloat());
        register(FormFn.form());
        register(FormFn.gform());
        register(FormFn.eform());
        register(MatchFn.like());
        register(MatchFn.rlike());
        register(MatchFn.tilde());
        register(TextFn.replace());
        register(TextFn.contains());
        register(TextFn.listAdd());
        register(TextFn.listHasAny());
        register(new ListFilterFn());
        register(StringFn.trim());
        register(StringFn.left());
        register(StringFn.right());
        register(StringFn.posOf());
        register(StringFn.md5());
        register(StringFn.decode());
        register(MinMaxFn.min());
        register(MinMaxFn.max());
        register(new RoundFn());
    }

    private FunctionRegistry() {}

    public static void register(GorFunction fn) {
        FUNCTIONS.put(fn.name().toLowerCase(), fn);
    }

    public static GorFunction get(String name) {
        return FUNCTIONS.get(name.toLowerCase());
    }
}
