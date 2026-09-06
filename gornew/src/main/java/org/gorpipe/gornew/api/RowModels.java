package org.gorpipe.gornew.api;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Registry of the row models this build can run under, keyed by the name {@code --row-model} takes.
 *
 * The heap model is always present. Others register themselves when their module is on the
 * classpath, so a build without Arrow simply offers fewer choices rather than failing to start.
 */
public final class RowModels {

    private static final Map<String, RowModel> MODELS = new LinkedHashMap<>();

    static {
        register(HeapRowModel.INSTANCE);
    }

    private RowModels() {}

    public static void register(RowModel model) {
        MODELS.put(model.name().toLowerCase(), model);
    }

    /** The model named, or null when this build does not have it. */
    public static RowModel find(String name) {
        return MODELS.get(name.toLowerCase());
    }

    /** The model named; fails with the available names when it is not registered. */
    public static RowModel require(String name) {
        RowModel m = find(name);
        if (m == null) {
            throw new IllegalArgumentException("Unknown row model '" + name + "'; available: " + names());
        }
        return m;
    }

    public static RowModel defaultModel() {
        return HeapRowModel.INSTANCE;
    }

    public static List<String> names() {
        return new ArrayList<>(MODELS.keySet());
    }
}
