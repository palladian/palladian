package ws.palladian.retrieval.search;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import ws.palladian.persistence.json.JsonObject;
import ws.palladian.retrieval.resources.WebContent;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * How {@link AbstractOpenverseSearcher} reports HTTP error statuses: a rate limit must be recognizable as such, and
 * every other status must at least show up in the message -- without that, a failing Openverse search says nothing
 * about why it failed.
 *
 * @author David Urbansky
 */
public class OpenverseSearcherErrorTest {

    private HttpServer httpServer;

    private int port;

    @Before
    public void setUp() {
        port = pickPort();
        try {
            httpServer = HttpServer.create(new InetSocketAddress(port), 0);
        } catch (IOException e) {
            Assume.assumeNoException("Could not start HTTP test server", e);
        }
        httpServer.createContext("/rate-limited", respondWith(429, "{\"detail\":\"Request was throttled.\"}", "2"));
        httpServer.createContext("/unavailable", respondWith(503, "upstream is down", null));
        httpServer.setExecutor(Executors.newSingleThreadExecutor());
        httpServer.start();
    }

    @After
    public void tearDown() {
        if (httpServer != null) {
            httpServer.stop(0);
        }
    }

    @Test
    public void rateLimitGivesRateLimitedException() {
        try {
            searchAgainst("/rate-limited");
            fail("expected a RateLimitedException");
        } catch (SearcherException e) {
            assertTrue("expected a RateLimitedException, got " + e.getClass().getName(), e instanceof RateLimitedException);
            assertEquals(Integer.valueOf(2), ((RateLimitedException) e).getTimeUntilReset());
            assertTrue(e.getMessage(), e.getMessage().contains("HTTP status 429"));
            assertTrue(e.getMessage(), e.getMessage().contains("Request was throttled"));
        }
    }

    @Test
    public void otherErrorStatusKeepsStatusAndBodyInTheMessage() {
        try {
            searchAgainst("/unavailable");
            fail("expected a SearcherException");
        } catch (SearcherException e) {
            assertFalse("a 503 is not a rate limit", e instanceof RateLimitedException);
            assertTrue(e.getMessage(), e.getMessage().contains("HTTP status 503"));
            assertTrue(e.getMessage(), e.getMessage().contains("upstream is down"));
        }
    }

    private void searchAgainst(String path) throws SearcherException {
        var searcher = new TestOpenverseSearcher("http://localhost:" + port + path);
        searcher.search(new MultifacetQuery.Builder().setText("anything").setResultCount(1).create());
    }

    private static HttpHandler respondWith(int statusCode, String body, String retryAfter) {
        return new HttpHandler() {
            @Override
            public void handle(HttpExchange exchange) throws IOException {
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                if (retryAfter != null) {
                    exchange.getResponseHeaders().add("Retry-After", retryAfter);
                }
                exchange.sendResponseHeaders(statusCode, bytes.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
            }
        };
    }

    private static int pickPort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** An Openverse searcher which talks to the local test server instead of the real API. */
    private static final class TestOpenverseSearcher extends AbstractOpenverseSearcher<WebContent> {
        private final String url;

        private TestOpenverseSearcher(String url) {
            super(null, null);
            this.url = url;
        }

        @Override
        protected WebContent parseResult(JsonObject json) {
            throw new UnsupportedOperationException("no result is ever parsed in these tests");
        }

        @Override
        protected String buildRequest(String searchTerms, int page, int resultsPerPage) {
            return url;
        }

        @Override
        public String getName() {
            return "Openverse Test";
        }
    }
}
