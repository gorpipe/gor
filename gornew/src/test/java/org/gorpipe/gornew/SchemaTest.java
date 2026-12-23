package org.gorpipe.gornew;

import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.Schema;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class SchemaTest {

    @Test
    public void indexOfIsCaseInsensitive() {
        Schema s = Schema.of(List.of(new Field("Chrom", DataType.STRING), new Field("Pos", DataType.INT)));
        assertEquals(0, s.indexOf("chrom"));
        assertEquals(1, s.indexOf("POS"));
        assertEquals(-1, s.indexOf("missing"));
    }

    @Test
    public void projectKeepsFields() {
        Schema s = Schema.ordered(List.of(
                new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT),
                new Field("Ref", DataType.STRING)));
        Schema p = s.project(new int[]{0, 1});
        assertEquals(2, p.size());
        assertTrue(p.genomicOrdered());
    }

    @Test
    public void projectDroppingOrderKeyClearsOrdering() {
        Schema s = Schema.ordered(List.of(
                new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT),
                new Field("Ref", DataType.STRING)));
        Schema p = s.project(new int[]{2});
        assertFalse(p.genomicOrdered());
    }
}
