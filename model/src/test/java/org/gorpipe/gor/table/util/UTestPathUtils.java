/*
 *  BEGIN_COPYRIGHT
 *
 *  Copyright (C) 2011-2013 deCODE genetics Inc.
 *  Copyright (C) 2013-2019 WuXi NextCode Inc.
 *  All Rights Reserved.
 *
 *  GORpipe is free software: you can redistribute it and/or modify
 *  it under the terms of the AFFERO GNU General Public License as published by
 *  the Free Software Foundation.
 *
 *  GORpipe is distributed "AS-IS" AND WITHOUT ANY WARRANTY OF ANY KIND,
 *  INCLUDING ANY IMPLIED WARRANTY OF MERCHANTABILITY,
 *  NON-INFRINGEMENT, OR FITNESS FOR A PARTICULAR PURPOSE. See
 *  the AFFERO GNU General Public License for the complete license terms.
 *
 *  You should have received a copy of the AFFERO GNU General Public License
 *  along with GORpipe.  If not, see <http://www.gnu.org/licenses/agpl-3.0.html>
 *
 *  END_COPYRIGHT
 */

package org.gorpipe.gor.table.util;

import org.gorpipe.gor.table.util.PathUtils;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.net.URI;
import java.nio.file.Path;
import java.nio.file.Paths;


/**
 * Unit tests for gor table logs.
 * <p>
 */
public class UTestPathUtils {

    @Rule
    public TemporaryFolder workDir = new TemporaryFolder();
    private Path workDirPath;

    @Before
    public void setupTest() {
        workDirPath = workDir.getRoot().toPath();
    }

    @Test
    public void testRelativizePath() {
        Assert.assertEquals(null, PathUtils.relativize(Paths.get("a/b/c"), null));

        Assert.assertEquals(Paths.get("d"), PathUtils.relativize(Paths.get("a/b/c"), Paths.get("a/b/c/d")));
        Assert.assertEquals(Paths.get("d"), PathUtils.relativize(Paths.get("/a/b/c"), Paths.get("/a/b/c/d")));
        Assert.assertEquals(Paths.get("d"), PathUtils.relativize(Paths.get("/a/b/c"), Paths.get("d")));

        Assert.assertEquals(Paths.get("/e/f/g"), PathUtils.relativize(Paths.get("/a/b/c"), Paths.get("/e/f/g")));
        Assert.assertEquals(Paths.get("b/c/f"), PathUtils.relativize(Paths.get("/a/b/c"), Paths.get("b/c/f")));

        Assert.assertEquals(Paths.get("d/x.gor"), PathUtils.relativize(Paths.get("a/b/c/y.gord").getParent(), Paths.get("a/b/c/d/x.gor")));
    }

    @Test
    public void testRelativizeURI() {
        Assert.assertEquals(null, PathUtils.relativize(URI.create("a/b/c"), (URI)null));
        
        Assert.assertEquals("d", PathUtils.relativize(URI.create("a/b/c"), "a/b/c/d"));
        Assert.assertEquals("d", PathUtils.relativize(URI.create("/a/b/c"), "/a/b/c/d"));
        Assert.assertEquals("d", PathUtils.relativize(URI.create("/a/b/c"), "d"));

        Assert.assertEquals("/e/f/g", PathUtils.relativize(URI.create("/a/b/c"), "/e/f/g"));
        Assert.assertEquals("b/c/f", PathUtils.relativize(URI.create("/a/b/c"), "b/c/f"));

        Assert.assertEquals("d/x.gor", PathUtils.relativize(URI.create(Paths.get("a/b/c/y.gord").getParent().toString()), "a/b/c/d/x.gor"));
    }

    @Test
    public void testRelativizeString() {
        Assert.assertEquals(null, PathUtils.relativize("a/b/c", null));

        Assert.assertEquals("a/b/c", PathUtils.relativize((String)null, "a/b/c"));

        Assert.assertEquals("/a/b/c", PathUtils.relativize("", "/a/b/c"));

        Assert.assertEquals("d", PathUtils.relativize("a/b/c", "a/b/c/d"));
        Assert.assertEquals("d", PathUtils.relativize("/a/b/c", "/a/b/c/d"));
        Assert.assertEquals("d", PathUtils.relativize("/a/b/c", "d"));

        Assert.assertEquals("d", PathUtils.relativize("a/b/c/", "a/b/c/d"));
        Assert.assertEquals("d", PathUtils.relativize("/a/b/c/", "/a/b/c/d"));
        Assert.assertEquals("d", PathUtils.relativize("/a/b/c/", "d"));

        Assert.assertEquals("a/b/c/d", PathUtils.relativize("/", "/a/b/c/d"));

        Assert.assertEquals("/e/f/g", PathUtils.relativize("/a/b/c", "/e/f/g"));
        Assert.assertEquals("b/c/f", PathUtils.relativize("/a/b/c", "b/c/f"));

        Assert.assertEquals("d/x.gor", PathUtils.relativize(Path.of("a/b/c/y.gord").getParent().toString(), "a/b/c/d/x.gor"));

        // The root must match whole path segments (ENGKNOW-4385).
        Assert.assertEquals("../tests/data/x.gor", PathUtils.relativize("./", "../tests/data/x.gor"));
        Assert.assertEquals("../tests/data/x.gor", PathUtils.relativize(".", "../tests/data/x.gor"));
        Assert.assertEquals("/a/bc/d", PathUtils.relativize("/a/b", "/a/bc/d"));
    }

