package org.gorpipe.gornew;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.planner.QueryPlanner;
import org.gorpipe.gornew.support.TestSources;
import org.junit.Test;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;

public class ArithAndCalcTest {

    private ExecutionContext ctxFor(DataSource source) {
        return new ExecutionContext() {
            public Path projectRoot() { return Paths.get("."); }
            public int parallelism() { return 1; }
            public String queryId() { return "test"; }
            public DataSource open(String path) { return source; }
        };
    }

    @Test
    public void calcWithArithmetic() {
        var ctx = ctxFor(TestSources.sampleGor());
        List<String> rows = run(ctx, "gor sample.gor | calc PosPlus Pos + 1 | top 1 | select Pos,PosPlus");
        assertEquals(1, rows.size());
        assertEquals("100\t101", rows.get(0));
    }

    @Test
    public void calcWithMulAndMod() {
        var ctx = ctxFor(TestSources.sampleGor());
        // Division always promotes to DOUBLE per GOR convention.
        List<String> rows = run(ctx, "gor sample.gor | calc Bin Pos / 100 * 100 | select Pos,Bin");
        assertEquals("100\t100.0", rows.get(0));
        assertEquals("200\t200.0", rows.get(1));
        assertEquals("300\t300.0", rows.get(2));
    }

    @Test
    public void whereUsingArithmetic() {
        var ctx = ctxFor(TestSources.sampleGor());
        List<String> rows = run(ctx, "gor sample.gor | where Pos % 200 = 0");
        assertEquals(1, rows.size());
        assertEquals("chr1\t200\tC\tT", rows.get(0));
    }

    @Test
    public void functionUpperAndLen() {
        var ctx = ctxFor(TestSources.sampleGor());
        List<String> rows = run(ctx, "gor sample.gor | calc RefU upper(Ref) | calc AltL len(Alt) | top 1 | select Ref,RefU,Alt,AltL");
        assertEquals("A\tA\tG\t1", rows.get(0));
    }

    @Test
    public void functionSubstr() {
        var ctx = ctxFor(TestSources.sampleGor());
        List<String> rows = run(ctx, "gor sample.gor | calc Prefix substr(Chrom, 0, 3) | top 1 | select Chrom,Prefix");
        assertEquals("chr1\tchr", rows.get(0));
    }

    @Test
    public void ifChoosesPerRowAndIsTypedAsOldGorpipeTypesIt() {
        var ctx = ctxFor(TestSources.sampleGor());
        // Two ints give an int; an int and a double, a double, written as old gorpipe writes one.
        assertEquals(List.of("100\t1", "200\t0", "300\t0", "50\t1", "150\t1"),
                run(ctx, "gor sample.gor | calc x if(Ref = 'A' or Pos < 100, 1, 0) | select Pos,x"));
        assertEquals(List.of("100\t1.0", "200\t2.5"),
                run(ctx, "gor sample.gor | calc x if(Pos = 100, 1, 2.5) | top 2 | select Pos,x"));
        assertEquals(List.of("A\tA", "C\tc", "G\tg"),
                run(ctx, "gor sample.gor | calc x if(Ref = 'A', Ref, lower(Ref)) | top 3 | select Ref,x"));
        // Nested, and in arithmetic.
        assertEquals(List.of("100\t20", "200\t3"),
                run(ctx, "gor sample.gor | calc x if(if(Pos > 150, 1, 0) = 1, 3, 2) * if(Pos = 100, 10, 1) "
                        + "| top 2 | select Pos,x"));
    }

    @Test
    public void inAndNotAreConditions() {
        var ctx = ctxFor(TestSources.sampleGor());
        assertEquals(List.of("chr1\t100\tA\tG", "chr2\t50\tT\tC", "chr2\t150\tA\tG"),
                run(ctx, "gor sample.gor | where Ref in ('A', 'T')"));
        assertEquals(List.of("chr1\t200\tC\tT", "chr1\t300\tG\tA"),
                run(ctx, "gor sample.gor | where NOT(Ref IN ('A','T'))"));
        assertEquals(List.of("100\tyes", "200\tno"),
                run(ctx, "gor sample.gor | calc x if(not(Alt in ('T')), 'yes', 'no') | top 2 | select Pos,x"));
    }

    @Test
    public void floatAndIntConvertAsOldGorpipeDoes() {
        var ctx = ctxFor(TestSources.sampleGor());
        assertEquals(List.of("100\t100.0\t33"),
                run(ctx, "gor sample.gor | calc f float(Pos) | calc i int(Pos / 3) | top 1 | select Pos,f,i"));
        // Text: parsed, with the default where it is not a number; INT cuts toward zero.
        assertEquals(List.of("2.5\t-7\t1.5"),
                run(ctx, "gor sample.gor | calc f float(Ref, 2.5) | calc i int('-7.9') "
                        + "| calc g float('1.5') | top 1 | select f,i,g"));
        assertEquals(List.of(), run(ctx, "gor sample.gor | where isfloat(Ref) or isint(Alt)"));
    }

