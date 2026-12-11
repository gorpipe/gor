package org.gorpipe.gornew.api;

import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Which of gornew's native commands a query runs on old gorpipe instead, through the adapters.
 *
 * Every native command has an old gorpipe original. Running the original on the same query, the
 * same data and the same row model shows what the native version gains, and whether it answers the
 * same. The process default is the system property {@code gornew.asOld}: command names separated
 * by commas, or {@code all}; a query can set its own (the CLI's {@code --as-old}).
 */
public final class RunAsOld {

    /** Stands for every native command. */
    public static final String ALL = "all";

    /** None: every native command runs natively. */
    public static final Set<String> NONE = Set.of();

    private static final Set<String> DEFAULT = parse(System.getProperty("gornew.asOld"));

    private RunAsOld() {}

    /** The process default. */
    public static Set<String> processDefault() {
        return DEFAULT;
    }

    /** Command names from a comma-separated list, lower-cased; {@code all} for every one. */
    public static Set<String> parse(String names) {
        if (names == null || names.isBlank()) return NONE;
        return Arrays.stream(names.split(","))
                .map(s -> s.trim().toLowerCase(Locale.ROOT))
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }

    /** Whether {@code command} is to run on old gorpipe under {@code asOld}. */
    public static boolean covers(Set<String> asOld, String command) {
        return !asOld.isEmpty() && (asOld.contains(ALL) || asOld.contains(command.toLowerCase(Locale.ROOT)));
    }
}
