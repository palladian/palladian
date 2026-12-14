package ws.palladian.retrieval;

import io.github.bonigarcia.wdm.WebDriverManager;
import io.github.bonigarcia.wdm.config.DriverManagerType;
import org.openqa.selenium.*;
import org.openqa.selenium.Cookie;
import org.openqa.selenium.chrome.ChromeDriver;
import org.openqa.selenium.chrome.ChromeDriverService;
import org.openqa.selenium.chrome.ChromeOptions;
import org.openqa.selenium.firefox.FirefoxDriver;
import org.openqa.selenium.firefox.FirefoxOptions;
import org.openqa.selenium.firefox.FirefoxProfile;
import org.openqa.selenium.logging.LogEntry;
import org.openqa.selenium.logging.LogType;
import org.openqa.selenium.logging.LoggingPreferences;
import org.openqa.selenium.remote.CapabilityType;
import org.openqa.selenium.remote.RemoteWebDriver;
import org.openqa.selenium.remote.http.ClientConfig;
import org.openqa.selenium.support.ui.ExpectedCondition;
import org.openqa.selenium.support.ui.ExpectedConditions;
import org.openqa.selenium.support.ui.WebDriverWait;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Document;
import ws.palladian.helper.ProgressMonitor;
import ws.palladian.helper.StopWatch;
import ws.palladian.helper.UrlHelper;
import ws.palladian.helper.collection.CollectionHelper;
import ws.palladian.helper.html.HtmlHelper;
import ws.palladian.persistence.json.JsonObject;
import ws.palladian.retrieval.helper.CookieAndAdCleanup;
import ws.palladian.retrieval.parser.ParserFactory;
import ws.palladian.retrieval.search.DocumentRetrievalTrial;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.regex.Pattern;

/**
 * A selenium-based retriever for web documents that should be rendered (execute JS and CSS).
 * <p>
 * Note: This is NOT thread safe, use a RenderingDocumentRetrieverPool for parallel applications.
 *
 * @author David Urbansky, Jaroslav Vankat
 */
public class RenderingDocumentRetriever extends JsEnabledDocumentRetriever {
    private static final Logger LOGGER = LoggerFactory.getLogger(RenderingDocumentRetriever.class);

    /** Label used when a caller invalidates without saying why. */
    public static final String INVALIDATION_CAUSE_UNSPECIFIED = "unspecified";

    private volatile boolean invalidatedByCallback;

    /**
     * Why this retriever was invalidated during the current borrow. Purely diagnostic: the pool aggregates these
     * labels so "the pool replaces N drivers a day" can be broken down into <em>which</em> defect causes it —
     * without it, every replacement looks the same and the cause has to be re-derived from stack traces.
     * Labels must be short and low-cardinality (they are map keys); {@code null} means "not invalidated".
     */
    private volatile String invalidationCause;

    protected RemoteWebDriver driver;

    /**
     * The ChromeDriverService that manages the chromedriver OS process.
     * Stored so we can explicitly stop it during cleanup to prevent orphaned chromedriver processes.
     */
    protected ChromeDriverService driverService;

    protected Consumer<NoSuchSessionException> noSuchSessionExceptionCallback;

    /** Set by the pool that created this retriever, so a close that bypasses the pool still stops it being tracked. */
    private volatile Runnable onClose;

    private boolean deleteDriverCookiesBeforeUse = true;
    private PageLoadStrategy pageLoadStrategy = PageLoadStrategy.NORMAL;

    /** Label for a driver replaced because it stopped answering; see {@link #recordNavigationOutcome(Throwable)}. */
    public static final String INVALIDATION_CAUSE_CONSECUTIVE_DRIVER_TIMEOUTS = "consecutive-driver-timeouts";

    /**
     * After this many page requests in a row whose driver command was never answered, the retriever marks itself
     * invalid so the pool replaces it. 0 disables it (the default, so pools that launch their own Chrome are unchanged).
     */
    private int maxConsecutiveDriverTimeouts = 0;
    private int consecutiveDriverTimeouts = 0;

    /**
     * Decides which URLs the browser may open (true = allowed): checked before navigating and for the URL the browser
     * ended up on (redirects, script navigation). {@code null} allows all URLs.
     */
    private Predicate<String> urlFilter;

    /**
     * Decides which addresses the browser may have contacted for a page (true = allowed), for every response of the
     * page including redirects and script requests. Unlike checking host names, this sees the address the browser
     * really connected to, whatever DNS answered anybody else. Needs the performance log, see
     * {@link #enableRemoteAddressLog(ChromeOptions)}. {@code null} does not check addresses.
     */
    private Predicate<InetAddress> remoteAddressFilter;

    /** The first refused address contacted since the last navigation; while set, the current page is never used. */
    private String refusedRemoteAddress;

    /**
     * Default constructor, doesn't force reloading pages when <code>goTo</code> with the current url is called.
     */
    public RenderingDocumentRetriever() {
        this(DriverManagerType.CHROME, null, HttpRetriever.USER_AGENT, null);
    }

    public RenderingDocumentRetriever(DriverManagerType browser) {
        this(browser, null, HttpRetriever.USER_AGENT, null);
    }

    public RenderingDocumentRetriever(DriverManagerType browser, org.openqa.selenium.Proxy proxy, String userAgent, String driverVersionCode) {
        this(browser, proxy, userAgent, driverVersionCode, null);
    }

    public RenderingDocumentRetriever(DriverManagerType browser, org.openqa.selenium.Proxy proxy, String userAgent, String driverVersionCode, String binaryPath) {
        this(browser, proxy, userAgent, driverVersionCode, binaryPath, null);
    }

