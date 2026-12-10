package org.gorpipe.gor.table.provider;

import gorsat.TestUtils;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * ENGKNOW-4385: which query shapes read a dictionary through a table provider, and which read the table file.
 *
 * <p>The provider says the table holds entry B (b.gor / b.tsv).  On disk the table file holds only entry A.  A query
 * that shows A, or fails, read the file instead of (or as well as) using the provider.  {@code partgor -dict} (its
 * partitions) and {@code nor -asdict} read the file by design: providers must serve what the file holds (see
 * {@link TableReadProvider}).
 */
public class UTestTableProviderReaderInventory {

    @Rule
    public TemporaryFolder workDir = new TemporaryFolder();

    private Path root;
    private TableReadProvider provider;
    private volatile String servedTag = "B";   // provider content can change without touching the table file

    @Before
    public void setUp() throws IOException {
        root = workDir.getRoot().toPath();
        Files.writeString(root.resolve("a.gor"), "Chrom\tPos\tval\nchr1\t1\ta\n");
        Files.writeString(root.resolve("b.gor"), "Chrom\tPos\tval\nchr1\t3\tb\n");
        Files.writeString(root.resolve("a.tsv"), "#col\tval\nx\ta\n");
        Files.writeString(root.resolve("b.tsv"), "#col\tval\ny\tb\n");
        Files.writeString(root.resolve("t.gord"), "a.gor\tA\n");   // stale: provider says B
        Files.writeString(root.resolve("t.nord"), "a.tsv\tA\n");   // stale: provider says B

        provider = new TableReadProvider() {
            @Override
            public String getName() {
                return "inventory";
            }

            @Override
            public Optional<TableSelection> select(TableSelectRequest r) {
                String p = r.path().toLowerCase();
                String tag = servedTag;
                String content = (p.endsWith(".gord") ? tag.toLowerCase() + ".gor" : p.endsWith(".nord") ? tag.toLowerCase() + ".tsv" : null);
                if (content == null) return Optional.empty();
                // Honour -f: a tag the provider does not have selects nothing (-fs) or is an error.
                boolean selected = !r.hasTags() || r.tags().contains(tag);
                if (!selected && !r.silentTagFilter()) throw new IllegalArgumentException("tags not in table: " + r.tags());
                return Optional.of(new TableSelection("v-" + tag, root.toString(), Map.of(), new String[0],
                        selected ? List.of(new SelectedSource(content, tag, new String[]{tag}, null, SelectedSource.NO_POS,
                                null, SelectedSource.NO_POS, false, null)) : List.of(),
                        false, true, Set.of(tag)));
            }
        };
        TableProviders.resetCounters();
        TableProviders.register(provider);
    }

    @After
    public void tearDown() {
        TableProviders.unregister(provider);
    }