    @Test
    public void isFloatAndIsIntTakeWhatJavaParsesAsOldGorpipeDoes() {
        var ctx = ctxFor(TestSources.sampleGor());
        String[] floats = {" 12 ", "NaN", "-Infinity", "-.5", "+1e3", "1d", "0x1p3", "7"};
        String[] notFloats = {"abc", "", " ", "e5", "1,5", "N"};
        String[] ints = {"+5", "05", "-2147483648"};
        String[] notInts = {" 5", "1.0", "2147483648", "x1", "-"};
        for (String t : floats) assertEquals(t, "1", isTrue(ctx, "isfloat('" + t + "')"));
        for (String t : notFloats) assertEquals(t, "0", isTrue(ctx, "isfloat('" + t + "')"));
        for (String t : ints) assertEquals(t, "1", isTrue(ctx, "isint('" + t + "')"));
        for (String t : notInts) assertEquals(t, "0", isTrue(ctx, "isint('" + t + "')"));
    }

    private static String isTrue(ExecutionContext ctx, String condition) {
        return run(ctx, "gor sample.gor | top 1 | calc x if(" + condition + ", 1, 0) | select x").get(0);
    }

    @Test
    public void aGuardKeepsFloatFromFailingAsInOldGorpipe() {
        var ctx = ctxFor(TestSources.sampleGor());
        // Old gorpipe works an IF's branch, and the right of AND and OR, out only for the rows that
        // need it: FLOAT of text that is not a number fails only where it is reached.
        assertEquals(List.of("-1.5", "-1.5"),
                run(ctx, "gor sample.gor | calc x if(isfloat(Ref), float(Ref), -1.5) | top 2 | select x"));
        assertEquals(List.of(), run(ctx, "gor sample.gor | where isint(Ref) and int(Ref) > 0"));
        assertEquals(5, run(ctx, "gor sample.gor | where not(isfloat(Ref)) or float(Ref) > 0").size());
        assertEquals(List.of("100\t7", "200\t0", "300\t0", "50\t0", "150\t0"),
                run(ctx, "gor sample.gor | calc t if(Pos = 100, '7', Ref) | calc x if(Pos = 100, int(t), 0) "
                        + "| select Pos,x"));
    }

    @Test
    public void floatOfTextThatIsNotANumberFails() {
        var ctx = ctxFor(TestSources.sampleGor());
        org.gorpipe.exceptions.GorDataException e = org.junit.Assert.assertThrows(
                org.gorpipe.exceptions.GorDataException.class, () -> run(ctx, "gor sample.gor | calc x float(Ref)"));
        assertEquals("'A' is not a valid number", e.getMessage());
        org.junit.Assert.assertThrows(org.gorpipe.exceptions.GorDataException.class,
                () -> run(ctx, "gor sample.gor | calc x int(Pos * 100000000.0)"));
        org.junit.Assert.assertThrows(org.gorpipe.exceptions.GorDataException.class,
                () -> run(ctx, "gor sample.gor | where int(Pos * 100000000) > 0"));
    }

    @Test
    public void theRowsBeforeOneThatFailsArePassedOnAsOldGorpipePassesThemOn() {
        var ctx = ctxFor(TestSources.sampleGor());
        // The third row's FLOAT fails; a TOP that has its rows by then never asks for it.
        String calc = "gor sample.gor | calc x if(Pos < 300, float('1.5'), float(Ref))";
        assertEquals(List.of("100\t1.5", "200\t1.5"), run(ctx, calc + " | top 2 | select Pos,x"));
        assertEquals(List.of("100"), run(ctx, "gor sample.gor | where if(Pos < 300, 1.0, float(Ref)) > 0 | top 1 | select Pos"));
        org.junit.Assert.assertThrows(org.gorpipe.exceptions.GorDataException.class, () -> run(ctx, calc + " | top 3"));
        org.junit.Assert.assertThrows(org.gorpipe.exceptions.GorDataException.class,
                () -> run(ctx, "gor sample.gor | where if(Pos < 300, 1.0, float(Ref)) > 0"));
    }