    public RenderingDocumentRetriever(DriverManagerType browser, org.openqa.selenium.Proxy proxy, String userAgent, String driverVersionCode, String binaryPath,
            Set<String> additionalOptions) {
        String downloadFilePath = "data/selenium-downloads";
        if (browser == DriverManagerType.FIREFOX) {
            if (driverVersionCode != null) {
                WebDriverManager.firefoxdriver().driverVersion(driverVersionCode).setup();
            } else {
                WebDriverManager.firefoxdriver().setup();
            }

            FirefoxProfile profile = new FirefoxProfile();
            profile.setPreference("browser.download.dir", downloadFilePath);
            profile.setPreference("browser.download.folderList", 2);
            profile.setPreference("browser.download.manager.showWhenStarting", false);

            FirefoxOptions options = new FirefoxOptions();
            options.setAcceptInsecureCerts(true);
            options.addPreference("general.useragent.override", userAgent);
            options.addPreference("intl.accept_languages", "en-US");
            options.addArguments("--headless=new");
            options.setProfile(profile);
            if (binaryPath != null) {
                options.setBinary(binaryPath);
            }

            if (proxy != null) {
                options.setCapability(CapabilityType.PROXY, proxy);
            }

            if (additionalOptions != null) {
                if (additionalOptions.contains(RenderingDocumentRetrieverPool.PAGE_LOAD_NORMAL)) {
                    options.setPageLoadStrategy(PageLoadStrategy.NORMAL);
                } else if (additionalOptions.contains(RenderingDocumentRetrieverPool.PAGE_LOAD_EAGER)) {
                    pageLoadStrategy = PageLoadStrategy.EAGER;
                    options.setPageLoadStrategy(PageLoadStrategy.EAGER);
                }
            }

            driver = new FirefoxDriver(options);
            driver.manage().timeouts().pageLoadTimeout(Duration.ofSeconds(timeoutSeconds));
        } else if (browser == DriverManagerType.CHROME) {
            if (driverVersionCode != null) {
                //                WebDriverManager.chromedriver().browserVersion(driverVersionCode).setup();
                WebDriverManager.chromedriver().driverVersion(driverVersionCode).setup();
            } else {
                WebDriverManager.chromedriver().setup();
            }

            Map<String, Object> prefs = new HashMap<>();
            prefs.put("download.default_directory", downloadFilePath);
            prefs.put("download.prompt_for_download", false);

            ChromeOptions options = new ChromeOptions();
            options.setAcceptInsecureCerts(true);

            options.addArguments("--headless=new");
            options.addArguments("--no-default-browser-check");
            options.addArguments("--lang=en-US");
            options.addArguments("--disable-gpu");
            options.addArguments("--disable-extensions");
            options.addArguments("--disable-background-networking");
            options.addArguments("--disable-features=Translate,BackForwardCache,MediaRouter");
            options.addArguments("--mute-audio");
            options.addArguments("--start-maximized");
            options.addArguments("--window-size=1920,1080");
            options.addArguments("--user-agent=" + userAgent);
            options.setExperimentalOption("excludeSwitches", Collections.singletonList("enable-automation"));

            if (additionalOptions != null) {
                for (String additionalOption : additionalOptions) {
                    // custom flags start with __ and are not passed to the driver
                    if (additionalOption.startsWith("__")) {
                        continue;
                    }
                    options.addArguments(additionalOption);
                }
            }

            options.setExperimentalOption("prefs", prefs);
            if (binaryPath != null) {
                options.setBinary(binaryPath);
            }

            if (proxy != null) {
                options.setCapability(CapabilityType.PROXY, proxy);
            } else {
                options.addArguments("--proxy-server='direct://'");
                options.addArguments("--proxy-bypass-list=*");
            }

            if (additionalOptions != null) {
                if (additionalOptions.contains(RenderingDocumentRetrieverPool.PAGE_LOAD_NORMAL)) {
                    options.setPageLoadStrategy(PageLoadStrategy.NORMAL);
                } else if (additionalOptions.contains(RenderingDocumentRetrieverPool.PAGE_LOAD_EAGER)) {
                    pageLoadStrategy = PageLoadStrategy.EAGER;
                    options.setPageLoadStrategy(PageLoadStrategy.EAGER);
                }
            }

            ClientConfig clientConfig = ClientConfig.defaultConfig().connectionTimeout(Duration.ofSeconds(15)).readTimeout(
                            Duration.ofSeconds(timeoutSeconds))   // hard cap for driver commands
                    .version(HttpClient.Version.HTTP_1_1.name());                              // avoids HTTP/2 weirdness in some stacks

            driverService = ChromeDriverService.createDefaultService();
            driver = createOwnedChromeDriver(driverService, options, clientConfig);
            driver.manage().timeouts().pageLoadTimeout(Duration.ofSeconds(timeoutSeconds));
            applyCdpStealth();
        } else if (browser == DriverManagerType.CHROMIUM) {
            if (driverVersionCode != null) {
                WebDriverManager.chromiumdriver().driverVersion(driverVersionCode).setup();
            } else {
                WebDriverManager.chromiumdriver().setup();
            }

            Map<String, Object> prefs = new HashMap<>();
            prefs.put("download.default_directory", downloadFilePath);
            prefs.put("download.prompt_for_download", false);

            ChromeOptions options = new ChromeOptions();
            options.setAcceptInsecureCerts(true);

            options.addArguments("--headless=new");
            options.addArguments("--no-default-browser-check");
            options.addArguments("--lang=en-US");
            options.addArguments("--disable-gpu");
            options.addArguments("--disable-extensions");
            options.addArguments("--disable-background-networking");
            options.addArguments("--disable-features=Translate,BackForwardCache,MediaRouter");
            options.addArguments("--mute-audio");
            options.addArguments("--start-maximized");
            options.addArguments("--window-size=1920,1080");
            options.addArguments("--user-agent=" + userAgent);
            options.setExperimentalOption("excludeSwitches", Collections.singletonList("enable-automation"));

            if (additionalOptions != null) {
                for (String additionalOption : additionalOptions) {
                    // custom flags start with __ and are not passed to the driver
                    if (additionalOption.startsWith("__")) {
                        continue;
                    }
                    options.addArguments(additionalOption);
                }
            }

            options.setExperimentalOption("prefs", prefs);
            if (binaryPath != null) {
                options.setBinary(binaryPath);
            }

            if (proxy != null) {
                options.setCapability(CapabilityType.PROXY, proxy);
            } else {
                options.addArguments("--proxy-server='direct://'");
                options.addArguments("--proxy-bypass-list=*");
            }

            if (additionalOptions != null) {
                if (additionalOptions.contains(RenderingDocumentRetrieverPool.PAGE_LOAD_NORMAL)) {
                    options.setPageLoadStrategy(PageLoadStrategy.NORMAL);
                } else if (additionalOptions.contains(RenderingDocumentRetrieverPool.PAGE_LOAD_EAGER)) {
                    pageLoadStrategy = PageLoadStrategy.EAGER;
                    options.setPageLoadStrategy(PageLoadStrategy.EAGER);
                }
            }

            ClientConfig clientConfig = ClientConfig.defaultConfig().connectionTimeout(Duration.ofSeconds(15)).readTimeout(
                            Duration.ofSeconds(timeoutSeconds))   // hard cap for driver commands
                    .version(HttpClient.Version.HTTP_1_1.name());                              // avoids HTTP/2 weirdness in some stacks

            driverService = ChromeDriverService.createDefaultService();
            driver = createOwnedChromeDriver(driverService, options, clientConfig);
            driver.manage().timeouts().pageLoadTimeout(Duration.ofSeconds(timeoutSeconds));
            applyCdpStealth();
        }
    }

