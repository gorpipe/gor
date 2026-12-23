package org.gorpipe.gornew.api;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Registry of the row models this build can run under, keyed by the name {@code --row-model} takes.
 *
 * The heap model is always present. Others register themselves when their module is on the
 * classpath, so a build without Arrow simply offers fewer choices rather than failing to start.
 */
public final class RowModels {

    private static final Map<String, Supplier<RowModel>> MODELS = new LinkedHashMap<>();

    static {
        register(HeapRowModel.INSTANCE.name(), () -> HeapRowModel.INSTANCE);
        // Arrow carries a per-query allocator, so it is registered as a factory rather than a
        // singleton. Absent from the classpath it simply is not offered.
        tryRegister("arrow", "org.gorpipe.gornew.arrow.ArrowRowModel");
        // The row-oriented model: rows kept as the lines they were read as.
        tryRegister("line", "org.gorpipe.gornew.line.LineRowModel");
    }

    private RowModels() {}

    /**
     * Registers a model under {@code name}. The factory is called once per query, so a model
     * holding per-query resources — an allocator, say — gets a fresh instance each time.
     */
    public static void register(String name, Supplier<RowModel> factory) {
        MODELS.put(name.toLowerCase(), factory);
    }

    private static void tryRegister(String name, String className) {
        try {
            Class<?> cls = Class.forName(className);
            var ctor = cls.getDeclaredConstructor();
            register(name, () -> {
                try {
                    return (RowModel) ctor.newInstance();
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException("Failed to create row model " + name, e);
                }
            });
        } catch (ReflectiveOperationException | LinkageError absent) {
            // Not on the classpath; --row-model will just not list it.
        }
    }

    /** True when this build offers the named model. */
    public static boolean has(String name) {
        return MODELS.containsKey(name.toLowerCase());
    }

    /**
     * A fresh instance of the named model; fails with the available names when it is not
     * registered. The caller owns it and should close it when the query ends.
     */
    public static RowModel require(String name) {
        Supplier<RowModel> factory = MODELS.get(name.toLowerCase());
        if (factory == null) {
            throw new IllegalArgumentException("Unknown row model '" + name + "'; available: " + names());
        }
        return factory.get();
    }

    public static RowModel defaultModel() {
        return HeapRowModel.INSTANCE;
    }

    public static List<String> names() {
        return new ArrayList<>(MODELS.keySet());
    }
}
