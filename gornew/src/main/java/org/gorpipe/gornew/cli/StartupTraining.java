package org.gorpipe.gornew.cli;

import picocli.CommandLine;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Runs small queries through the command line, natively and on old gorpipe, under each row model,
 * so that the classes a query loads at start are loaded here. The {@code gornew} launcher runs this
 * once for each install and Java with {@code -XX:ArchiveClassesAtExit}, and later queries load
 * those classes from the archive.
 */
public final class StartupTraining {

    /** Queries run natively, then with every command on old gorpipe. */
    static final List<String> QUERIES = List.of(
            "gor in.gor | calc X Num+1 | where X > 2 | select Chrom,Pos,Word,X | top 5",
            "gor in.gor | replace Word upper(Word) | sort genome | distinct",
            "gor in.gor | group chrom -count -sum -ic Num",
            "gor in.gor | granno chrom -sum -ic Num | rownum",
            "gor in.gor | map -c Word -m NA words.tsv | rename Score S",
            "gor in.gor | merge in.gor | join -snpsnp in.gor",
            "nor words.tsv | calc S2 Score*2 | sort -c Word");

    static final List<String> ROW_MODELS = List.of("heap", "arrow", "line");

    private StartupTraining() {
    }

    public static void main(String[] args) {
        System.exit(run().isEmpty() ? 0 : 1);
    }

    /** Runs every query; returns those that failed, so that what is trained stays what runs. */
    static List<String> run() {
        PrintStream out = System.out;
        Path dir = null;
        List<String> failed = new ArrayList<>();
        try {
            dir = Files.createTempDirectory("gornew-training");
            write(dir);
            System.setOut(new PrintStream(OutputStream.nullOutputStream()));
            for (String model : ROW_MODELS) {
                for (String q : QUERIES) {
                    for (boolean old : new boolean[]{false, true}) {
                        List<String> args = new ArrayList<>(List.of("--project", dir.toString(), "--row-model", model));
                        if (old) args.addAll(List.of("--as-old", "all"));
                        args.add(q);
                        if (new CommandLine(new GornewCli()).execute(args.toArray(String[]::new)) != 0) {
                            failed.add(q + " [" + model + (old ? ", old" : "") + "]");
                        }
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            System.setOut(out);
            if (dir != null) delete(dir);
        }
        return failed;
    }

    private static void write(Path dir) throws IOException {
        StringBuilder in = new StringBuilder("#Chrom\tPos\tNum\tWord\n");
        String[] words = {"apple", "banana", "cherry", "x"};
        for (int i = 0; i < 40; i++) {
            in.append(i < 30 ? "chr1" : "chr2").append('\t').append(100 + i * 10).append('\t')
              .append(i % 7).append('\t').append(words[i % words.length]).append('\n');
        }
        Files.writeString(dir.resolve("in.gor"), in.toString());
        Files.writeString(dir.resolve("words.tsv"), "#Word\tScore\napple\t1\nbanana\t2\ncherry\t3\n");
    }

    private static void delete(Path dir) {
        try (Stream<Path> paths = Files.walk(dir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (IOException ignored) {
            // A temporary folder left behind does no harm.
        }
    }
}