    /** What normalize(String) did before the plain path shortcut (ENGKNOW-4448). */
    private static String normalizeByUri(String uri) {
        try {
            return URI.create(PathUtils.fixFileSchema(PathUtils.convertSlashes(uri))).normalize().toString();
        } catch (IllegalArgumentException e) {
            return "IllegalArgumentException";
        }
    }

    private static String normalizeOrError(String uri) {
        try {
            return PathUtils.normalize(uri);
        } catch (IllegalArgumentException e) {
            return "IllegalArgumentException";
        }
    }

    @Test
    public void testNormalizeStringSameAsUriNormalize() {
        String[] paths = {"", "a", "a/b.gorz", "/a/b.gorz", "a/b/", "/", ".", "..", "./a", "../a", "a/./b", "a/../b",
                "a/..", "a/.", "a//b", "//a/b", "/a//b/", "a/b//", ".a/b", "..a/b", "a/.b", "a/..b", "a/b.", "a/b..",
                "a/.../b", "a\\b\\c.gorz", "a\\..\\b", "file:/a/b", "file:///a/b", "file://a/b", "file:a/b",
                "file:///a/../b", "s3://bucket/a/b.gorz", "s3://bucket/a/../b.gorz", "s3://bucket//a", "oci://b/a/./c",
                "http://host:80/a/b?x=1#f", "a b", "a%20b", "a%2Fb", "a?b", "a#b", "a:b", "a:b/c", "./a:b", "a/b:c",
                "~/a", "a+b=c,d@e", "a(b)", "a'b", "a;b", "a&b", "a$b", "a!b", "a*b", "\u00e1/b", "a|b", "a\tb",
                ".wgs.buckets/b_000001.gorz", "variants/wgs/2026/1/PN00000001.dragen.hard-filtered.genotyped.gorz"};
        for (String path : paths) {
            Assert.assertEquals("normalize(\"" + path + "\")", normalizeByUri(path), normalizeOrError(path));
        }
    }

    @Test
    public void testNormalizeStringSameAsUriNormalizeRandomPaths() {
        String[] parts = {"a", "b1", ".", "..", "/", "/", "//", "\\", ":", "%", "%20", " ", "?", "#", "~", "+", "=",
                ",", "@", "-", "_", "file:", "s3://", ".gorz", "\u00e1", "|"};
        java.util.Random random = new java.util.Random(4448);
        for (int i = 0; i < 200_000; i++) {
            StringBuilder path = new StringBuilder();
            for (int j = random.nextInt(8); j > 0; j--) {
                path.append(parts[random.nextInt(parts.length)]);
            }
            Assert.assertEquals("normalize(\"" + path + "\")", normalizeByUri(path.toString()), normalizeOrError(path.toString()));
        }
    }

    @Test
    public void testPlainNormalPathSkipsUriParsing() {
        // The paths a dictionary normally holds must take the shortcut, that is what makes the table load fast.
        Assert.assertTrue(PathUtils.isPlainNormalPath("variants/wgs/2026/1/PN00000001.dragen.hard-filtered.genotyped.gorz"));
        Assert.assertTrue(PathUtils.isPlainNormalPath(".wgs.buckets/b_000001.gorz"));
        Assert.assertTrue(PathUtils.isPlainNormalPath("/abs/path/file.gorz"));
        Assert.assertFalse(PathUtils.isPlainNormalPath("./a.gorz"));
        Assert.assertFalse(PathUtils.isPlainNormalPath("a/../b.gorz"));
        Assert.assertFalse(PathUtils.isPlainNormalPath("a//b.gorz"));
        Assert.assertFalse(PathUtils.isPlainNormalPath("s3://bucket/a.gorz"));
        Assert.assertFalse(PathUtils.isPlainNormalPath("a b.gorz"));
    }
}