    public RenderingDocumentRetriever(RemoteWebDriver driver) {
        this.driver = driver;
    }

    /**
     * Apply Chrome DevTools Protocol commands to reduce bot-detection signals.
     * <ul>
     *   <li>Hides <code>navigator.webdriver</code></li>
     *   <li>Spoofs plugins and language arrays so they look like a real browser</li>
     * </ul>
     */
    private void applyCdpStealth() {
        if (driver instanceof ChromeDriver) {
            try {
                Map<String, Object> cdpParams = new HashMap<>();
                cdpParams.put("source", String.join("\n", "Object.defineProperty(navigator, 'webdriver', {get: () => undefined});",
                        "Object.defineProperty(navigator, 'plugins', {get: () => [1, 2, 3, 4, 5]});",
                        "Object.defineProperty(navigator, 'languages', {get: () => ['en-US', 'en']});", "window.chrome = { runtime: {} };"));
                ((ChromeDriver) driver).executeCdpCommand("Page.addScriptToEvaluateOnNewDocument", cdpParams);
            } catch (Exception e) {
                LOGGER.debug("Could not apply CDP stealth commands", e);
            }
        }
    }

    /**
     * Take a screenshot and save it to the specified path.
     *
     * @return The screenshot file.
     */
    public BufferedImage getScreenshot() {
        File scrFile = driver.getScreenshotAs(OutputType.FILE);

        try {
            return ImageIO.read(scrFile);
        } catch (Exception e) {
            e.printStackTrace();
        }

        return null;
    }

    public File takeScreenshot(String targetPath) {
        File scrFile = driver.getScreenshotAs(OutputType.FILE);

        File screenshotFile = null;
        try {
            BufferedImage img = ImageIO.read(scrFile);
            String imageName = String.valueOf(System.currentTimeMillis());
            String imagePath = "screenshot-" + imageName + ".png";
            if (!targetPath.isEmpty()) {
                imagePath = targetPath + File.separator + imagePath;
            }
            screenshotFile = new File(imagePath);
            ImageIO.write(img, "png", screenshotFile);
        } catch (Exception e) {
            e.printStackTrace();
        }

        return screenshotFile;
    }

    /**
     * Go to a certain page and wait for the document to be loaded.
     *
     * @param url The url of the document
     */
    public void goTo(String url) {
        goTo(url, false);
    }

    public void goTo(String url, boolean forceReload) {
        checkUrl(url);
        boolean navigationStarted = false;
        String currentUrl = "";
        try {
            currentUrl = Optional.ofNullable(driver.getCurrentUrl()).orElse("");
        } catch (WebDriverException e) {
            if (isFatalWebDriverError(e)) {
                LOGGER.error("fatal webdriver error on getCurrentUrl", e);
                if (getNoSuchSessionExceptionCallback() != null) {
                    getNoSuchSessionExceptionCallback().accept(new NoSuchSessionException(e.getMessage(), e));
                } else {
                    markInvalidatedByCallback("fatal-current-url");
                    throw new NoSuchSessionException(e.getMessage(), e);
                }
            } else {
                // If it's not fatal, we just assume we don't know the current URL
                LOGGER.debug("Could not get current URL", e);
            }
        }

        if (cookies != null && !cookies.isEmpty()) {
            String domain = UrlHelper.getDomain(url, false, true);
            String currentDomain = UrlHelper.getDomain(currentUrl, false, true);
            if (!domain.equalsIgnoreCase(currentDomain)) { // first navigate to the domain so we can set cookies
                startNavigation();
                navigationStarted = true;
                try {
                    driver.get(url);
                } catch (NoSuchSessionException e) {
                    LOGGER.error("problem getting session", e);
                    if (getNoSuchSessionExceptionCallback() != null) {
                        getNoSuchSessionExceptionCallback().accept(e);
                    } else {
                        throw e;
                    }
                } catch (WebDriverException e) {
                    if (isFatalWebDriverError(e)) {
                        LOGGER.error("fatal webdriver error on driver.get (pre-cookie nav)", e);
                        if (getNoSuchSessionExceptionCallback() != null) {
                            getNoSuchSessionExceptionCallback().accept(new NoSuchSessionException(e.getMessage(), e));
                        } else {
                            markInvalidatedByCallback("fatal-nav-precookie");
                            throw new NoSuchSessionException(e.getMessage(), e);
                        }
                    } else {
                        throw e;
                    }
                }
            }
            for (Map.Entry<String, String> entry : cookies.entrySet()) {
                try {
                    driver.manage().addCookie(new Cookie(entry.getKey(), entry.getValue(), domain, "/", null, false, false));
                } catch (Exception e) {
                    LOGGER.error("Could not set cookie", e);
                }
            }
        }

        if (forceReload || !currentUrl.equals(url)) {
            if (!navigationStarted) {
                startNavigation();
            }
            try {
                driver.get(url);
            } catch (NoSuchSessionException e) {
                LOGGER.error("problem getting session", e);
                if (getNoSuchSessionExceptionCallback() != null) {
                    getNoSuchSessionExceptionCallback().accept(e);
                } else {
                    throw e;
                }
            } catch (WebDriverException e) {
                if (isFatalWebDriverError(e)) {
                    LOGGER.error("fatal webdriver error on driver.get", e);
                    if (getNoSuchSessionExceptionCallback() != null) {
                        getNoSuchSessionExceptionCallback().accept(new NoSuchSessionException(e.getMessage(), e));
                    } else {
                        markInvalidatedByCallback("fatal-nav");
                        throw new NoSuchSessionException(e.getMessage(), e);
                    }
                } else {
                    throw e;
                }
            }
        }

        // check whether a pattern matches and we have elements to wait for
        Set<String> selectors = new HashSet<>();
        for (Map.Entry<Pattern, Set<String>> entry : getWaitForElementsMap().entrySet()) {
            if (entry.getKey().matcher(url).find()) {
                selectors.addAll(entry.getValue());
                break;
            }
        }

        try {
            if (!selectors.isEmpty()) {
                new WebDriverWait(driver, Duration.ofSeconds(getTimeoutSeconds())).until(webDriver -> {
                    for (String cssSelector : selectors) {
                        if (webDriver.findElements(By.cssSelector(cssSelector)).isEmpty()) {
                            return false;
                        }
                    }
                    return true;
                });
            } else {
                if (pageLoadStrategy == PageLoadStrategy.NORMAL) {
                    // in normal mode, driver.get waits for full load, so this is just a fallback
                    new WebDriverWait(driver, Duration.ofSeconds(getTimeoutSeconds())).until(
                            webDriver -> ((JavascriptExecutor) webDriver).executeScript("return document.readyState").equals("complete"));
                } else if (pageLoadStrategy == PageLoadStrategy.EAGER) {
                    // in eager mode, wait for body presence
                    //                    new WebDriverWait(driver, Duration.ofSeconds(getTimeoutSeconds())).until(webDriver -> ((JavascriptExecutor) webDriver).executeScript(
                    //                            "return document.readyState").toString().matches("interactive|complete"));
                    new WebDriverWait(driver, Duration.ofSeconds(getTimeoutSeconds())).until(ExpectedConditions.presenceOfElementLocated(By.tagName("body")));
                }
            }
        } catch (NoSuchSessionException e) {
            LOGGER.error("problem getting session while waiting", e);
            if (getNoSuchSessionExceptionCallback() != null) {
                getNoSuchSessionExceptionCallback().accept(e);
            } else {
                throw e;
            }
        } catch (WebDriverException e) {
            if (isFatalWebDriverError(e)) {
                LOGGER.error("fatal webdriver error while waiting", e);
                if (getNoSuchSessionExceptionCallback() != null) {
                    getNoSuchSessionExceptionCallback().accept(new NoSuchSessionException(e.getMessage(), e));
                } else {
                    markInvalidatedByCallback("fatal-wait-elements");
                    throw new NoSuchSessionException(e.getMessage(), e);
                }
            } else {
                if (getWaitExceptionCallback() != null) {
                    getWaitExceptionCallback().accept(new WaitException(url, e, CollectionHelper.joinReadable(selectors)));
                }
                LOGGER.error("problem with waiting", e);
                abortIfRequired(url, e);
            }
        } catch (Exception e) {
            if (getWaitExceptionCallback() != null) {
                getWaitExceptionCallback().accept(new WaitException(url, e, CollectionHelper.joinReadable(selectors)));
            }
            LOGGER.error("problem with waiting", e);
            abortIfRequired(url, e);
        }

        verifyNavigation();
    }

