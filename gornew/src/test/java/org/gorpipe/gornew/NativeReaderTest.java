package org.gorpipe.gornew;

import htsjdk.samtools.util.BlockCompressedOutputStream;
import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.sources.GorFileDataSource;
import org.gorpipe.gornew.sources.GorzFileDataSource;
import org.gorpipe.gornew.sources.NativeSchemaInference;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.OutputStreamWriter;
import java.io.StringReader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class NativeReaderTest {

    @Test
    public void inferSchemaFromHashHeader() {
        BufferedReader r = new BufferedReader(new StringReader("#Chrom\tPos\tRef\tAlt\n"));
        var s = NativeSchemaInference.readSchema(r).schema();
        assertEquals(4, s.size());
        assertEquals("Chrom", s.field(0).name());
        assertEquals(DataType.STRING, s.field(0).type());
        assertEquals("Pos", s.field(1).name());
        assertEquals(DataType.INT, s.field(1).type());
        assertTrue(s.genomicOrdered());
    }

    @Test
    public void inferSchemaWithoutHash() {
        BufferedReader r = new BufferedReader(new StringReader("Chrom\tPos\tInfo\n"));
        var s = NativeSchemaInference.readSchema(r).schema();
        assertEquals(3, s.size());
        assertEquals(DataType.STRING, s.field(0).type());
        assertEquals(DataType.INT, s.field(1).type());
        assertEquals(DataType.STRING, s.field(2).type());
    }

    @Test
    public void readSchemaWithTypesLine() {
        BufferedReader r = new BufferedReader(new StringReader(
                "#Chrom\tPos\tScore\tNote\n##types:S,I,D,S\n"));
        var s = NativeSchemaInference.readSchema(r);
        assertEquals(4, s.schema().size());
        assertEquals(DataType.DOUBLE, s.schema().field(2).type()); // Score → D
        assertEquals(DataType.STRING, s.schema().field(3).type());  // Note → S
        assertEquals(2, s.headerLines());
    }

    @Test
    public void readSchemaWithoutTypesLineReturnsOne() {
        BufferedReader r = new BufferedReader(new StringReader(
                "#Chrom\tPos\tRef\nchr1\t100\tA\n"));
        var s = NativeSchemaInference.readSchema(r);
        assertEquals(1, s.headerLines());
    }

    @Test
    public void gorFileWithTypesLineDeserializesCorrectly() throws Exception {
        Path tmp = Files.createTempFile("gornew-types-", ".gor");
        try {
            Files.writeString(tmp, "#Chrom\tPos\tScore\n##types:S,I,D\nchr1\t100\t3.14\n");
            GorFileDataSource src = new GorFileDataSource(tmp);
            assertEquals(DataType.DOUBLE, src.schema().field(2).type());
            var rows = drain(src);
            assertEquals(1, rows.size());
            assertEquals("chr1\t100\t3.14", rows.get(0));
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    @Test
    public void gorFileDataSourceReadsRows() throws Exception {
        Path tmp = Files.createTempFile("gornew-native-", ".gor");
        try {
            Files.writeString(tmp, "#Chrom\tPos\tRef\tAlt\nchr1\t100\tA\tG\nchr1\t200\tC\tT\nchr2\t50\tT\tC\n");
            GorFileDataSource src = new GorFileDataSource(tmp);
            assertEquals(4, src.schema().size());
            List<String> rows = drain(src);
            assertEquals(3, rows.size());
            assertEquals("chr1\t100\tA\tG", rows.get(0));
            assertEquals("chr2\t50\tT\tC", rows.get(2));
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    @Test
    public void gorzFileDataSourceReadsRows() throws Exception {
        Path tmp = Files.createTempFile("gornew-native-", ".gorz");
        try {
            try (Writer w = new OutputStreamWriter(
                    new BlockCompressedOutputStream(tmp.toFile()), StandardCharsets.UTF_8)) {
                w.write("#Chrom\tPos\tRef\tAlt\n");
                w.write("chr1\t100\tA\tG\n");
                w.write("chr1\t200\tC\tT\n");
                w.write("chr2\t50\tT\tC\n");
            }
            GorzFileDataSource src = new GorzFileDataSource(tmp);
            assertEquals(4, src.schema().size());
            List<String> rows = drain(src);
            assertEquals(3, rows.size());
            assertEquals("chr1\t100\tA\tG", rows.get(0));
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static List<String> drain(org.gorpipe.gornew.api.DataSource src) {
        List<String> out = new ArrayList<>();
        try (CloseableBatchIterator it = src.partitions().get(0).scan(List.of())) {
            while (it.hasNext()) {
                RecordBatch b = it.next();
                for (int r = 0; r < b.rowCount(); r++) {
                    StringBuilder sb = new StringBuilder();
                    for (int c = 0; c < b.schema().size(); c++) {
                        if (c > 0) sb.append('\t');
                        if (!b.column(c).isNull(r)) sb.append(b.column(c).getString(r));
                    }
                    out.add(sb.toString());
                }
            }
        }
        return out;
    }
}
