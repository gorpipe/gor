package org.gorpipe.compat;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Ranks the engine's source files by the branches the compatibility corpus never
 * takes, from the JaCoCo XML that :compat:coverageReport writes.
 *
 * Branch, not line, coverage: the suite runs most commands along their main path,
 * and the defects it found sat on the other branches (-ordered across a
 * chromosome change, an unmatched LEFTJOIN row, segment sizing). The list is
 * per source file and names the lines with a missed branch, because class totals
 * mislead for Scala, whose compiler adds branches of its own.
 *
 * Only code that defines query behaviour is listed. Generated code (the ANTLR
 * parser, FunctionSignature's overload dispatch) and surface the corpus excludes
 * on purpose (table management, plink, cloud drivers) would otherwise dominate
 * the top of the list without telling anyone what to test.
 */
public final class BranchWorklist {

    /** Package prefixes, as JaCoCo writes them, whose code defines query behaviour. */
    static final List<String> SCOPE = List.of(
            "gorsat/Analysis", "gorsat/Commands", "gorsat/InputSources",
            "gorsat/Iterators", "gorsat/Script", "gorsat/Macros", "gorsat/parser",
            "gorsat/Utilities", "gorsat/gtgen", "gorsat/liftover", "gorsat/Regression",
            "gorsat/gorsatGorIterator", "org/gorpipe/gor/gava",
            "org/gorpipe/gor/model", "org/gorpipe/gor/binsearch",
            "org/gorpipe/gor/table/dictionary", "org/gorpipe/model/gor",
            "org/gorpipe/gor/driver/linkfile",
            "org/gorpipe/gor/driver/providers/stream/datatypes");

    /** Source files that are generated or exist only to dispatch. */
    static final List<String> GENERATED = List.of(
            "FunctionSignature", "GorScriptParser", "GorScriptLexer",
            "GorScriptListener", "GorScriptVisitor", "GorScriptBaseListener",
            "GorScriptBaseVisitor");

    /** One source file's branch coverage. */
    public static final class Entry {
        public final String area;
        public final String file;
        public final int missedBranches;
        public final int totalBranches;
        public final List<Integer> linesWithMissedBranches;

        Entry(String area, String file, int missed, int total, List<Integer> lines) {
            this.area = area;
            this.file = file;
            this.missedBranches = missed;
            this.totalBranches = total;
            this.linesWithMissedBranches = lines;
        }
    }

    private static final java.util.regex.Pattern CASE_CLASS = java.util.regex.Pattern.compile(
            "^\\s*((final|sealed|abstract|private|protected)\\s+)*case\\s+(class|object)\\b");

    private BranchWorklist() {
    }

    private static List<String> sourceLines(List<Path> roots, String relative) {
        for (Path root : roots) {
            Path p = root.resolve(relative);
            if (Files.isRegularFile(p)) {
                try {
                    return Files.readAllLines(p);
                } catch (IOException e) {
                    throw new UncheckedIOException("Cannot read " + p, e);
                }
            }
        }
        return List.of();
    }

    public static List<Entry> read(Path jacocoXml) {
        return read(jacocoXml, List.of());
    }

    /**
     * As {@link #read(Path)}, reading each source file from the given roots so
     * that branches the Scala compiler generates for a case class declaration
     * (equals, hashCode, copy) are left out. Without the roots they are counted.
     */
    public static List<Entry> read(Path jacocoXml, List<Path> sourceRoots) {
        Document doc = parse(jacocoXml);
        List<Entry> entries = new ArrayList<>();
        NodeList packages = doc.getElementsByTagName("package");
        for (int i = 0; i < packages.getLength(); i++) {
            Element pkg = (Element) packages.item(i);
            String name = pkg.getAttribute("name");
            String area = areaOf(name);
            if (area == null) {
                continue;
            }
            NodeList files = pkg.getElementsByTagName("sourcefile");
            for (int j = 0; j < files.getLength(); j++) {
                Element file = (Element) files.item(j);
                String fileName = file.getAttribute("name");
                if (isGenerated(fileName)) {
                    continue;
                }
                int missed = 0;
                int covered = 0;
                List<Integer> lines = new ArrayList<>();
                List<String> source = sourceLines(sourceRoots, name + "/" + fileName);
                NodeList lineNodes = file.getElementsByTagName("line");
                for (int k = 0; k < lineNodes.getLength(); k++) {
                    Element line = (Element) lineNodes.item(k);
                    int nr = Integer.parseInt(line.getAttribute("nr"));
                    if (nr >= 1 && nr <= source.size()
                            && CASE_CLASS.matcher(source.get(nr - 1)).find()) {
                        continue;
                    }
                    int mb = Integer.parseInt(line.getAttribute("mb"));
                    missed += mb;
                    covered += Integer.parseInt(line.getAttribute("cb"));
                    if (mb > 0) {
                        lines.add(Integer.parseInt(line.getAttribute("nr")));
                    }
                }
                if (missed + covered > 0) {
                    entries.add(new Entry(area, name + "/" + fileName, missed,
                            missed + covered, lines));
                }
            }
        }
        entries.sort(Comparator.comparingInt((Entry e) -> -e.missedBranches)
                .thenComparing(e -> e.file));
        return entries;
    }

    /** A per-area summary, then the files with the most missed branches. */
    public static String render(List<Entry> entries, int topFiles) {
        Map<String, int[]> areas = new LinkedHashMap<>();
        for (String area : SCOPE) {
            areas.put(area, new int[2]);
        }
        int missed = 0;
        int total = 0;
        for (Entry e : entries) {
            int[] a = areas.get(e.area);
            a[0] += e.missedBranches;
            a[1] += e.totalBranches;
            missed += e.missedBranches;
            total += e.totalBranches;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("BRANCH WORKLIST (code that defines query behaviour; generated code and case-class equality excluded)\n");
        sb.append(String.format(Locale.ROOT, "  in scope   %5.1f%% of %d branches taken, %d missed%n",
                percent(total - missed, total), total, missed));
        sb.append("\nBy area\n");
        areas.entrySet().stream()
                .filter(a -> a.getValue()[1] > 0)
                .sorted(Comparator.comparingInt((Map.Entry<String, int[]> a) -> -a.getValue()[0]))
                .forEach(a -> sb.append(String.format(Locale.ROOT, "  %-55s %5.1f%%  %5d missed of %5d%n",
                        a.getKey(), percent(a.getValue()[1] - a.getValue()[0], a.getValue()[1]),
                        a.getValue()[0], a.getValue()[1])));
        sb.append("\nFiles with the most missed branches\n");
        entries.stream().limit(topFiles).forEach(e -> sb.append(String.format(Locale.ROOT,
                "  %4d of %4d missed  %s%n             lines: %s%n",
                e.missedBranches, e.totalBranches, e.file, ranges(e.linesWithMissedBranches))));
        return sb.toString();
    }

    private static double percent(int part, int whole) {
        return whole == 0 ? 0 : 100.0 * part / whole;
    }

    static String areaOf(String packageName) {
        for (String prefix : SCOPE) {
            if (packageName.equals(prefix) || packageName.startsWith(prefix + "/")) {
                return prefix;
            }
        }
        return null;
    }

    private static boolean isGenerated(String fileName) {
        for (String g : GENERATED) {
            if (fileName.startsWith(g)) {
                return true;
            }
        }
        return false;
    }

    /** 10,11,12,20 -> "10-12, 20". */
    static String ranges(List<Integer> lines) {
        StringBuilder sb = new StringBuilder();
        int i = 0;
        while (i < lines.size()) {
            int start = lines.get(i);
            int end = start;
            while (i + 1 < lines.size() && lines.get(i + 1) == end + 1) {
                end = lines.get(++i);
            }
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(start == end ? String.valueOf(start) : start + "-" + end);
            i++;
        }
        return sb.toString();
    }

    private static Document parse(Path xml) {
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            // JaCoCo's XML names report.dtd, which is not shipped next to it.
            f.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            f.setFeature("http://xml.org/sax/features/external-general-entities", false);
            DocumentBuilder b = f.newDocumentBuilder();
            return b.parse(xml.toFile());
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + xml, e);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot parse " + xml, e);
        }
    }

    /** Usage: BranchWorklist [jacoco-xml] [output-file] [top-files]. */
    public static void main(String[] args) throws IOException {
        Path xml = Paths.get(args.length > 0 ? args[0]
                : "build/reports/jacoco/coverageReport/coverageReport.xml");
        if (!Files.exists(xml)) {
            System.err.println("No coverage report at " + xml
                    + "; run ./gradlew :compat:test :compat:coverageReport first.");
            System.exit(1);
        }
        Path out = Paths.get(args.length > 1 ? args[1] : "build/reports/branch-worklist.txt");
        int top = args.length > 2 ? Integer.parseInt(args[2]) : 60;
        List<Path> roots = new ArrayList<>();
        for (String module : List.of("gortools", "model")) {
            for (String lang : List.of("java", "scala")) {
                roots.add(Paths.get("..", module, "src", "main", lang));
            }
        }
        String text = render(read(xml, roots), top);
        Files.createDirectories(out.toAbsolutePath().getParent());
        Files.writeString(out, text);
        System.out.print(text.substring(0, text.indexOf("\nFiles with")));
        System.out.println("\nFull list: " + out.toAbsolutePath());
    }
}
