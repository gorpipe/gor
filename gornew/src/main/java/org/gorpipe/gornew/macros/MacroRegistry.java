package org.gorpipe.gornew.macros;

import org.gorpipe.gornew.logical.LogicalPlan;

import java.util.HashMap;
import java.util.Map;

public final class MacroRegistry {
    private static final Map<String, Macro> MACROS = new HashMap<>();

    static {
        register(identity("pgor"));
        register(identity("partgor"));
    }

    private MacroRegistry() {}

    public static void register(Macro m) {
        MACROS.put(m.name().toLowerCase(), m);
    }

    public static Macro get(String name) {
        return MACROS.get(name.toLowerCase());
    }

    private static Macro identity(String name) {
        return new Macro() {
            @Override public String name() { return name; }
            @Override public LogicalPlan apply(LogicalPlan input) { return input; }
        };
    }
}
