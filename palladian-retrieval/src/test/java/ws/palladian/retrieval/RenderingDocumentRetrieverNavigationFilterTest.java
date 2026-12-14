package ws.palladian.retrieval;

import org.junit.Test;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebDriverException;
import org.openqa.selenium.logging.LogEntries;
import org.openqa.selenium.logging.LogEntry;
import org.openqa.selenium.logging.Logs;
import org.openqa.selenium.remote.RemoteWebDriver;
import org.w3c.dom.Document;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Unit tests for {@link RenderingDocumentRetriever#setUrlFilter} and {@link RenderingDocumentRetriever#setRemoteAddressFilter}: pages that are on, or
 * contacted, something refused are never handed out.
 */
public class RenderingDocumentRetrieverNavigationFilterTest {

    private static final String PUBLIC_URL = "http://public.test/";
    private static final String INTERNAL_URL = "http://internal.test/data";

    private static RenderingDocumentRetriever retriever(FakeDriver driver) {
        RenderingDocumentRetriever retriever = new RenderingDocumentRetriever(driver);
        retriever.setTimeoutSeconds(1);
        retriever.setUrlFilter(url -> !url.contains("internal"));
        // 10.x stands for an internal address
        retriever.setRemoteAddressFilter(address -> !address.getHostAddress().startsWith("10."));
        return retriever;
    }

    @Test
    public void refusedUrlIsNeverOpened() {
        FakeDriver driver = new FakeDriver();
        RenderingDocumentRetriever retriever = retriever(driver);
        List<String> failedUrls = new ArrayList<>();
        retriever.setErrorCallback(trial -> failedUrls.add(trial.getUrl()));

        assertNull(retriever.getWebDocument(INTERNAL_URL));
        assertEquals(Collections.singletonList(INTERNAL_URL), failedUrls);
        assertTrue(driver.openedUrls.isEmpty());
        assertBlocked(() -> retriever.goTo(INTERNAL_URL));
        assertBlocked(() -> retriever.goTo(INTERNAL_URL, webDriver -> true));
        assertTrue(driver.openedUrls.isEmpty());
    }

    @Test
    public void redirectToRefusedUrlIsNotUsed() {
        FakeDriver driver = new FakeDriver();
        driver.redirects.put(PUBLIC_URL, INTERNAL_URL);
        RenderingDocumentRetriever retriever = retriever(driver);

        assertNull(retriever.getWebDocument(PUBLIC_URL));
        assertBlocked(() -> retriever.goTo(PUBLIC_URL, true));
    }

    @Test
    public void pageContactingRefusedAddressIsNotUsed() {
        FakeDriver driver = new FakeDriver();
        driver.pageLogs.put(PUBLIC_URL, Arrays.asList(responseReceived("93.184.216.34"), responseReceived("10.0.0.5")));
        driver.pageLogs.put("http://other.test/", Collections.singletonList(responseReceived("93.184.216.34")));
        RenderingDocumentRetriever retriever = retriever(driver);

        assertNull(retriever.getWebDocument(PUBLIC_URL));
        assertNotNull(retriever.getWebDocument("http://other.test/"));
    }

    @Test
    public void redirectHopToRefusedAddressIsNotUsed() {
        FakeDriver driver = new FakeDriver();
        driver.pageLogs.put(PUBLIC_URL, Arrays.asList(redirect("10.0.0.5"), responseReceived("93.184.216.34")));
        RenderingDocumentRetriever retriever = retriever(driver);

        assertNull(retriever.getWebDocument(PUBLIC_URL));
    }

    @Test
    public void entriesOfThePreviousPageDoNotCount() {
        FakeDriver driver = new FakeDriver();
        driver.log.add(responseReceived("10.0.0.5"));
        driver.pageLogs.put(PUBLIC_URL, Collections.singletonList(responseReceived("93.184.216.34")));
        RenderingDocumentRetriever retriever = retriever(driver);

        assertNotNull(retriever.getWebDocument(PUBLIC_URL));
    }

    /** Asking for the same URL again does not navigate, the page the browser still shows stays refused. */
    @Test
    public void refusalSticksUntilTheNextNavigation() {
        FakeDriver driver = new FakeDriver();
        driver.pageLogs.put(PUBLIC_URL, Collections.singletonList(responseReceived("10.0.0.5")));
        RenderingDocumentRetriever retriever = retriever(driver);

        assertNull(retriever.getWebDocument(PUBLIC_URL));
        assertNull(retriever.getWebDocument(PUBLIC_URL));
        assertNull(retriever.getCurrentWebDocument());
        assertEquals(1, driver.openedUrls.size());
    }

    @Test
    public void navigationByScriptAfterLoadingIsNotUsed() {
        FakeDriver driver = new FakeDriver();
        RenderingDocumentRetriever retriever = retriever(driver);
        retriever.goTo(PUBLIC_URL);
        assertNotNull(retriever.getCurrentWebDocument());

        // the page sends the browser somewhere else after it loaded
        driver.currentUrl = "http://rebound.test/";
        driver.log.add(responseReceived("10.0.0.5"));
        assertNull(retriever.getCurrentWebDocument());
    }

    @Test
    public void unreadableLogRefusesThePage() {
        FakeDriver driver = new FakeDriver();
        driver.logUnreadable = true;
        RenderingDocumentRetriever retriever = retriever(driver);

        assertNull(retriever.getWebDocument(PUBLIC_URL));
    }

    @Test
    public void withoutFiltersNothingIsChecked() {
        FakeDriver driver = new FakeDriver();
        driver.logUnreadable = true;
        driver.redirects.put(PUBLIC_URL, INTERNAL_URL);
        RenderingDocumentRetriever retriever = new RenderingDocumentRetriever(driver);
        retriever.setTimeoutSeconds(1);

        Document document = retriever.getWebDocument(PUBLIC_URL);
        assertNotNull(document);
        assertEquals(INTERNAL_URL, document.getDocumentURI());
    }

    @Test
    public void readsAddressesFromLogMessages() {
        assertEquals(Collections.singletonList("10.0.0.5"), RenderingDocumentRetriever.getRemoteAddresses(responseReceived("10.0.0.5")));
        assertEquals(Collections.singletonList("10.0.0.5"), RenderingDocumentRetriever.getRemoteAddresses(redirect("10.0.0.5")));
        assertTrue(RenderingDocumentRetriever.getRemoteAddresses("{\"message\":{\"method\":\"Network.dataReceived\",\"params\":{}}}").isEmpty());

        RenderingDocumentRetriever retriever = retriever(new FakeDriver());
        assertTrue(retriever.isAllowedRemoteAddress("[2001:db8::1]"));
        assertTrue(retriever.isAllowedRemoteAddress(""));
        assertFalse(retriever.isAllowedRemoteAddress("10.1.2.3"));
        // never resolved, an address that is no literal cannot be verified
        assertFalse(retriever.isAllowedRemoteAddress("example.com"));
    }

    private static void assertBlocked(Runnable navigation) {
        try {
            navigation.run();
            fail("navigation should be refused");
        } catch (RenderingDocumentRetriever.NavigationBlockedException e) {
            // expected
        }
    }

    private static String responseReceived(String address) {
        return "{\"message\":{\"method\":\"Network.responseReceived\",\"params\":{\"response\":{\"url\":\"http://x.test/\",\"remoteIPAddress\":\"" + address
                + "\",\"remotePort\":80}}},\"webview\":\"1\"}";
    }

    private static String redirect(String address) {
        return "{\"message\":{\"method\":\"Network.requestWillBeSent\",\"params\":{\"request\":{\"url\":\"http://y.test/\"},\"redirectResponse\":{\"url\":\"http://x.test/\","
                + "\"remoteIPAddress\":\"" + address + "\",\"remotePort\":80}}},\"webview\":\"1\"}";
    }

    /** A browser that "loads" pages instantly: follows the configured redirects and writes the configured performance log entries. */
    private static final class FakeDriver extends RemoteWebDriver {
        final Map<String, String> redirects = new HashMap<>();
        final Map<String, List<String>> pageLogs = new HashMap<>();
        final List<String> log = new ArrayList<>();
        final List<String> openedUrls = new ArrayList<>();
        boolean logUnreadable;
        String currentUrl = "about:blank";

        @Override
        public void get(String url) {
            openedUrls.add(url);
            currentUrl = redirects.getOrDefault(url, url);
            log.addAll(pageLogs.getOrDefault(url, Collections.emptyList()));
        }

        @Override
        public String getCurrentUrl() {
            return currentUrl;
        }

        @Override
        public String getPageSource() {
            return "<html><head><title>ok</title></head><body><p>ok</p></body></html>";
        }

        @Override
        public Object executeScript(String script, Object... args) {
            return "complete";
        }

        @Override
        public WebDriver.Options manage() {
            Logs logs = new Logs() {
                @Override
                public LogEntries get(String logType) {
                    if (logUnreadable) {
                        throw new WebDriverException("log type 'performance' not found");
                    }
                    List<LogEntry> entries = new ArrayList<>();
                    for (String message : log) {
                        entries.add(new LogEntry(Level.INFO, 0, message));
                    }
                    log.clear();
                    return new LogEntries(entries);
                }

                @Override
                public Set<String> getAvailableLogTypes() {
                    return Collections.singleton("performance");
                }
            };
            return (WebDriver.Options) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{WebDriver.Options.class},
                    (proxy, method, args) -> "logs".equals(method.getName()) ? logs : null);
        }
    }
}
