package org.gorpipe.gornew;

import com.sun.net.httpserver.HttpServer;
import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.planner.QueryPlanner;
import org.gorpipe.test.IntegrationTests;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.experimental.categories.Category;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

@Category(IntegrationTests.class)
public class HttpSourceIT {

    private HttpServer server;
    private int port;

    private static final String GOR_BODY =
            "#Chrom\tPos\tRef\tAlt\n" +
                    "chr1\t100\tA\tG\n" +
                    "chr1\t200\tC\tT\n" +
                    "chr2\t50\tT\tC\n";

    @Before
    public void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/test.gor", exchange -> {
            byte[] bytes = GOR_BODY.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/tab-separated-values");
            exchange.getResponseHeaders().add("Content-Length", String.valueOf(bytes.length));
            exchange.getResponseHeaders().add("Accept-Ranges", "bytes");
            String method = exchange.getRequestMethod();
            if ("HEAD".equalsIgnoreCase(method)) {
                exchange.sendResponseHeaders(200, -1);
                exchange.close();
                return;
            }
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        port = server.getAddress().getPort();
    }

    @After
    public void stopServer() {
        if (server != null) server.stop(0);
    }

    @Test
    public void readsHttpUrl() {
        String url = "http://127.0.0.1:" + port + "/test.gor";
        try (SimpleContext ctx = new SimpleContext(Paths.get("."), 1, "http-it")) {
            var logical = new QueryParser(ctx).parse("gor " + url + " | top 2");
            var optimized = Optimizer.defaults().optimize(logical);
            PhysicalPlan physical = new QueryPlanner().plan(optimized);

            List<String> rows = new ArrayList<>();
            try (CloseableBatchIterator it = physical.execute(ctx)) {
                while (it.hasNext()) {
                    RecordBatch b = it.next();
                    for (int r = 0; r < b.rowCount(); r++) {
                        StringBuilder sb = new StringBuilder();
                        for (int c = 0; c < b.schema().size(); c++) {
                            if (c > 0) sb.append('\t');
                            if (!b.column(c).isNull(r)) sb.append(b.column(c).getString(r));
                        }
                        rows.add(sb.toString());
                    }
                }
            }

            assertEquals(2, rows.size());
            assertEquals("chr1\t100\tA\tG", rows.get(0));
            assertEquals("chr1\t200\tC\tT", rows.get(1));
            assertTrue(physical.schema().size() == 4);
        }
    }
}
