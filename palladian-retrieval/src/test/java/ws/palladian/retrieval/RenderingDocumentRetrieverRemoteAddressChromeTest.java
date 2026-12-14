package ws.palladian.retrieval;

import com.sun.net.httpserver.HttpServer;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.openqa.selenium.chrome.ChromeDriver;
import org.openqa.selenium.chrome.ChromeOptions;
import org.w3c.dom.Document;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

/**
 * {@link RenderingDocumentRetriever#setRemoteAddressFilter} with a real local Chrome: the addresses come from Chrome's performance log. 127.0.0.2 stands
 * for an internal address, the pages are served on 127.0.0.1. Skipped if no Chrome can be started.
 */
public class RenderingDocumentRetrieverRemoteAddressChromeTest {

    private static final String REFUSED_ADDRESS = "127.0.0.2";

    private HttpServer httpServer;
    private int port;
    private ChromeDriver driver;

    @Before
    public void setUp() throws IOException {
        httpServer = HttpServer.create(new InetSocketAddress(0), 0);
        port = httpServer.getAddress().getPort();
        httpServer.createContext("/redirect", exchange -> {
            exchange.getResponseHeaders().add("Location", "http://" + REFUSED_ADDRESS + ":" + port + "/target");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        httpServer.createContext("/target", exchange -> respond(exchange, "<html><body><p>target</p></body></html>"));
        // a real image type: Chrome drops an HTML answer to an img request before it is logged as a response (the page could not read it either)
        httpServer.createContext("/image", exchange -> respond(exchange, "<html><body><p>image</p><img src=\"http://" + REFUSED_ADDRESS + ":" + port
                + "/pixel.png\"></body></html>"));
        httpServer.createContext("/pixel.png", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "image/png");
            exchange.sendResponseHeaders(200, 1);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(0);
            }
        });
        httpServer.createContext("/plain", exchange -> respond(exchange, "<html><body><p>plain</p></body></html>"));
        httpServer.start();

        ChromeOptions options = new ChromeOptions();
        options.addArguments("--headless=new");
        RenderingDocumentRetriever.enableRemoteAddressLog(options);
        try {
            driver = new ChromeDriver(options);
        } catch (Exception e) {
            Assume.assumeNoException("no local Chrome", e);
        }
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, String html) throws IOException {
        byte[] body = html.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "text/html; charset=UTF-8");
        exchange.sendResponseHeaders(200, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    @After
    public void tearDown() {
        if (driver != null) {
            driver.quit();
        }
        httpServer.stop(0);
    }

    private RenderingDocumentRetriever retriever() {
        RenderingDocumentRetriever retriever = new RenderingDocumentRetriever(driver);
        retriever.setRemoteAddressFilter(address -> !REFUSED_ADDRESS.equals(address.getHostAddress()));
        return retriever;
    }

    @Test
    public void redirectToRefusedAddressIsNotUsed() {
        assertNull(retriever().getWebDocument("http://127.0.0.1:" + port + "/redirect"));
    }

    @Test
    public void subresourceFromRefusedAddressRefusesThePage() {
        assertNull(retriever().getWebDocument("http://127.0.0.1:" + port + "/image"));
    }

    @Test
    public void pageOnAllowedAddressIsUsed() {
        RenderingDocumentRetriever retriever = retriever();
        // a refused page before must not count against the next one
        assertNull(retriever.getWebDocument("http://127.0.0.1:" + port + "/redirect"));
        Document document = retriever.getWebDocument("http://127.0.0.1:" + port + "/plain");
        assertNotNull(document);
        assertEquals("http://127.0.0.1:" + port + "/plain", document.getDocumentURI());
    }
}