    @Test
    public void formWritesANumberAsOldGorpipeDoes() {
        var ctx = ctxFor(TestSources.sampleGor());
        assertEquals(List.of("100\t100.00\t 33.3\t1.0e+02\t100   "),
                run(ctx, "gor sample.gor | calc f form(Pos, 6, 2) | calc g form(Pos / 3, 5, 1) "
                        + "| calc e eform(Pos, 6, 1) | calc l form(Pos, -6, 0) | top 1 | select Pos,f,g,e,l"));
        // NaN is written without the width.
        assertEquals(List.of("NaN"), run(ctx, "gor sample.gor | calc x form(0 / 0.0, 8, 2) | top 1 | select x"));
    }

    @Test
    public void likeRlikeAndTildeMatchTheWholeText() {
        var ctx = ctxFor(TestSources.sampleGor());
        assertEquals(List.of("100", "150"), run(ctx, "gor sample.gor | where Ref like 'A*' | select Pos"));
        assertEquals(List.of("100", "150"), run(ctx, "gor sample.gor | where Ref ~ 'a' | select Pos"));
        assertEquals(List.of(), run(ctx, "gor sample.gor | where Ref like 'a'"));
        assertEquals(List.of("chr1"), run(ctx, "gor sample.gor | where Chrom rlike 'chr[1]' | top 1 | select Chrom"));
        // LIKE leaves every character but * and ? to the regular expression, as old gorpipe does.
        assertEquals(5, run(ctx, "gor sample.gor | where Chrom like 'chr.'").size());
        assertEquals(List.of(), run(ctx, "gor sample.gor | where Chrom like 'chr'"));
    }

    @Test
    public void replaceContainsListAddAndListHasAnyWorkOnTextAsOldGorpipeDoes() {
        var ctx = ctxFor(TestSources.sampleGor());
        assertEquals(List.of("chr1\t100\ta", "chr2\t150\ta"),
                run(ctx, "gor sample.gor | where Ref = 'A' | top 2 | calc x replace(Ref, 'A', 'a') | select Chrom,Pos,x"));
        // An empty answer is an empty cell; nothing found leaves the text as it was.
        assertEquals(List.of("\tA"), run(ctx, "gor sample.gor | where Ref = 'A' | top 1 | calc x replace(Ref, 'A', '') | calc y replace(Ref, 'Q', 'z') | select x,y"));
        // CONTAINS ignores case and needs every item; LISTADD adds to the end, or starts the list.
        assertEquals(2, run(ctx, "gor sample.gor | where contains(Ref, 'a') and contains(Ref, 'A', '')").size());
        assertEquals(List.of("A,x;y\tx"), run(ctx, "gor sample.gor | where Ref = 'A' | top 1 | calc l listadd(Ref, 'x') | calc m listadd(l, 'y', ';') | calc n listadd('', 'x') | select m,n"));
        // LISTHASANY splits a list it is given in a column, but takes quoted items whole.
        assertEquals(2, run(ctx, "gor sample.gor | calc l 'b,a' | where listhasany(Ref, l)").size());
        assertEquals(0, run(ctx, "gor sample.gor | where listhasany(Ref, 'b,a')").size());
        assertEquals(2, run(ctx, "gor sample.gor | where listhasany(Ref, 'b', 'a')").size());
    }

    @Test
    public void listFilterKeepsTheItemsItsFilterHoldsForAsOldGorpipeDoes() {
        var ctx = ctxFor(TestSources.sampleGor());
        String top = "gor sample.gor | where Ref = 'A' | top 1 | ";
        // x is the item, i its place from 1; empty items between delimiters are items, the one
        // after the last delimiter is not.
        assertEquals(List.of("b,,c\ta"), run(ctx, top + "calc l 'a,b,,c,' | calc k listfilter(l, 'i > 1') "
                + "| calc m listfilter(l, 'x = \"a\"') | select k,m"));
        assertEquals(List.of("b;c"), run(ctx, top + "calc l 'a;b;;c' | calc k listfilter(l, 'x != \"\" and i > 1', ';') | select k"));
        // An empty delimiter makes each character an item; nothing kept is an empty cell.
        assertEquals(List.of("ac\t"), run(ctx, top + "calc l 'abc' | calc k listfilter(l, 'x != \"b\"', '') "
                + "| calc m listfilter(l, 'i > 5') | select k,m"));
    }

    @Test
    public void replaceGivesColumnsTheirExpressionsValuesFromTheRowAsItCameIn() {
        var ctx = ctxFor(TestSources.sampleGor());
        String top = "gor sample.gor | where Ref = 'A' | top 1 | calc a 'x,y' | calc b 'P' | ";
        // #rc is the column replaced; one expression for every column, or one each, paired in
        // the order given; Chrom and Pos are left as they are.
        assertEquals(List.of("chr1\t100\tX,Y\tP"), run(ctx, top + "replace Pos,a,b upper(#rc) | select Chrom,Pos,a,b"));
        assertEquals(List.of("x\tp"), run(ctx, top + "replace b,a lower(#rc),listfilter(#rc, 'i = 1') | select a,b"));
        // Every value is worked out before any is set, so two columns swap; the column takes
        // its expression's type and keeps its name and place.
        assertEquals(List.of("P\tx,y"), run(ctx, top + "replace a,b b,a | select a,b"));
        assertEquals(List.of("6"), run(ctx, top + "calc n 5 | replace N n + 1 | where n > 5 | select n"));
    }