    /**
     * Throw to abort instead of continuing to a potentially unstable state, unless configured to fall back to the page
     * as rendered so far. An unresponsive driver always aborts, reading the page would hang as well.
     */
    private void abortIfRequired(String url, Exception e) {
        if (isAbortOnWaitFailure() || isDriverUnresponsive(e)) {
            throw new RuntimeException("Wait failed, aborting navigation to " + url, e);
        }
        LOGGER.warn("Wait failed for {}, falling back to the page as rendered so far", url);
    }

    /**
     * Go to a certain page and wait until a condition is fulfilled (up to x seconds).
     *
     * @param url       The url of the document
     * @param condition The condition to check
     */
    public void goTo(String url, ExpectedCondition<Boolean> condition) {
        goTo(url, condition, getTimeoutSeconds());
    }

    /**
     * Go to a certain page and wait until a condition is fulfilled.
     *
     * @param url              The url of the document
     * @param condition        The condition to check
     * @param timeoutInSeconds The maximum time to wait in seconds
     */
    public void goTo(String url, ExpectedCondition<Boolean> condition, Integer timeoutInSeconds) {
        goTo(url, condition, timeoutInSeconds, false);
    }

    public void goTo(String url, ExpectedCondition<Boolean> condition, Integer timeoutInSeconds, boolean forceReload) {
        checkUrl(url);
        try {
            if (forceReload || !driver.getCurrentUrl().equals(url)) {
                if (!forceReload) {
                    LOGGER.info(driver.getCurrentUrl() + " x " + url);
                }
                startNavigation();
                driver.get(url);
            }
        } catch (NoSuchSessionException e) {
            LOGGER.error("problem getting session", e);
            if (getNoSuchSessionExceptionCallback() != null) {
                getNoSuchSessionExceptionCallback().accept(e);
            } else {
                throw e;
            }
        } catch (WebDriverException e) {
            if (isFatalWebDriverError(e)) {
                LOGGER.error("fatal webdriver error during navigation in conditional goTo", e);
                if (getNoSuchSessionExceptionCallback() != null) {
                    getNoSuchSessionExceptionCallback().accept(new NoSuchSessionException(e.getMessage(), e));
                } else {
                    markInvalidatedByCallback("fatal-nav-conditional");
                    throw new NoSuchSessionException(e.getMessage(), e);
                }
            } else {
                throw e;
            }
        }
        try {
            new WebDriverWait(driver, Duration.ofSeconds(timeoutInSeconds)).until(condition);
        } catch (NoSuchSessionException e) {
            LOGGER.error("problem getting session while waiting for condition", e);
            if (getNoSuchSessionExceptionCallback() != null) {
                getNoSuchSessionExceptionCallback().accept(e);
            } else {
                throw e;
            }
        } catch (WebDriverException e) {
            if (isFatalWebDriverError(e)) {
                LOGGER.error("fatal webdriver error while waiting for condition", e);
                if (getNoSuchSessionExceptionCallback() != null) {
                    getNoSuchSessionExceptionCallback().accept(new NoSuchSessionException(e.getMessage(), e));
                } else {
                    markInvalidatedByCallback("fatal-wait-condition");
                    throw new NoSuchSessionException(e.getMessage(), e);
                }
            } else {
                LOGGER.error("problem with waiting for condition", e);
                if (getWaitExceptionCallback() != null) {
                    getWaitExceptionCallback().accept(new WaitException(url, e, null));
                }
                // Throw exception to abort instead of continuing to potentially unstable state
                throw new RuntimeException("Wait for condition failed, aborting navigation to " + url, e);
            }
        } catch (Exception e) {
            LOGGER.error("problem with waiting for condition", e);
            if (getWaitExceptionCallback() != null) {
                getWaitExceptionCallback().accept(new WaitException(url, e, null));
            }
            // Throw exception to abort instead of continuing to potentially unstable state
            throw new RuntimeException("Wait for condition failed, aborting navigation to " + url, e);
        }

        verifyNavigation();
    }

    /**
     * Execute a JavaScript command
     *
     * @param cmd The statement(s) to execute
     * @return The result of the script execution (<code>WebElement</code>, <code>Number</code>,...) if the statement returns something, <code>null</code> otherwise
     */
    public Object executeScript(String cmd) {
        try {
            return driver.executeScript(cmd);
        } catch (Exception e) {
            e.printStackTrace();
        }
        return null;
    }

