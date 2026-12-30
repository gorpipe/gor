package org.gorpipe.gornew;

import org.gorpipe.gornew.script.Script;
import org.gorpipe.gornew.script.ScriptParser;
import org.gorpipe.gornew.script.Statement;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ScriptParserTest {

    @Test
    public void singleMainStatement() {
        Script s = ScriptParser.parse("gor x | top 10");
        assertEquals(1, s.statements().size());
        assertFalse(s.main().isCreate());
        assertEquals("gor x | top 10", s.main().body());
    }

    @Test
    public void createAndMain() {
        Script s = ScriptParser.parse("create foo = gor x | top 5; gor [foo]");
        assertEquals(2, s.statements().size());
        Statement c = s.creates().get(0);
        assertTrue(c.isCreate());
        assertEquals("foo", c.name());
        assertEquals("gor x | top 5", c.body());
        assertEquals("gor [foo]", s.main().body().trim());
    }

    @Test
    public void inlineSubqueryBecomesAnonymousCreate() {
        Script s = ScriptParser.parse("gor <(gor x | top 3)");
        assertEquals(2, s.statements().size());
        Statement anon = s.creates().get(0);
        assertTrue(anon.isCreate());
        assertTrue(anon.name().startsWith("__anon"));
        assertEquals("gor x | top 3", anon.body());
        assertEquals("gor [" + anon.name() + "]", s.main().body().trim());
    }

    @Test
    public void nestedInlineSubqueries() {
        Script s = ScriptParser.parse("gor <(gor <(gor x) | top 2) | top 1");
        // Two anonymous creates (innermost first) plus the main.
        assertEquals(3, s.statements().size());
        List<Statement> cs = s.creates();
        assertTrue(cs.get(0).name().startsWith("__anon"));
        assertTrue(cs.get(1).name().startsWith("__anon"));
    }

    @Test
    public void subqueryInAPipeClosesAsOldGorpipeClosesIt() {
        Script s = ScriptParser.parse("gor a.gor | join -snpsnp <(gor b.gor | where Pos > 3) | top 2");
        Statement anon = s.creates().get(0);
        assertEquals("gor b.gor | where Pos > 3", anon.body());
        assertEquals("gor a.gor | join -snpsnp [" + anon.name() + "] | top 2", s.main().body().trim());
    }

    @Test
    public void aComparisonWithAParenthesisIsNotASubquery() {
        Script s = ScriptParser.parse("gor a.gor | where Pos <(Count+1) and Pos <( 5 )");
        assertEquals(1, s.statements().size());
        assertEquals("gor a.gor | where Pos <(Count+1) and Pos <( 5 )", s.main().body().trim());
    }

    @Test
    public void defAliasExpanded() {
        Script s = ScriptParser.parse("DEF mypath = /tmp/x.gor;\ngor mypath | top 2");
        // After DEF expansion, main body should not contain "mypath"
        assertFalse(s.main().body().contains("mypath"));
        assertTrue(s.main().body().contains("/tmp/x.gor"));
    }
}