    private String run(String query) {
        try {
            String out = TestUtils.runGorPipe(query);
            boolean a = out.contains("\ta\t") || out.contains("\ta\n") || out.contains("a.gor") || out.contains("a.tsv");
            boolean b = out.contains("\tb\t") || out.contains("\tb\n") || out.contains("b.gor") || out.contains("b.tsv");
            return a && !b ? "FILE (stale A)" : b && !a ? "provider (B)" : a ? "BOTH" : "neither: " + out.replace('\n', '|');
        } catch (Exception e) {
            return "ERROR " + e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()).split("\n")[0];
        }
    }

    @Test
    public void inventory() {
        String gord = root.resolve("t.gord").toString();
        String nord = root.resolve("t.nord").toString();
        Map<String, String> queries = new LinkedHashMap<>();
        queries.put("gor t.gord", "gor " + gord);
        queries.put("gor t.gord -f B", "gor " + gord + " -f B");
        queries.put("gor t.gord -s S", "gor " + gord + " -s S");
        queries.put("pgor t.gord -f B", "pgor " + gord + " -f B");
        queries.put("create + gor [x] (signature)", "create #x# = gor " + gord + " -f B; gor [#x#]");
        queries.put("partgor -dict", "partgor -dict " + gord + " <(gor " + gord + " -f #{tags})");
        queries.put("nor t.nord", "nor " + nord);
        queries.put("nor t.nord -f B", "nor " + nord + " -f B");
        queries.put("nor -asdict t.gord", "nor -asdict " + gord);
        queries.put("gor <(nor t.nord) via create", "create #y# = nor " + nord + "; nor [#y#]");

        StringBuilder report = new StringBuilder("\nENGKNOW-4385 reader inventory (provider says B, file says A)\n");
        Map<String, String> results = new LinkedHashMap<>();
        report.append(String.format("  %-34s %-18s %s%n", "query", "result", "provider calls (served/notServed/errors)"));
        for (var e : queries.entrySet()) {
            TableProviders.resetCounters();
            String result = run(e.getValue());
            results.put(e.getKey(), result);
            report.append(String.format("  %-34s %-18s %d/%d/%d%n", e.getKey(), result, TableProviders.getServedCount(),
                    TableProviders.getNotServedCount(), TableProviders.getErrorCount()));
        }
        // Cache/signature: provider content changes (B -> C, new version id) but the table file does not.
        try {
            Files.writeString(root.resolve("c.gor"), "Chrom\tPos\tval\nchr1\t5\tc\n");
            String cachedQuery = "create #z# = gor " + gord + "; gor [#z#]";
            String first = run(cachedQuery);
            servedTag = "C";
            String second;
            try {
                String out = TestUtils.runGorPipe(cachedQuery);
                second = out.contains("\tc\n") || out.contains("\tc\t") ? "provider (C)" : out.contains("\tb") ? "STALE CACHE (B)" : "other: " + out.replace('\n', '|');
            } catch (Exception e) {
                second = "ERROR " + e.getMessage();
            } finally {
                servedTag = "B";
            }
            results.put("create cache after provider change", second);
            report.append(String.format("  %-34s %s -> %s%n", "create cache, provider change only", first, second));

            // Control: same change, but the table file is rewritten too (as gor-table does on commit).
            servedTag = "C";
            try {
                Files.writeString(root.resolve("t.gord"), "c.gor\tC\n");
                String out = TestUtils.runGorPipe(cachedQuery);
                String control = out.contains("\tc\n") || out.contains("\tc\t") ? "provider (C)" : out.contains("\tb") ? "STALE CACHE (B)" : "other: " + out.replace('\n', '|');
                results.put("create cache after file rewrite", control);
                report.append(String.format("  %-34s %s%n", "create cache, file rewritten too", control));
            } finally {
                servedTag = "B";
                Files.writeString(root.resolve("t.gord"), "a.gor\tA\n");
            }
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        System.out.println(report);

        // Every query read of a dictionary uses the provider.
        for (String q : List.of("gor t.gord", "gor t.gord -f B", "gor t.gord -s S", "pgor t.gord -f B",
                "create + gor [x] (signature)", "nor t.nord", "nor t.nord -f B", "gor <(nor t.nord) via create")) {
            Assert.assertEquals(q, "provider (B)", results.get(q));
        }
        // The query cache signature follows the provider's table version, not the table file.
        Assert.assertEquals("provider (C)", results.get("create cache after provider change"));
        // Read from the table file by design (providers serve what the file holds): nor -asdict lists the file ...
        Assert.assertEquals("FILE (stale A)", results.get("nor -asdict t.gord"));
    }

    /** ... and partgor -dict builds its partitions from the table file (its generated queries use the provider). */
    @Test
    public void partgorPartitionsFromTableFile() {
        var reader = new org.gorpipe.gor.model.DriverBackedFileReader("", root.toString());
        var buckets = gorsat.Macros.PartGor.readDictionaryBucketTagsFromFile(root.resolve("t.gord").toString(), "", reader);
        Assert.assertEquals(1, buckets.size());
        Assert.assertEquals("List(A)", buckets.values().head()._1().toString());
        Assert.assertEquals(0, TableProviders.getServedCount());
    }
}
