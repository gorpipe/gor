package org.gorpipe.gornew;

import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.sources.GorFileDataSource;
import org.gorpipe.gornew.sources.NativeSchemaInference;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.BufferedReader;
import java.io.File;
import java.nio.file.Files;
import java.util.List;

import static org.junit.Assert.*;

public class TypesPragmaTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void writeExecEmitsTypesLine() throws Exception {
        File out = tmp.newFile("typed.gor");
        Schema schema = Schema.ordered(List.of(
                new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT),
                new Field("Score", DataType.DOUBLE)));

        writeViaWriteExec(schema, out);

        List<String> lines = Files.readAllLines(out.toPath());
        assertEquals("##types:S,I,D", lines.get(0));
        assertEquals("#Chrom\tPos\tScore", lines.get(1));
    }

    @Test
    public void roundTripPreservesTypes() throws Exception {
        File out = tmp.newFile("typed.gor");
        Schema schema = Schema.ordered(List.of(
                new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT),
                new Field("Score", DataType.DOUBLE),
                new Field("Flag", DataType.BOOLEAN)));

        writeViaWriteExec(schema, out);

        GorFileDataSource src = new GorFileDataSource(out.toPath());
        assertEquals(DataType.STRING, src.schema().field(0).type());
        assertEquals(DataType.INT, src.schema().field(1).type());
        assertEquals(DataType.DOUBLE, src.schema().field(2).type());
        assertEquals(DataType.BOOLEAN, src.schema().field(3).type());
        assertTrue(src.schema().genomicOrdered());
    }

    @Test
    public void typesLineCodesMatchDataTypes() throws Exception {
        String typesLine = "##types:S,I,L,D,B";
        BufferedReader r = new java.io.BufferedReader(new java.io.StringReader(
                "#C1\tC2\tC3\tC4\tC5\n" + typesLine + "\n"));
        NativeSchemaInference.SchemaResult result = NativeSchemaInference.readSchema(r);
        Schema s = result.schema();
        assertEquals(DataType.STRING, s.field(0).type());
        assertEquals(DataType.INT, s.field(1).type());
        assertEquals(DataType.LONG, s.field(2).type());
        assertEquals(DataType.DOUBLE, s.field(3).type());
        assertEquals(DataType.BOOLEAN, s.field(4).type());
        assertEquals(2, result.headerLines());
    }

    // --- helper ---

    private static void writeViaWriteExec(Schema schema, File out) throws Exception {
        org.gorpipe.gornew.sources.MemoryDataSource src =
                new org.gorpipe.gornew.sources.MemoryDataSource(schema, List.of());
        org.gorpipe.gornew.physical.ScanExec scan =
                new org.gorpipe.gornew.physical.ScanExec(src, List.of(), schema);
        org.gorpipe.gornew.physical.WriteExec write =
                new org.gorpipe.gornew.physical.WriteExec(scan, out.getAbsolutePath());
        org.gorpipe.gornew.execution.SimpleContext ctx =
                new org.gorpipe.gornew.execution.SimpleContext(
                        out.getParentFile().toPath(), 1, "test");
        try (org.gorpipe.gornew.api.CloseableBatchIterator it = write.execute(ctx)) {
            while (it.hasNext()) it.next();
        } finally {
            ctx.close();
        }
    }
}