    /**
     * Go to certain page and retrieve the document
     *
     * @param url The url of the document
     * @return The document
     */
    public Document get(String url) {
        return get(url, null);
    }

    /**
     * Go to a certain page, wait until a condition is fulfilled and retrieve the document
     *
     * @param url       The url of the document
     * @param condition The condition to check
     * @return The document
     */
    public Document get(String url, ExpectedCondition<Boolean> condition) {
        if (condition != null) {
            goTo(url, condition);
        } else {
            goTo(url);
        }

        return getCurrentWebDocument();
    }

    public Document getCurrentWebDocument() {
        Document document = null;
        String pageSource = driver.getPageSource();
        if (pageSource == null) {
            return document;
        }
        try {
            document = ParserFactory.createHtmlParser().parse(pageSource);
            document.setDocumentURI(driver.getCurrentUrl());
        } catch (Exception e) {
            e.printStackTrace();
        }

        // checked after reading the page: whatever the page did until then is covered, e.g. navigating somewhere after it loaded
        String refusal = findRefusal();
        if (refusal != null) {
            LOGGER.warn("Not using the page {}: {}", document != null ? document.getDocumentURI() : null, refusal);
            return null;
        }

        return document;
    }

    /**
     * Turn on the Chrome performance log (network events only) in the given options, which
     * {@link #setRemoteAddressFilter(Predicate)} needs to see the addresses the browser connected to.
     *
     * @param options The options of the driver to be created.
     */
    public static void enableRemoteAddressLog(ChromeOptions options) {
        LoggingPreferences loggingPreferences = new LoggingPreferences();
        loggingPreferences.enable(LogType.PERFORMANCE, Level.ALL);
        options.setCapability(ChromeOptions.LOGGING_PREFS, loggingPreferences);
        Map<String, Object> perfLoggingPrefs = new HashMap<>();
        perfLoggingPrefs.put("enableNetwork", true);
        perfLoggingPrefs.put("enablePage", false);
        options.setExperimentalOption("perfLoggingPrefs", perfLoggingPrefs);
    }

    /** Thrown when the browser is told to open a refused URL, or a navigation ended on a refused URL or address. */
    public static class NavigationBlockedException extends RuntimeException {
        public NavigationBlockedException(String message) {
            super(message);
        }
    }

    private void checkUrl(String url) {
        if (urlFilter != null && !urlFilter.test(url)) {
            throw new NavigationBlockedException("Not opening " + url + ", the URL is refused");
        }
    }

    /** Called right before the browser navigates: what the previous page contacted does not concern the next one. */
    private void startNavigation() {
        if (remoteAddressFilter == null) {
            return;
        }
        try {
            driver.manage().logs().get(LogType.PERFORMANCE);
        } catch (NoSuchSessionException e) {
            throw e;
        } catch (Exception e) {
            // the entries stay in the log and are checked with the next page, which can only refuse it
            LOGGER.debug("Could not clear the performance log", e);
        }
        refusedRemoteAddress = null;
    }

    /** Throw if the current page may not be used, see {@link #findRefusal()}. */
    private void verifyNavigation() {
        String refusal = findRefusal();
        if (refusal != null) {
            throw new NavigationBlockedException(refusal);
        }
    }

    /**
     * @return Why the current page may not be used: it is on a refused URL, or a refused address was contacted since the
     *         last navigation; {@code null} if it may be used.
     */
    private String findRefusal() {
        if (urlFilter != null) {
            String currentUrl = driver.getCurrentUrl();
            // the blank page and Chrome's error page for a page that could not be loaded have no content to protect
            if (currentUrl != null && !currentUrl.startsWith("about:") && !currentUrl.startsWith("chrome-error:") && !urlFilter.test(currentUrl)) {
                return "the browser ended up on the refused URL " + currentUrl;
            }
        }
        if (remoteAddressFilter != null) {
            collectRemoteAddresses();
            if (refusedRemoteAddress != null) {
                return "the browser contacted the refused address " + refusedRemoteAddress;
            }
        }
        return null;
    }

    /** Check the addresses in the performance log entries written since the last call. */
    private void collectRemoteAddresses() {
        List<LogEntry> entries;
        try {
            entries = driver.manage().logs().get(LogType.PERFORMANCE).getAll();
        } catch (NoSuchSessionException e) {
            throw e;
        } catch (Exception e) {
            // without the log nothing can be verified, so nothing is used
            LOGGER.error("Could not read the performance log, was it turned on with enableRemoteAddressLog?", e);
            refusedRemoteAddress = "unknown (performance log not readable)";
            return;
        }
        for (LogEntry entry : entries) {
            if (refusedRemoteAddress != null) {
                return;
            }
            for (String address : getRemoteAddresses(entry.getMessage())) {
                if (!isAllowedRemoteAddress(address)) {
                    refusedRemoteAddress = address;
                    break;
                }
            }
        }
    }

    /**
     * @return The addresses the browser connected to according to one performance log message: the one of a response,
     *         or of the response that redirected a request.
     */
    static List<String> getRemoteAddresses(String message) {
        List<String> addresses = new ArrayList<>();
        if (message == null || !message.contains("\"remoteIPAddress\"")) {
            return addresses;
        }
        JsonObject json = JsonObject.tryParse(message);
        if (json == null) {
            return addresses;
        }
        String method = json.tryQueryString("message/method");
        String address = null;
        if ("Network.responseReceived".equals(method)) {
            address = json.tryQueryString("message/params/response/remoteIPAddress");
        } else if ("Network.requestWillBeSent".equals(method)) {
            address = json.tryQueryString("message/params/redirectResponse/remoteIPAddress");
        }
        if (address != null) {
            addresses.add(address);
        }
        return addresses;
    }

    boolean isAllowedRemoteAddress(String address) {
        if (address.isEmpty()) {
            // no connection of its own, e.g. a response served by a service worker or a data: URL
            return true;
        }
        String literal = address.startsWith("[") && address.endsWith("]") ? address.substring(1, address.length() - 1) : address;
        // only parse IP literals, InetAddress would look up anything else in DNS
        if (!literal.matches("[0-9a-fA-F.:]+") || !(literal.contains(".") || literal.contains(":"))) {
            return false;
        }
        try {
            return remoteAddressFilter.test(InetAddress.getByName(literal));
        } catch (UnknownHostException e) {
            return false;
        }
    }

    public Predicate<String> getUrlFilter() {
        return urlFilter;
    }

