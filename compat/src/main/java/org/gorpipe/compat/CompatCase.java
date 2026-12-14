package org.gorpipe.compat;

import java.util.ArrayList;
import java.util.List;

/**
 * One compatibility case.
 *
 * A spec case is hand-authored: it carries its expected output inline and cites
 * where that expectation came from. A baseline case is generated: it carries no
 * expected output, because its output lives in a committed baseline file.
 */
public final class CompatCase {

    public String id;
    public String tier;
    public String mode;
    public String source;
    public String query;
    public String expected;
    public String errorContains;
    public String behavior;
    public List<String> cites = new ArrayList<>();
    public List<CompatInput> inputs = new ArrayList<>();

    /**
     * For a case that pins a known engine defect: the output a correct engine
     * gives, judged instead of the pinned expectation under -Dcompat.profile=spec.
     * Always paired with knownDefect, the FINDINGS section that describes it.
     */
    public Correct correct;
    public String knownDefect;

    /** A full alternative expectation: a defect can turn rows into an error or back. */
    public static final class Correct {
        public String mode;
        public String expected;
        public String errorContains;
    }

    /** When true, a synthetic chromSeq reference build is written into the root. */
    public boolean needsReference;

    /** Absolute path of the file this case was loaded from; used in messages. */
    public String sourceFile;

    public String category() {
        return id.split("\\.")[0];
    }

    public String feature() {
        String[] parts = id.split("\\.");
        return parts.length > 1 ? parts[1] : "";
    }

    public boolean isSpec() {
        return "spec".equals(tier);
    }

    public boolean isBaseline() {
        return "baseline".equals(tier);
    }

    @Override
    public String toString() {
        return id;
    }
}