    @Test
    public void calcRefusesAColumnNameTheInputHasAndRenamesSymbolsAsOldGorpipeDoes() {
        var ctx = ctxFor(TestSources.sampleGor());
        String top = "gor sample.gor | where Ref = 'A' | top 1 | ";
        // A name the input has already, in any case, is refused, as old gorpipe refuses it.
        for (String q : List.of("calc pos 1", "calc x 1 | calc X 2")) {
            IllegalArgumentException e = org.junit.Assert.assertThrows(q, IllegalArgumentException.class,
                    () -> run(ctx, top + q));
            assertEquals(q, true, e.getMessage().startsWith("Error: Duplicate column name"));
        }
        // Symbols old gorpipe does not keep in a column name become x.
        assertEquals(List.of("1\t2"), run(ctx, top + "calc a-b 1 | calc c/d 2 | select axb,cxd"));
        // Told to allow duplicate columns, old gorpipe adds x to the name until it is new.
        System.setProperty("gor.iterators.allowDuplicateColumns", "true");
        try {
            assertEquals(List.of("1\t2\t3"), run(ctx, top + "calc a 1 | calc A 2 | calc a 3 | select a,ax,axx"));
        } finally {
            System.clearProperty("gor.iterators.allowDuplicateColumns");
        }
    }

    @Test
    public void textFunctionsAnswerAsOldGorpipeDoes() {
        var ctx = ctxFor(TestSources.sampleGor());
        // MD5 as old gorpipe writes it: the digest's magnitude in base 26.
        assertEquals(List.of("chr\t1\t3\ta b\t11f7hm1jeo43jj64obo3h3e8gpl3\tx"),
                run(ctx, "gor sample.gor | top 1 | calc a left(Chrom, 3) | calc b right(Chrom, 1) | calc c posof(Chrom, '1') "
                        + "| calc d trim('  a b ') | calc e md5(Ref) | calc f decode(Ref, 'A,x, C , y ,z') | select a,b,c,d,e,f"));
        // DECODE trims its items; an odd one out is the answer when nothing matches.
        assertEquals(List.of("x", "y", "z"), run(ctx, "gor sample.gor | top 3 | calc f decode(Ref, 'A,x, C , y ,z') | select f"));
        assertEquals(List.of("-1\t9c9c5amjfc5a991bkm8dhc8mdjg\tchr1"),
                run(ctx, "gor sample.gor | top 1 | calc a posof(Ref, 'Q') | calc b md5('') | calc c left(Chrom, 99) | select a,b,c"));
    }

    @Test
    public void leftAndRightFailOnANegativeCountAsOldGorpipeDoes() {
        var text = new org.gorpipe.gornew.api.StringColumn(new String[]{"abc"});
        var negative = new org.gorpipe.gornew.api.IntColumn(new int[]{-1});
        for (var fn : List.of(org.gorpipe.gornew.functions.StringFn.left(), org.gorpipe.gornew.functions.StringFn.right())) {
            try {
                fn.evaluate(List.of(text, negative), 1);
                org.junit.Assert.fail(fn.name() + " took a negative count");
            } catch (IllegalArgumentException expected) {
                // as old gorpipe
            }
        }
    }

    @Test
    public void minMaxAndRoundAreTypedAsOldGorpipeTypesThem() {
        var ctx = ctxFor(TestSources.sampleGor());
        // Two whole numbers an int, a whole number and a double a double; two texts compared as text.
        // ROUND rounds half up.
        assertEquals(List.of("100\t2.5\tB\t33\t-2", "150\t2.5\tC\t67\t-2"),
                run(ctx, "gor sample.gor | top 2 | calc a min(Pos, 150) | calc b min(Pos, 2.5) | calc c max(Ref, 'B') "
                        + "| calc d round(Pos / 3.0) | calc e round(-2.5) | select a,b,c,d,e"));
    }

    private static List<String> run(ExecutionContext ctx, String query) {
        var logical = new QueryParser(ctx).parse(query);
        var optimized = Optimizer.defaults().optimize(logical);
        PhysicalPlan physical = new QueryPlanner().plan(optimized);
        List<String> out = new ArrayList<>();
        try (CloseableBatchIterator it = physical.execute(ctx)) {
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