    /** See {@link #urlFilter}. */
    public void setUrlFilter(Predicate<String> urlFilter) {
        this.urlFilter = urlFilter;
    }

    public Predicate<InetAddress> getRemoteAddressFilter() {
        return remoteAddressFilter;
    }

    /** See {@link #remoteAddressFilter}. */
    public void setRemoteAddressFilter(Predicate<InetAddress> remoteAddressFilter) {
        this.remoteAddressFilter = remoteAddressFilter;
    }

    @Override
    public Document getWebDocument(String url) {
        Document document = null;

        if (driver != null) {
            // react file fileTypeConsumer?
            boolean consumerFound = reactToFileTypeConsumer(url, getFileTypeConsumers());

            if (!consumerFound) {
                // XXX
                // document.setDocumentURI(cleanUrl);
                // document.setUserData(HTTP_RESULT_KEY, httpResult, null);
                try {
                    this.goTo(url);
                    document = getCurrentWebDocument();
                    recordNavigationOutcome(null);
                } catch (NoSuchSessionException e) {
                    throw e; // Rethrow to let the pool handle it
                } catch (NavigationBlockedException e) {
                    // the driver did its job, the page is just not wanted
                    LOGGER.warn("Not retrieving {}: {}", url, e.getMessage());
                    recordNavigationOutcome(null);
                } catch (Exception e) {
                    LOGGER.error("problem opening page " + url, e);
                    recordNavigationOutcome(e);
                }
                if (document == null && getErrorCallback() != null) {
                    getErrorCallback().accept(new DocumentRetrievalTrial(url, null));
                }
                try {
                    callRetrieverCallback(document);
                } catch (Exception e) {
                    LOGGER.error("problem with retriever callback", e);
                }
            }
        }

        return document;
    }

    @Override
    public void getWebDocuments(Collection<String> urls, Consumer<Document> callback, ProgressMonitor progressMonitor) {
        for (String url : urls) {
            getRequestThrottle().hold();
            // react file fileTypeConsumer?
            boolean consumerFound = reactToFileTypeConsumer(url, getFileTypeConsumers());

            if (!consumerFound) {
                if (getRetrieverCallbacks().isEmpty()) {
                    addRetrieverCallback(callback);
                }
                getWebDocument(url);
            }

            if (progressMonitor != null) {
                progressMonitor.incrementAndPrintProgress();
            }
        }
    }

    @Override
    public Set<Document> getWebDocuments(Collection<String> urls) {
        Set<Document> documents = new HashSet<>();

        for (String url : urls) {
            getRequestThrottle().hold();
            Document document = getWebDocument(url);
            documents.add(document);
        }

        return documents;
    }

    /**
     * Find a DOM node.
     *
     * @param selector The CSS selector
     * @return The queried node
     */
    public WebElement find(String selector) {
        return find(null, selector);
    }

    /**
     * Find a DOM node.
     *
     * @param preselector The CSS selector of the context to search
     * @param selector    The CSS selector
     * @return The queried node
     */
    public WebElement find(String preselector, String selector) {
        WebElement parent = driver.findElement(By.cssSelector(preselector != null ? preselector : "html"));
        return parent.findElement(By.cssSelector(selector));
    }

    /**
     * Find all DOM nodes matching the given selector.
     *
     * @param selector The CSS selector
     * @return List of queried nodes
     */
    public List<WebElement> findAll(String selector) {
        return findAll(null, selector);
    }

    /**
     * Find all DOM nodes matching the given selector in a specific context.
     *
     * @param preSelector The CSS selector of the context to search.
     * @param selector    The CSS selector.
     * @return List of queried nodes.
     */
    public List<WebElement> findAll(String preSelector, String selector) {
        List<WebElement> pres = driver.findElements(By.cssSelector(preSelector != null ? preSelector : "html"));
        List<WebElement> result = new ArrayList<>();
        for (WebElement el : pres) {
            result.addAll(el.findElements(By.cssSelector(selector)));
        }
        return result;
    }

    /**
     * Close the webdriver.
     */
    @Override
    public void close() {
        closeAndQuit();
    }

    public boolean closeAndQuit() {
        boolean ok = true;
        try {
            if (driver != null) {
                try {
                    closeDriverWindow();
                } catch (Throwable t) {
                    LOGGER.debug("Could not close driver window", t);
                }
                driver.quit();
            }
        } catch (Throwable t) {
            LOGGER.warn("Could not quit driver", t);
            ok = false;
        } finally {
            driver = null;
            try {
                stopDriverService();
            } catch (Throwable t) {
                LOGGER.warn("Could not stop driver service", t);
                ok = false;
            }
            Runnable closeListener = onClose;
            if (closeListener != null) {
                closeListener.run();
            }
        }

        return ok;
    }

    void setOnClose(Runnable onClose) {
        this.onClose = onClose;
    }

    /** Close the window this session drives, before {@code quit()}. Overridden where the session doesn't own the browser. */
    protected void closeDriverWindow() {
        driver.close();
    }

    /**
     * Count page requests in a row whose driver command was never answered, and invalidate the retriever once
     * {@link #setMaxConsecutiveDriverTimeouts(int) the limit} is reached. Any other outcome, success or a failure the
     * driver did answer, proves the session still responds and resets the count.
     * <p>
     * Only the Selenium client giving up counts. One such failure can be a slow page: the driver's page-load timeout
     * and the client's read timeout are both {@code timeoutSeconds}, so the client often gives up first. Several in a
     * row, on different URLs, mean the session is wedged, and recycling it hands the same dead tab out forever.
     *
     * @param failure what {@link #getWebDocument(String)} caught, or {@code null} on success
     */
    void recordNavigationOutcome(Throwable failure) {
        if (!isDriverUnresponsive(failure)) {
            consecutiveDriverTimeouts = 0;
            return;
        }
        consecutiveDriverTimeouts++;
        if (maxConsecutiveDriverTimeouts > 0 && consecutiveDriverTimeouts >= maxConsecutiveDriverTimeouts) {
            LOGGER.warn("Driver left {} page requests in a row unanswered, marking it for replacement", consecutiveDriverTimeouts);
            markInvalidatedByCallback(INVALIDATION_CAUSE_CONSECUTIVE_DRIVER_TIMEOUTS);
        }
    }

    /**
     * Whether the Selenium client gave up waiting for the driver's answer: its HTTP client throws a
     * {@link java.util.concurrent.TimeoutException}, which reaches us wrapped (in a Selenium {@link TimeoutException},
     * and by {@link #goTo(String)}'s wait block in a {@link RuntimeException}). A {@code WebDriverWait} that runs out
     * does not carry one.
     */
    static boolean isDriverUnresponsive(Throwable t) {
        for (int depth = 0; t != null && depth < 10; depth++) {
            if (t instanceof java.util.concurrent.TimeoutException) {
                return true;
            }
            t = t.getCause();
        }
        return false;
    }

    public int getMaxConsecutiveDriverTimeouts() {
        return maxConsecutiveDriverTimeouts;
    }

    public void setMaxConsecutiveDriverTimeouts(int maxConsecutiveDriverTimeouts) {
        this.maxConsecutiveDriverTimeouts = maxConsecutiveDriverTimeouts;
    }

    /**
     * Create a {@link ChromeDriver} on a service whose chromedriver port stays registered as owned for as long as
     * the process can exist. Ownership must be claimed BEFORE the driver starts (a slow session-create can outlive
     * the reaper's minimum age), and it must be given back when construction fails: Selenium stops the service on a
     * failed session-create, but without the unregister the port would stay owned forever and shield a future
     * leaked chromedriver on the same port from the reaper.
     */
    protected static ChromeDriver createOwnedChromeDriver(ChromeDriverService service, ChromeOptions options, ClientConfig clientConfig) {
        ChromedriverProcessRegistry.register(service);
        try {
            return new ChromeDriver(service, options, clientConfig);
        } catch (Throwable t) {
            try {
                if (service.isRunning()) {
                    service.stop();
                }
            } catch (Throwable stopProblem) {
                LOGGER.warn("Could not stop driver service after failed driver construction", stopProblem);
            }
            // Unregister only after the stop attempt so the reaper cannot race in mid-teardown.
            ChromedriverProcessRegistry.unregister(service);
            throw t;
        }
    }

    /**
     * Stop the ChromeDriverService (chromedriver OS process) if it is still running.
     * This prevents orphaned chromedriver processes when driver.quit() fails or times out.
     */
    protected void stopDriverService() {
        ChromeDriverService service = driverService;
        if (service != null) {
            try {
                if (service.isRunning()) {
                    service.stop();
                }
            } finally {
                // Give up ownership: if the chromedriver process survives the stop, it IS a leak and the
                // pool's reaper should be free to kill it.
                ChromedriverProcessRegistry.unregister(service);
                driverService = null;
            }
        }
    }

    public RemoteWebDriver getDriver() {
        return driver;
    }

    /**
     * Load {@code about:blank}, so a browser waiting in a pool runs none of the last page's scripts.
     *
     * @return {@code false} if the browser did not load it; a retriever without a driver has nothing to blank.
     */
    public boolean blank() {
        if (driver == null) {
            return true;
        }
        if (deleteDriverCookiesBeforeUse) {
            // now, while the last page is loaded: the borrower's deleteAllCookies() only reaches the loaded page's
            // cookies, and about:blank has none
            try {
                driver.manage().deleteAllCookies();
            } catch (Exception e) {
                LOGGER.debug("Could not delete cookies on current page", e);
            }
        }
        try {
            driver.get("about:blank");
            return true;
        } catch (Exception e) {
            LOGGER.debug("Could not load about:blank", e);
            return false;
        }
    }

    @Override
    public void deleteAllCookies() {
        super.deleteAllCookies();
        if (deleteDriverCookiesBeforeUse) {
            try {
                try {
                    driver.manage().deleteAllCookies();
                } catch (Exception e) {
                    LOGGER.debug("Could not delete cookies on current page", e);
                }
            } catch (NoSuchSessionException e) {
                LOGGER.error("problem getting session", e);
                if (getNoSuchSessionExceptionCallback() != null) {
                    getNoSuchSessionExceptionCallback().accept(e);
                } else {
                    throw e;
                }
            } catch (WebDriverException e) {
                if (isFatalWebDriverError(e)) {
                    LOGGER.error("fatal webdriver error while deleting cookies", e);
                    if (getNoSuchSessionExceptionCallback() != null) {
                        getNoSuchSessionExceptionCallback().accept(new NoSuchSessionException(e.getMessage(), e));
                    } else {
                        markInvalidatedByCallback("fatal-delete-cookies");
                        throw new NoSuchSessionException(e.getMessage(), e);
                    }
                } else {
                    LOGGER.error("problem with deleting cookies", e);
                }
            }
        }
    }

    @Override
    public int requestsLeft() {
        return Integer.MAX_VALUE;
    }

    //    @Override
    //    public void setTimeoutSeconds(int timeoutSeconds) {
    //        super.setTimeoutSeconds(timeoutSeconds);
    //
    //        // When using retriever pools, CascadingDocumentRetriever.configure(...) calls setTimeoutSeconds
    //        // after the WebDriver was already created. Selenium timeouts must be updated explicitly,
    //        // otherwise the driver keeps its defaults (often 300s pageLoad timeout).
    //        if (driver != null) {
    //            try {
    //                driver.manage().timeouts().pageLoadTimeout(Duration.ofSeconds(timeoutSeconds));
    //                // keep script timeout in sync (used by executeScript / waits)
    //                driver.manage().timeouts().scriptTimeout(Duration.ofSeconds(timeoutSeconds));
    //            } catch (Exception e) {
    //                // Don't fail retrieval if timeout cannot be applied (e.g. already-closed session).
    //                LOGGER.debug("Could not apply Selenium timeouts ({}s) to driver.", timeoutSeconds, e);
    //            }
    //        }
    //    }

    public void setDriver(RemoteWebDriver driver) {
        this.driver = driver;
    }

    public Consumer<NoSuchSessionException> getNoSuchSessionExceptionCallback() {
        return noSuchSessionExceptionCallback;
    }

    public void setNoSuchSessionExceptionCallback(Consumer<NoSuchSessionException> noSuchSessionExceptionCallback) {
        this.noSuchSessionExceptionCallback = noSuchSessionExceptionCallback;
    }

    public boolean isInvalidatedByCallback() {
        return invalidatedByCallback;
    }

    /**
     * Wait on the live driver for an auto-solving bot-management challenge page (e.g. Akamai Bot
     * Manager interstitial) to resolve. Such pages contain a sensor script that POSTs a challenge
     * token and then calls <code>location.reload(true)</code> once the challenge passes. Giving
     * the browser a few extra seconds usually yields the real page without having to escalate to
     * a cloud retriever.
     * <p>
     * This method blocks up to <code>maxWaitSeconds</code> and polls the current page source for
     * the absence of any of the supplied challenge markers. It does not throw on timeout — the
     * caller is expected to re-fetch the current document and re-evaluate it afterwards.
     *
     * @param challengeMarkers Substrings whose presence in the page source indicates the challenge
     *                         is still showing.
     * @param maxWaitSeconds   Maximum time to wait in seconds.
     * @return <code>true</code> if the challenge markers disappeared within the time budget,
     * <code>false</code> otherwise (including when the driver is unusable).
     */
    public boolean awaitChallengeResolution(List<String> challengeMarkers, int maxWaitSeconds) {
        if (driver == null || challengeMarkers == null || challengeMarkers.isEmpty()) {
            return false;
        }
        long deadline = System.currentTimeMillis() + maxWaitSeconds * 1000L;
        while (System.currentTimeMillis() < deadline) {
            try {
                String source = driver.getPageSource();
                if (source == null || !ws.palladian.helper.nlp.StringHelper.containsAny(source, challengeMarkers)) {
                    // challenge markers gone — wait one more short beat for the post-reload
                    // document to finish settling (readyState=complete)
                    try {
                        new WebDriverWait(driver, Duration.ofSeconds(Math.min(5, maxWaitSeconds))).until(
                                webDriver -> "complete".equals(((JavascriptExecutor) webDriver).executeScript("return document.readyState")));
                    } catch (Exception ignore) {
                        // best effort
                    }
                    return true;
                }
            } catch (NoSuchSessionException e) {
                LOGGER.warn("Session lost while waiting for challenge resolution", e);
                return false;
            } catch (WebDriverException e) {
                if (isFatalWebDriverError(e)) {
                    LOGGER.warn("Fatal webdriver error while waiting for challenge resolution", e);
                    markInvalidatedByCallback("fatal-challenge-wait");
                    return false;
                }
                // transient — keep polling
            } catch (Exception e) {
                LOGGER.debug("Error polling page source during challenge wait", e);
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    public void markInvalidatedByCallback() {
        markInvalidatedByCallback(INVALIDATION_CAUSE_UNSPECIFIED);
    }

    /**
     * Mark this retriever as unusable so the pool replaces it instead of recycling it.
     *
     * @param cause short, low-cardinality label naming the defect (e.g. {@code render-watchdog-timeout}); it is
     *              aggregated into the pool's stats line. The FIRST cause of a borrow wins — later marks are
     *              consequences of it, and the first one is the one worth fixing.
     */
    public void markInvalidatedByCallback(String cause) {
        if (!invalidatedByCallback) {
            this.invalidationCause = cause == null ? INVALIDATION_CAUSE_UNSPECIFIED : cause;
        }
        this.invalidatedByCallback = true;
    }

    /** @return the label passed to {@link #markInvalidatedByCallback(String)}, or {@code null} if still valid. */
    public String getInvalidationCause() {
        return invalidationCause;
    }

    public void clearInvalidation() {
        this.invalidatedByCallback = false;
        this.invalidationCause = null;
    }

    /**
     * Detects fatal WebDriver errors that indicate the session/tab is no longer usable and should be replaced.
     */
    static boolean isFatalWebDriverError(Throwable t) {
        if (!(t instanceof WebDriverException)) {
            return false;
        }
        // UnreachableBrowserException means the driver lost the browser entirely — the session can never come back,
        // so the retriever must be REPLACED, not recycled. Matched by name so this compiles against Selenium
        // versions that have deprecated/moved the class.
        if ("UnreachableBrowserException".equals(t.getClass().getSimpleName())) {
            return true;
        }
        String m = String.valueOf(t.getMessage()).toLowerCase(Locale.ROOT);
        return m.contains("tab crashed") || m.contains("chrome not reachable") || m.contains("disconnected") || m.contains("received shutdown signal") || m.contains(
                "target window already closed") || m.contains("target closed") || m.contains("invalid session id") || m.contains("loader has changed while resolving nodes")
                || m.contains("timed out receiving message from renderer") || m.contains("may have died") || m.contains("error communicating with the remote browser");
    }

    public static void main(String... args) throws HttpException {
        StopWatch stopWatch = new StopWatch();
        RenderingDocumentRetriever r = new RenderingDocumentRetriever(DriverManagerType.CHROME);
        // DocumentRetriever r = new DocumentRetriever();
        // HttpResult httpResult = HttpRetrieverFactory.getHttpRetriever().httpGet("https://www.patagonia.com/");
        // System.out.println(httpResult);
        // r.goTo("https://www.patagonia.com/", true);
        // Document webDocument = r.getCurrentWebDocument();
        // Document webDocument = r.getWebDocument("https://www.patagonia.com/");
        Document webDocument = r.getWebDocument("https://www.kraftrecipes.com/");
        // Document webDocument = r.getWebDocument("https://www.whatismyip.com/");
        System.out.println(r.driver.executeScript("return navigator.userAgent"));
        // Document webDocument = r.getWebDocument("https://genius.com/");
        r.takeScreenshot("");
        System.out.println(HtmlHelper.getInnerXml(webDocument));
        System.out.println(webDocument.getDocumentURI());
        System.out.println(r.driver.getTitle());
        // r.close();
        System.out.println(stopWatch.getElapsedTimeStringAndIncrement());
        r.close();
        // Document webDocument = r.getWebDocument("https://www.sitesearch360.com");
        // ((RenderingDocumentRetriever) r).takeScreenshot("");
        // System.out.println(HtmlHelper.getInnerXml(webDocument));
        // r.goTo("http://www.wikiwand.com/en/Fashion");
        //// r.goTo("https://www.sitesearch360.com");
        // WebElement contentBlock = r.find("#fullContent");
        // System.out.println(contentBlock.getText());
    }

    public boolean isDeleteDriverCookiesBeforeUse() {
        return deleteDriverCookiesBeforeUse;
    }

    public void setDeleteDriverCookiesBeforeUse(boolean deleteDriverCookiesBeforeUse) {
        this.deleteDriverCookiesBeforeUse = deleteDriverCookiesBeforeUse;
    }

    public PageLoadStrategy getPageLoadStrategy() {
        return pageLoadStrategy;
    }

    public void setPageLoadStrategy(PageLoadStrategy pageLoadStrategy) {
        this.pageLoadStrategy = pageLoadStrategy;
    }

    /**
     * Removes cookie banners, layovers and ad-blocker warnings from the current page.
     * Useful before taking screenshots.
     */
    public void removeCookieAndAddOverlays() {
        if (driver != null) {
            CookieAndAdCleanup.cleanup(driver);
        }
    }
}
