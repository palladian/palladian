package ws.palladian.retrieval;

import org.apache.commons.lang3.tuple.Pair;
import org.openqa.selenium.NoSuchSessionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Document;
import ws.palladian.helper.StopWatch;
import ws.palladian.helper.UrlHelper;
import ws.palladian.helper.collection.CollectionHelper;
import ws.palladian.helper.html.HtmlHelper;
import ws.palladian.helper.nlp.StringHelper;
import ws.palladian.persistence.json.JsonArray;
import ws.palladian.persistence.json.JsonObject;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiPredicate;
import java.util.function.Consumer;

/**
 * Retrieve a document using different document retrievers.
 *
 * @author David Urbansky
 */
public class CascadingDocumentRetriever extends JsEnabledDocumentRetriever {
    private static final Logger LOGGER = LoggerFactory.getLogger(CascadingDocumentRetriever.class);

    private final ExecutorService trackerLogExecutor;

    /**
     * If this text is found, we try to resolve a captcha.
     */
    private List<String> badDocumentIndicatorTexts;
    private List<String> goodDocumentIndicatorTexts;

    /**
     * Optional structural acceptance check, consulted for every stage result in addition to the
     * good/bad indicator texts. Receives the originally REQUESTED url and the fetched document;
     * returning {@code false} rejects the document and makes the cascade escalate to the next
     * stage. {@code null} (the default) keeps the current behavior.
     *
     * <p>Motivation: a page can be textually unsuspicious yet wrong for the request. E.g. some
     * shops 301-redirect deep product URLs to their home page for datacenter IPs — the home page
     * is a valid, &gt;500-char page matching no bad indicator, so the cascade would accept it at
     * the first (cheap, datacenter) stage and never escalate to the cloud retrievers whose
     * residential IPs would fetch the real page. A validator comparing the requested url with
     * {@code document.getDocumentURI()} catches exactly that.</p>
     */
    private BiPredicate<String, Document> documentValidator;

    /**
     * Tracker/skip key of the stealth-rendering stage. Keyed by ROLE, deliberately <em>not</em> by
     * {@code cloakBrowserPool.getClass().getName()}: the stage accepts any
     * {@link RenderingDocumentRetrieverPool}, so a caller passing the parent type (rather than a
     * {@code CloakBrowser…} subclass) produced a key byte-identical to the regular rendering stage's.
     * Both stages then silently share one counter row <em>and</em> one {@link #shouldMakeRequest}
     * skip state: a {@link #pauseFailingRetriever} throttle meant for the Chrome pool would also
     * skip the stealth pool, and since a skip resets the consecutive-failure run WITHOUT a success
     * it would blind any dead-tier watchdog reading these counters.
     */
    public static final String CLOAK_POOL_TRACKER_KEY = "cloak-rendering-pool";

    /**
     * Optional human-readable name of this cascade, printed in the periodic tracker-status log.
     * Without it every cascade logs an identical header and the only way to tell which instance a
     * report belongs to is to reverse-engineer its retriever key set. May be {@code null}.
     */
    private volatile String name;

    /**
     * Keep track of failing requests.
     */
    private final Map<String, Integer[]> failingThresholdAndNumberOfRequestsToSkip = new ConcurrentHashMap<>();
    // web document retriever -> its request counts
    private final Map<String, RequestStats> requestTracker = new ConcurrentHashMap<>();

    /**
     * The request counts of one retriever stage, updated from every crawling thread.
     * <p>
     * The consecutive failure run and the requests skipped in the current pause drive {@link #pauseFailingRetriever}: a success resets the run, the end of a
     * pause resets both. The totals count everything since the cascade was created.
     */
    public static final class RequestStats {
        private final AtomicInteger consecutiveFailed = new AtomicInteger();
        private final AtomicInteger pauseSkipped = new AtomicInteger();

        private final AtomicInteger requests = new AtomicInteger();
        private final AtomicInteger successful = new AtomicInteger();
        private final AtomicInteger failed = new AtomicInteger();
        private final AtomicInteger skipped = new AtomicInteger();
        /** rendering stages: no driver came free within the poll timeout */
        private final AtomicInteger pollTimeouts = new AtomicInteger();
        /** rendering stages: the driver's session was gone, the request is retried once with another driver */
        private final AtomicInteger brokenSessions = new AtomicInteger();

        void recordSuccess() {
            requests.incrementAndGet();
            successful.incrementAndGet();
            consecutiveFailed.set(0);
        }

        void recordFailure() {
            recordFailureWithoutRun();
            consecutiveFailed.incrementAndGet();
        }

        /**
         * A failed request that does not extend the consecutive failure run: the stage did not get to answer (no driver, a dead session, a crash), which is
         * not the stage refusing pages, so it must not pause the stage.
         */
        void recordFailureWithoutRun() {
            requests.incrementAndGet();
            failed.incrementAndGet();
        }

        void recordPollTimeout() {
            pollTimeouts.incrementAndGet();
            recordFailureWithoutRun();
        }

        void recordBrokenSession() {
            brokenSessions.incrementAndGet();
            recordFailureWithoutRun();
        }

        /** Skip the request if the stage failed at least {@code failingThreshold} times in a row, end the pause after {@code numberOfRequestsToSkip} skips. */
        synchronized boolean shouldSkip(int failingThreshold, int numberOfRequestsToSkip) {
            if (consecutiveFailed.get() < failingThreshold) {
                return false;
            }
            if (pauseSkipped.get() >= numberOfRequestsToSkip) {
                consecutiveFailed.set(0);
                pauseSkipped.set(0);
                return false;
            }
            pauseSkipped.incrementAndGet();
            skipped.incrementAndGet();
            return true;
        }

        public int getConsecutiveFailed() {
            return consecutiveFailed.get();
        }

        public int getPauseSkipped() {
            return pauseSkipped.get();
        }

        /** @return the requests made with this stage, successful or not; skipped requests were not made */
        public int getRequests() {
            return requests.get();
        }

        public int getSuccessful() {
            return successful.get();
        }

        public int getFailed() {
            return failed.get();
        }

        public int getSkipped() {
            return skipped.get();
        }

        public int getPollTimeouts() {
            return pollTimeouts.get();
        }

        public int getBrokenSessions() {
            return brokenSessions.get();
        }

        /** The first three fields keep the format and meaning of the old tracker row, log queries rely on them. */
        @Override
        public String toString() {
            return "failed=" + getConsecutiveFailed() + ", skipped=" + getPauseSkipped() + ", successful=" + getSuccessful() + ", requests=" + getRequests()
                    + ", totalFailed=" + getFailed() + ", totalSkipped=" + getSkipped() + ", pollTimeouts=" + getPollTimeouts() + ", brokenSessions="
                    + getBrokenSessions();
        }
    }

    private String userAgent;
    private final DocumentRetriever documentRetriever;
    private final RenderingDocumentRetrieverPool renderingDocumentRetrieverPool;
    /**
     * Optional second rendering pool that runs <em>before</em> the regular rendering pool (and
     * therefore well before the paid cloud retrievers). Intended for stealthier setups (e.g.
     * CloakBrowser) which are heavier/slower but more likely to bypass bot management, so they are
     * worth trying before a plain headless Chrome that bot management already knows. Either pool
     * may be {@code null}, so callers can run only-cloak, only-rendering, or both side-by-side.
     * <p>
     * {@code volatile} + swappable via {@link #setCloakBrowserDocumentRetrieverPool} so a caller
     * can hot-replace the pool at runtime (e.g. after a stealth-browser container is restarted)
     * without rebuilding the cascade. Read on request threads, written on a health-check thread.
     */
    private volatile RenderingDocumentRetrieverPool cloakBrowserDocumentRetrieverPool;
    private final List<JsEnabledDocumentRetriever> cloudDocumentRetrievers = new ArrayList<>();

    /**
     * Domains where the rendering retriever returned a page with an interactive challenge
     * (e.g. Cloudflare Turnstile, Vercel checkpoint). Mapped to the timestamp when the domain
     * was added so entries can expire after {@link #INTERACTIVE_CHALLENGE_SKIP_DURATION_MS}.
     */
    private static final Map<String, Long> interactiveChallengeSkipDomains = new ConcurrentHashMap<>();

    /**
     * How long (ms) to skip the rendering retriever for a domain after an interactive challenge
     * was detected. Default: 1 hour.
     */
    private static final long INTERACTIVE_CHALLENGE_SKIP_DURATION_MS = TimeUnit.HOURS.toMillis(1);

    /**
     * Substrings that indicate the page contains an <em>interactive</em> challenge that a headless
     * browser cannot solve. When the rendering retriever returns a document matching any of these,
     * the domain is added to {@link #interactiveChallengeSkipDomains}.
     */
    private static final List<String> INTERACTIVE_CHALLENGE_INDICATORS = Arrays.asList("<title>Just a moment...</title>", "challenges.cloudflare.com", "Verify you are human",
            "Vercel Security Checkpoint", "captcha-delivery.com", "<title>CAPTCHA page</title>", "<title>Captcha Interception</title>",
            "Please complete the security check to access", "Please complete a security check to continue", "<title>Are you a human?</title>", "<title>Bot or Not?</title>",
            "Verifying you are human. This may take a few seconds", "_Incapsula_Resource");

    /**
     * Substrings that indicate the page contains an <em>auto-solving</em> bot-management challenge.
     * Such pages usually clear themselves within a few seconds once the challenge token is
     * accepted. For these we do NOT skip the rendering retriever — instead we give the live
     * driver a short additional wait window and re-read the document.
     * <ul>
     *   <li>Akamai Bot Manager: the sensor script issues a {@code location.reload(true)}.</li>
     *   <li>Cloudflare managed challenge: a stealth browser passes it on its own — the page then
     *       reads "Verification successful. Waiting for … to respond" and navigates to the origin.
     *       A render that returns straight after the interstitial's own {@code load} event reads
     *       that page instead of the one behind it.</li>
     * </ul>
     * <p>
     * The Cloudflare entries match the interstitial only — its title and its body copy — and
     * deliberately not {@code challenges.cloudflare.com}: that host also serves the Turnstile
     * widget embedded in ordinary login and newsletter forms, and {@link
     * RenderingDocumentRetriever#awaitChallengeResolution} waits until every marker is gone, so a
     * real page carrying one would burn the whole wait window on every fetch.
     * <p>
     * A page matching both this list and {@link #INTERACTIVE_CHALLENGE_INDICATORS} is waited on
     * first; only if it is still bad afterwards is the domain marked for skipping. Waiting is the
     * only way to tell a managed challenge that passes from one that escalates to a checkbox —
     * both start on the same interstitial.
     */
    private static final List<String> AUTO_SOLVING_CHALLENGE_INDICATORS = Arrays.asList("sec-if-cpt-container", "techlab-cdn.com", "scf-akamai-logo-sec-abc",
            "Powered and protected by", "sec-bc-tile-container", "<title>Just a moment...</title>", "Performing security verification");

    /**
     * Maximum time (seconds) we wait on the live driver for an auto-solving challenge to resolve
     * before re-reading the page. Intentionally separate from (and added on top of) the normal
     * render watchdog timeout, because the browser has already loaded once — we are only waiting
     * for the sensor round-trip + reload.
     */
    private int autoSolvingChallengeWaitSeconds = 10;
    private int pollTimeoutSeconds = 3;

    /**
     * Slack the render watchdog gets on top of the timeouts it supervises. See
     * {@link #renderWatchdogTimeout(int, int)} for why it cannot simply be {@code timeoutSeconds}.
     */
    private int renderWatchdogGraceSeconds = DEFAULT_RENDER_WATCHDOG_GRACE_SECONDS;

    static final int DEFAULT_RENDER_WATCHDOG_GRACE_SECONDS = 15;

    /**
     * The deadline argument of {@link #getWebDocument(String, List, Thread, Consumer, boolean, long)} that means "none":
     * every stage runs as long as it takes, which is what every other overload does.
     */
    public static final long NO_DEADLINE = Long.MAX_VALUE;

    /**
     * Start of the {@code resolvingExplanation} line written when a deadline stopped the cascade. Callers test for it
     * with {@link #stoppedByDeadline(List)} to tell "the page could not be fetched in time" from "it could not be fetched".
     */
    public static final String DEADLINE_EXPLANATION_PREFIX = "deadline reached";

    /**
     * Under a deadline, a cloud (paid) stage starts only if at least this much time is left. A paid request started a
     * few seconds before the deadline would almost always be abandoned unanswered, yet still billed.
     */
    private int minimumCloudStageSeconds = DEFAULT_MINIMUM_CLOUD_STAGE_SECONDS;

    static final int DEFAULT_MINIMUM_CLOUD_STAGE_SECONDS = 10;

    // runs a cloud stage under a deadline, so the cascade can stop waiting for it; the stage itself is not interrupted
    private static final ExecutorService CLOUD_DEADLINE_EXEC = Executors.newCachedThreadPool(new ThreadFactory() {
        private final ThreadFactory delegate = Executors.defaultThreadFactory();

        @Override
        public Thread newThread(Runnable r) {
            Thread t = delegate.newThread(r);
            t.setName("cascade-cloud-deadline-" + t.getId());
            t.setDaemon(true);
            return t;
        }
    });

    // separate executor used only for applying a hard timeout to rendering work
    private static final ExecutorService RENDER_WATCHDOG_EXEC = Executors.newCachedThreadPool(new ThreadFactory() {
        private final ThreadFactory delegate = Executors.defaultThreadFactory();

        @Override
        public Thread newThread(Runnable r) {
            Thread t = delegate.newThread(r);
            t.setName("render-watchdog-" + t.getId());
            t.setDaemon(true);
            return t;
        }
    });

    public CascadingDocumentRetriever(DocumentRetriever documentRetriever, RenderingDocumentRetrieverPool retrieverPool, JsEnabledDocumentRetriever... cloudDocumentRetrievers) {
        this(documentRetriever, retrieverPool, null, cloudDocumentRetrievers);
    }

    public CascadingDocumentRetriever(JsEnabledDocumentRetriever... cloudDocumentRetrievers) {
        this(null, null, null, cloudDocumentRetrievers);
    }

    public CascadingDocumentRetriever(DocumentRetriever documentRetriever, RenderingDocumentRetrieverPool retrieverPool, RenderingDocumentRetrieverPool cloakBrowserPool,
            JsEnabledDocumentRetriever... cloudDocumentRetrievers) {
        this(Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "cascading-retriever-tracker-log");
            t.setDaemon(true);
            return t;
        }), documentRetriever, retrieverPool, cloakBrowserPool, cloudDocumentRetrievers);
        ((ScheduledExecutorService) trackerLogExecutor).scheduleAtFixedRate(this::logTrackerInfo, 5, 5, TimeUnit.MINUTES);
    }

    /**
     * Full constructor allowing both a regular rendering pool and an additional stealth-rendering
     * pool (e.g. CloakBrowser). Any of the three local retrievers may be {@code null}.
     *
     * @param trackerLogExecutor      the executor service that periodically logs usage information
     * @param documentRetriever       plain HTTP retriever (cheap fast path), may be {@code null}
     * @param retrieverPool           regular rendering pool (e.g. headless Chrome), may be {@code null}
     * @param cloakBrowserPool        additional stealth rendering pool (e.g. CloakBrowser), may be {@code null}.
     *                                Tracked under {@link #CLOAK_POOL_TRACKER_KEY} regardless of its concrete
     *                                class, so passing the parent type here cannot collide with the regular
     *                                rendering stage's counters or skip state.
     * @param cloudDocumentRetrievers cloud-based retrievers tried last
     */
    public CascadingDocumentRetriever(ExecutorService trackerLogExecutor, DocumentRetriever documentRetriever, RenderingDocumentRetrieverPool retrieverPool, RenderingDocumentRetrieverPool cloakBrowserPool,
            JsEnabledDocumentRetriever... cloudDocumentRetrievers) {
        this.documentRetriever = documentRetriever;
        this.renderingDocumentRetrieverPool = retrieverPool;
        this.cloakBrowserDocumentRetrieverPool = cloakBrowserPool;

        this.cloudDocumentRetrievers.addAll(Arrays.asList(cloudDocumentRetrievers));

        if (this.documentRetriever != null) {
            requestTracker.put(DocumentRetriever.class.getName(), new RequestStats());
        }
        if (this.renderingDocumentRetrieverPool != null) {
            requestTracker.put(RenderingDocumentRetrieverPool.class.getName(), new RequestStats());
        }
        if (this.cloakBrowserDocumentRetrieverPool != null) {
            requestTracker.put(CLOAK_POOL_TRACKER_KEY, new RequestStats());
        }
        for (JsEnabledDocumentRetriever cloudDocumentRetriever : cloudDocumentRetrievers) {
            if (cloudDocumentRetriever != null) {
                requestTracker.put(cloudDocumentRetriever.getClass().getName(), new RequestStats());
            }
        }

        this.trackerLogExecutor = trackerLogExecutor;
    }

    /** @return this cascade's name as printed in the tracker-status log, or {@code null} if unnamed. */
    public String getName() {
        return name;
    }

    /**
     * Name this cascade so its periodic tracker-status report identifies itself. Recommended for every
     * long-lived cascade in an application that builds more than one — the report is otherwise
     * indistinguishable between instances.
     *
     * @param name short identifier, e.g. {@code "news-comprehensive"}; may be {@code null}
     */
    public void setName(String name) {
        this.name = name;
    }

    public String getBadDocumentIndicatorText() {
        return badDocumentIndicatorTexts == null ? null : CollectionHelper.getFirst(badDocumentIndicatorTexts);
    }

    public void setBadDocumentIndicatorText(String badDocumentIndicatorText) {
        this.badDocumentIndicatorTexts = Arrays.asList(badDocumentIndicatorText);
    }

    public List<String> getBadDocumentIndicatorTexts() {
        return badDocumentIndicatorTexts != null ? badDocumentIndicatorTexts : new ArrayList<>(1);
    }

    public void setBadDocumentIndicatorTexts(List<String> badDocumentIndicatorTexts) {
        this.badDocumentIndicatorTexts = badDocumentIndicatorTexts;
    }

    public void addBadDocumentIndicatorText(String badDocumentIndicatorText) {
        if (this.badDocumentIndicatorTexts == null) {
            this.badDocumentIndicatorTexts = new ArrayList<>();
        }
        badDocumentIndicatorTexts.add(badDocumentIndicatorText);
    }

    public BiPredicate<String, Document> getDocumentValidator() {
        return documentValidator;
    }

    /** See {@link #documentValidator}: {@code (requestedUrl, document) -> accept?}; rejecting escalates to the next stage. */
    public void setDocumentValidator(BiPredicate<String, Document> documentValidator) {
        this.documentValidator = documentValidator;
    }

    public List<String> getGoodDocumentIndicatorTexts() {
        return goodDocumentIndicatorTexts != null ? goodDocumentIndicatorTexts : new ArrayList<>(1);
    }

    public void addGoodDocumentIndicatorText(String goodDocumentIndicatorText) {
        if (this.goodDocumentIndicatorTexts == null) {
            this.goodDocumentIndicatorTexts = new ArrayList<>();
        }
        goodDocumentIndicatorTexts.add(goodDocumentIndicatorText);
    }

    public String getText(String url, List<String> resolvingExplanation) {
        Document webDocument = getWebDocument(url, resolvingExplanation, null);
        if (webDocument == null) {
            return null;
        }
        return HtmlHelper.getInnerXml(webDocument);
    }

    public JsonObject getJsonObject(String url) {
        JsonObject jsonObject = null;
        String text = tryGetPlainTextWithSimpleRetriever(url);
        if (!StringHelper.nullOrEmpty(text)) {
            jsonObject = JsonObject.tryParse(text);
        }
        if (jsonObject == null) {
            text = tryGetPlainTextWithCloudRetrievers(url);
            if (!StringHelper.nullOrEmpty(text)) {
                jsonObject = JsonObject.tryParse(text);
            }
        }
        return jsonObject;
    }

    public JsonArray getJsonArray(String url) {
        JsonArray jsonArray = null;
        String text = tryGetPlainTextWithSimpleRetriever(url);
        if (!StringHelper.nullOrEmpty(text)) {
            jsonArray = JsonArray.tryParse(text);
        }
        if (jsonArray == null) {
            text = tryGetPlainTextWithCloudRetrievers(url);
            if (!StringHelper.nullOrEmpty(text)) {
                jsonArray = JsonArray.tryParse(text);
            }
        }
        return jsonArray;
    }

    public String getPlainText(String url) {
        String text = tryGetPlainTextWithSimpleRetriever(url);

        if (StringHelper.nullOrEmpty(text)) {
            text = tryGetPlainTextWithCloudRetrievers(url);
        }
        return text;
    }

    private String tryGetPlainTextWithSimpleRetriever(String url) {
        String text = null;
        if (documentRetriever != null) {
            text = documentRetriever.getText(url);
        }
        return text;
    }

    private String tryGetPlainTextWithCloudRetrievers(String url) {
        String text = null;
        for (JsEnabledDocumentRetriever cloudDocumentRetriever : cloudDocumentRetrievers) {
            if (cloudDocumentRetriever instanceof BrightDataDocumentRetriever) {
                text = cloudDocumentRetriever.getText(url);
                if (!StringHelper.nullOrEmpty(text)) {
                    break;
                }
            }
        }
        return text;
    }

    /**
     * Do not use a certain retriever for numberOfRequestsToSkip requests if it failed more than failingThreshold times.
     *
     * @param retrieverKey           The retriever's tracker key: {@code X.class.getName()} for the plain and cloud
     *                               retrievers, {@code RenderingDocumentRetrieverPool.class.getName()} for the
     *                               rendering stage, {@link #CLOAK_POOL_TRACKER_KEY} for the stealth stage. Note a
     *                               skip resets that stage's consecutive-failure run <em>without</em> a success, so
     *                               throttling a stage also blinds any watchdog reading its failure run.
     * @param failingThreshold       The number of requests to fail before ignoring.
     * @param numberOfRequestsToSkip The number of requests to skip before trying that retriever again.
     */
    public void pauseFailingRetriever(String retrieverKey, Integer failingThreshold, Integer numberOfRequestsToSkip) {
        failingThresholdAndNumberOfRequestsToSkip.put(retrieverKey, new Integer[]{failingThreshold, numberOfRequestsToSkip});
    }

    @Override
    public Document getWebDocument(String url) {
        return getWebDocument(url, null, null);
    }

    public Document getRenderedWebDocument(String url) {
        return getWebDocument(url, null, null, null, true);
    }

    public Document getWebDocument(String url, Consumer<Pair<WebDocumentRetriever, Document>> retrieverDocumentCallback) {
        return getWebDocument(url, null, null, retrieverDocumentCallback);
    }

    public Document getRenderedWebDocument(String url, Consumer<Pair<WebDocumentRetriever, Document>> retrieverDocumentCallback) {
        return getWebDocument(url, null, null, retrieverDocumentCallback, true);
    }

    @Override
    public Document getWebDocument(String url, Thread thread) {
        return getWebDocument(url, null, thread);
    }

    /** @return the current stealth-rendering (e.g. CloakBrowser) pool, or {@code null} if none is configured/available. */
    public RenderingDocumentRetrieverPool getCloakBrowserDocumentRetrieverPool() {
        return cloakBrowserDocumentRetrieverPool;
    }

    /**
     * Hot-swap the stealth-rendering (e.g. CloakBrowser) pool. Passing {@code null} disables the stealth stage; a
     * non-null pool is picked up by subsequent requests without rebuilding the cascade. Also seeds the request-tracker
     * entry when absent so the skip-after-N-failures logic works for a pool set after construction.
     *
     * @param cloakBrowserPool the new pool, or {@code null} to disable the stealth stage
     */
    public void setCloakBrowserDocumentRetrieverPool(RenderingDocumentRetrieverPool cloakBrowserPool) {
        this.cloakBrowserDocumentRetrieverPool = cloakBrowserPool;
        if (cloakBrowserPool != null) {
            requestTracker.putIfAbsent(CLOAK_POOL_TRACKER_KEY, new RequestStats());
        }
    }

    @Override
    public void close() {
        if (trackerLogExecutor != null) {
            trackerLogExecutor.shutdownNow();
        }
        super.close();
        if (documentRetriever != null) {
            documentRetriever.close();
        }
        for (JsEnabledDocumentRetriever cloudDocumentRetriever : cloudDocumentRetrievers) {
            if (cloudDocumentRetriever != null) {
                cloudDocumentRetriever.close();
            }
        }
    }

    public Document getWebDocument(String url, List<String> resolvingExplanation, Thread thread) {
        return getWebDocument(url, resolvingExplanation, thread, null);
    }

    public Document getWebDocument(String url, List<String> resolvingExplanation, Thread thread, Consumer<Pair<WebDocumentRetriever, Document>> retrieverDocumentCallback) {
        return getWebDocument(url, resolvingExplanation, thread, retrieverDocumentCallback, false);
    }

    public Document getWebDocument(String url, List<String> resolvingExplanation, Thread thread, Consumer<Pair<WebDocumentRetriever, Document>> retrieverDocumentCallback,
            boolean mustBeRendering) {
        return getWebDocument(url, resolvingExplanation, thread, retrieverDocumentCallback, mustBeRendering, NO_DEADLINE);
    }

    /**
     * Fetch {@code url} through the stages, stopping at {@code deadlineMillis}, for a caller that has to answer someone
     * by then (an API request behind a proxy timeout).
     * <p>
     * Once the deadline has passed no further stage starts, and a call made after it starts none at all. The first,
     * plain stage otherwise always runs; it is bounded by its own HTTP timeouts. A rendering stage is skipped unless its
     * own timeouts (driver poll, page load, challenge wait) still fit before the deadline: it is local and free, and
     * cutting it short would cost a Chrome. Each cloud stage is then judged on its own: it starts only if at least
     * {@link #getMinimumCloudStageSeconds()} are left, and the cascade waits for it at most until the deadline; one still
     * running then is abandoned (it finishes in the background, its result is dropped, and it is recorded as a failure
     * that does not pause the stage) and no later stage starts.
     *
     * @param deadlineMillis Absolute time ({@link System#currentTimeMillis()}) to stop at, {@link #NO_DEADLINE} for none.
     * @return The document as without a deadline, but {@code null} if the deadline kept a stage from running and no
     *         stage produced a good document; {@link #stoppedByDeadline(List)} then reports it.
     */
    public Document getWebDocument(String url, List<String> resolvingExplanation, Thread thread, Consumer<Pair<WebDocumentRetriever, Document>> retrieverDocumentCallback,
            boolean mustBeRendering, long deadlineMillis) {
        if (resolvingExplanation == null) {
            resolvingExplanation = new ArrayList<>();
        }

        StopWatch stopWatch = new StopWatch();
        Document document = null;

        if (deadlineMillis != NO_DEADLINE && System.currentTimeMillis() >= deadlineMillis) {
            noteDeadlineStop(url, "not starting any stage", stopWatch, resolvingExplanation);
            return null;
        }

        // try normal document retriever
        boolean goodDocument = false;
        if (documentRetriever != null && !mustBeRendering && shouldMakeRequest(documentRetriever) && !shouldSkipLocalRetrievalForDomain(url)) {
            try {
                if (thread != null) {
                    thread.setName("Retrieving (" + DocumentRetriever.class.getName() + "): " + url);
                }
                document = documentRetriever.getWebDocument(url);
            } catch (Exception e) {
                LOGGER.error(e.getMessage(), e);
            }

            goodDocument = isGoodDocument(url, document);

            if (goodDocument && retrieverDocumentCallback != null) {
                retrieverDocumentCallback.accept(Pair.of(documentRetriever, document));
            }

            // if the rendering retriever got an interactive challenge page, remember the
            // domain so we skip rendering and go straight to cloud retrievers next time
            if (!goodDocument) {
                checkAndMarkInteractiveChallenge(url, document);
            }

            String message = goodDocument ? "success" : "fail";
            updateRequestTracker(DocumentRetriever.class.getName(), goodDocument);
            resolvingExplanation.add(
                    "used normal document retriever: " + message + " in " + stopWatch.getElapsedTimeStringAndIncrement() + " success count: " + getSuccessfulRequestCount(
                            DocumentRetriever.class.getName()));
            LOGGER.info("Made request with DocumentRetriever to " + url + " - goodDocument: " + goodDocument + " - time: " + stopWatch.getElapsedTimeString());
        }

        // set once a rendering stage was skipped because its timeouts no longer fit; the cloud stages still get their own check
        boolean renderingSkippedForDeadline = false;
        // set once the cascade stopped early (deadline or interrupt): no later stage runs
        boolean stopped = false;

        // read the volatile once: a health-check thread may swap the pool (incl. to null) mid-request
        RenderingDocumentRetrieverPool cloakPool = cloakBrowserDocumentRetrieverPool;
        if (!goodDocument && cloakPool != null && shouldMakeRequest(CLOAK_POOL_TRACKER_KEY) && !shouldSkipLocalRetrievalForDomain(url)) {
            String label = cloakPool.getClass().getSimpleName();
            if (renderingFitsBeforeDeadline(deadlineMillis)) {
                RenderingPoolResult r = tryRenderingPool(cloakPool, CLOAK_POOL_TRACKER_KEY, label, url, thread, stopWatch, resolvingExplanation, retrieverDocumentCallback);
                if (r.document != null) {
                    document = r.document;
                }
                goodDocument = r.goodDocument;
            } else {
                renderingSkippedForDeadline = true;
                noteDeadlineStop(url, "skipping " + label + ", its timeouts no longer fit", stopWatch, resolvingExplanation);
            }
        }

        // the regular rendering stage has the same timeouts, so a cloak stage skipped for time means this one is too
        if (!goodDocument && !renderingSkippedForDeadline && renderingDocumentRetrieverPool != null && shouldMakeRequest(RenderingDocumentRetrieverPool.class.getName())
                && !shouldSkipLocalRetrievalForDomain(url)) {
            if (renderingFitsBeforeDeadline(deadlineMillis)) {
                RenderingPoolResult r = tryRenderingPool(renderingDocumentRetrieverPool, RenderingDocumentRetrieverPool.class.getName(), "rendering js retriever", url,
                        thread, stopWatch, resolvingExplanation, retrieverDocumentCallback);
                if (r.document != null) {
                    document = r.document;
                }
                goodDocument = r.goodDocument;
            } else {
                renderingSkippedForDeadline = true;
                noteDeadlineStop(url, "skipping rendering js retriever, its timeouts no longer fit", stopWatch, resolvingExplanation);
            }
        }

        // A blacklisted domain must never reach the (paid/metered) cloud retrievers. The cheaper local
        // retrievers above already ran; here we simply skip the whole cloud tail. The blacklist can live on
        // the cascade itself (applies to all cloud retrievers) and/or on an individual cloud retriever.
        boolean allowCloudRetrievers = shouldExtract(url);
        if (!goodDocument && !allowCloudRetrievers && !cloudDocumentRetrievers.isEmpty()) {
            resolvingExplanation.add("skipped paid/cloud retrievers (domain blacklisted): " + url);
            LOGGER.info("Skipping all cloud/paid retrievers for blacklisted domain: {}", url);
        }

        for (JsEnabledDocumentRetriever cloudDocumentRetriever : cloudDocumentRetrievers) {
            if (!goodDocument && !stopped && cloudDocumentRetriever != null && allowCloudRetrievers && cloudDocumentRetriever.shouldExtract(url)
                    && shouldMakeRequest(cloudDocumentRetriever)) {
                String label = cloudDocumentRetriever.getClass().getSimpleName();
                long waitMillis = deadlineMillis == NO_DEADLINE ? Long.MAX_VALUE : deadlineMillis - System.currentTimeMillis();
                if (waitMillis < TimeUnit.SECONDS.toMillis(minimumCloudStageSeconds)) {
                    stopped = true;
                    noteDeadlineStop(url, "not starting " + label + " or any later stage", stopWatch, resolvingExplanation);
                    break;
                }
                if (thread != null) {
                    thread.setName("Retrieving (" + label + "): " + url);
                }
                configure(cloudDocumentRetriever);
                StopWatch stopWatch1 = new StopWatch();
                if (deadlineMillis == NO_DEADLINE) {
                    document = cloudDocumentRetriever.getWebDocument(url);
                } else {
                    CloudStageResult stage = fetchBeforeDeadline(cloudDocumentRetriever, url, waitMillis);
                    if (stage.timedOut || stage.interrupted) {
                        // the stage did not refuse the page, it just was not waited for: must not pause it
                        recordRequest(cloudDocumentRetriever.getClass().getName(), RequestStats::recordFailureWithoutRun);
                        stopped = true;
                        if (stage.timedOut) {
                            noteDeadlineStop(url, "abandoned " + label + " after " + stopWatch1.getElapsedTimeString() + ", not starting any later stage", stopWatch,
                                    resolvingExplanation);
                        } else {
                            resolvingExplanation.add("interrupted while waiting for " + label + " after " + stopWatch1.getElapsedTimeString() + ", stopped");
                            LOGGER.info("Interrupted while waiting for {} on {}, stopping the cascade", label, url);
                        }
                        break;
                    }
                    document = stage.document;
                }
                goodDocument = isGoodDocument(url, document);

                if (goodDocument && retrieverDocumentCallback != null) {
                    retrieverDocumentCallback.accept(Pair.of(cloudDocumentRetriever, document));
                }

                String message = goodDocument ? "success" : "fail";
                updateRequestTracker(cloudDocumentRetriever.getClass().getName(), goodDocument);
                resolvingExplanation.add(
                        "used " + cloudDocumentRetriever.getClass().getSimpleName() + " document retriever: " + message + " in " + stopWatch.getElapsedTimeStringAndIncrement()
                                + " success count: " + getSuccessfulRequestCount(cloudDocumentRetriever.getClass().getName()));
                cloudDocumentRetriever.setWaitForElementsMap(Collections.emptyMap());

                LOGGER.info("Made request with " + cloudDocumentRetriever.getClass().getSimpleName() + " to " + url + " - goodDocument: " + goodDocument + " - time: "
                        + stopWatch1.getElapsedTimeString());

                if (goodDocument) {
                    break;
                }
            }
        }

        if ((stopped || renderingSkippedForDeadline) && !goodDocument) {
            // what the skipped stages would have answered is unknown: never hand on a page already judged bad
            document = null;
        }

        if (document != null) {
            callRetrieverCallback(document);
        }

        return document;
    }

    /**
     * @return whether the deadline kept at least one stage of the cascade that wrote {@code resolvingExplanation} from
     *         running (or from being waited for). Meaningful when that cascade returned {@code null}: the page might
     *         have been fetched with more time.
     */
    public static boolean stoppedByDeadline(List<String> resolvingExplanation) {
        if (resolvingExplanation == null) {
            return false;
        }
        for (String line : resolvingExplanation) {
            if (line != null && line.startsWith(DEADLINE_EXPLANATION_PREFIX)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a rendering stage started now would normally end before the deadline: driver poll, page load and the
     * auto-solving challenge wait. The render watchdog's bound is a last resort for a hung driver, not the normal case.
     */
    boolean renderingFitsBeforeDeadline(long deadlineMillis) {
        if (deadlineMillis == NO_DEADLINE) {
            return true;
        }
        long normalSeconds = (long) Math.max(0, pollTimeoutSeconds) + Math.max(1, getTimeoutSeconds()) + Math.max(0, autoSolvingChallengeWaitSeconds);
        return System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(normalSeconds) <= deadlineMillis;
    }

    private void noteDeadlineStop(String url, String what, StopWatch stopWatch, List<String> resolvingExplanation) {
        resolvingExplanation.add(DEADLINE_EXPLANATION_PREFIX + " after " + stopWatch.getTotalElapsedTimeString() + ": " + what);
        LOGGER.info("Deadline reached for {} after {}: {}", url, stopWatch.getTotalElapsedTimeString(), what);
    }

    /**
     * One cloud stage run under a deadline: its document, or {@code timedOut} if the deadline came first, or
     * {@code interrupted} if the waiting thread was interrupted.
     */
    private static final class CloudStageResult {
        Document document;
        boolean timedOut;
        boolean interrupted;
    }

    /**
     * Run a cloud stage on {@link #CLOUD_DEADLINE_EXEC} and wait for it at most {@code waitMillis}. A stage still running
     * then is left to finish on its own, not interrupted: the paid request is already made, and interrupting it would
     * save nothing. What the stage throws is thrown here, as when it runs on the caller's thread.
     */
    private static CloudStageResult fetchBeforeDeadline(final JsEnabledDocumentRetriever retriever, final String url, long waitMillis) {
        CloudStageResult result = new CloudStageResult();
        Future<Document> future = CLOUD_DEADLINE_EXEC.submit(() -> retriever.getWebDocument(url));
        try {
            result.document = future.get(Math.max(0, waitMillis), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            result.timedOut = true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            result.interrupted = true;
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            if (cause instanceof Error) {
                throw (Error) cause;
            }
            throw new IllegalStateException(cause);
        }
        return result;
    }

    public int getMinimumCloudStageSeconds() {
        return minimumCloudStageSeconds;
    }

    /** See {@link #minimumCloudStageSeconds}; only used under a deadline. */
    public void setMinimumCloudStageSeconds(int minimumCloudStageSeconds) {
        this.minimumCloudStageSeconds = minimumCloudStageSeconds;
    }

    private void configure(JsEnabledDocumentRetriever renderingDocumentRetriever) {
        renderingDocumentRetriever.deleteAllCookies();
        renderingDocumentRetriever.setWaitForElementsMap(getWaitForElementsMap());
        renderingDocumentRetriever.setTimeoutSeconds(getTimeoutSeconds());
        renderingDocumentRetriever.setWaitExceptionCallback(getWaitExceptionCallback());
        renderingDocumentRetriever.setAbortOnWaitFailure(isAbortOnWaitFailure());
        renderingDocumentRetriever.setCookies(this.cookies);
    }

    /** Holds the outcome of a single rendering-pool attempt cascade. */
    private static final class RenderingPoolResult {
        Document document;
        boolean goodDocument;
    }

    /**
     * Run the rendering branch against the given pool. Encapsulates the watchdog timeout,
     * Akamai-style auto-solving challenge wait, and the broken-session one-time retry that
     * are shared by both the regular rendering pool and the optional CloakBrowser pool.
     */
    private RenderingPoolResult tryRenderingPool(RenderingDocumentRetrieverPool pool, String trackerKey, String label, String url, Thread thread, StopWatch stopWatch,
            List<String> resolvingExplanation, Consumer<Pair<WebDocumentRetriever, Document>> retrieverDocumentCallback) {
        RenderingPoolResult result = new RenderingPoolResult();
        boolean retried = false;

        for (int attempt = 0; attempt < 2; attempt++) { // bounded: at most 2 attempts
            RenderingDocumentRetriever renderingDocumentRetriever = null;
            boolean retryDueToBroken = false;

            try {
                if (thread != null) {
                    thread.setName("Retrieving (" + label + "): " + url);
                }
                renderingDocumentRetriever = pool.poll(pollTimeoutSeconds, TimeUnit.SECONDS);
                if (renderingDocumentRetriever == null) {
                    LOGGER.warn("Could not acquire rendering document retriever ({}) from pool for {}", label, url);
                    recordRequest(trackerKey, RequestStats::recordPollTimeout);
                    break;
                }

                configure(renderingDocumentRetriever);

                final RenderingDocumentRetriever rdrFinal = renderingDocumentRetriever;
                Future<Document> future = RENDER_WATCHDOG_EXEC.submit(() -> rdrFinal.getWebDocument(url));

                int watchdogSeconds = renderWatchdogTimeout(getTimeoutSeconds(), renderWatchdogGraceSeconds);
                try {
                    // hard-stop protection: if Selenium hangs, we stop waiting and replace the driver.
                    result.document = future.get(watchdogSeconds, TimeUnit.SECONDS);
                } catch (TimeoutException te) {
                    future.cancel(true);
                    rdrFinal.markInvalidatedByCallback("render-watchdog-timeout");
                    retryDueToBroken = false;
                    throw new RuntimeException("Render watchdog timeout after " + watchdogSeconds + "s for " + url, te);
                }

                result.goodDocument = isGoodDocument(url, result.document);

                // Auto-solving challenge (Akamai etc.) — wait on live driver and re-read.
                if (!result.goodDocument && isAutoSolvingChallenge(result.document)) {
                    LOGGER.info("Auto-solving challenge detected for {} ({}) — waiting up to {}s on live driver", url, label, autoSolvingChallengeWaitSeconds);
                    StopWatch waitStopWatch = new StopWatch();
                    boolean resolved = rdrFinal.awaitChallengeResolution(AUTO_SOLVING_CHALLENGE_INDICATORS, autoSolvingChallengeWaitSeconds);
                    try {
                        result.document = rdrFinal.getCurrentWebDocument();
                    } catch (Exception e) {
                        LOGGER.debug("Could not re-read document after challenge wait", e);
                    }
                    result.goodDocument = isGoodDocument(url, result.document);
                    resolvingExplanation.add(
                            "auto-solving challenge " + (resolved && result.goodDocument ? "resolved" : "unresolved") + " after " + waitStopWatch.getElapsedTimeString());
                    LOGGER.info("Auto-solving challenge wait for {} ({}) — resolved: {}, goodDocument: {}, time: {}", url, label, resolved, result.goodDocument,
                            waitStopWatch.getElapsedTimeString());
                }

                if (!result.goodDocument) {
                    checkAndMarkInteractiveChallenge(url, result.document);
                }

                retryDueToBroken = (result.document == null && renderingDocumentRetriever.isInvalidatedByCallback());

                if (!retryDueToBroken) {
                    if (result.goodDocument && retrieverDocumentCallback != null) {
                        retrieverDocumentCallback.accept(Pair.of(renderingDocumentRetriever, result.document));
                    }

                    String message = result.goodDocument ? "success" : "fail";
                    updateRequestTracker(trackerKey, result.goodDocument);
                    resolvingExplanation.add(
                            "used " + label + ": " + message + " in " + stopWatch.getElapsedTimeStringAndIncrement() + " success count: " + getSuccessfulRequestCount(trackerKey));
                } else {
                    recordRequest(trackerKey, RequestStats::recordBrokenSession);
                }
            } catch (NoSuchSessionException nse) {
                retryDueToBroken = true;
                recordRequest(trackerKey, RequestStats::recordBrokenSession);
                LOGGER.warn("Rendering retriever ({}) session invalid; will retry once with a fresh instance for {}", label, url);
            } catch (Exception throwable) {
                // e.g. the render watchdog
                recordRequest(trackerKey, RequestStats::recordFailureWithoutRun);
                throwable.printStackTrace();
            } finally {
                if (renderingDocumentRetriever != null) {
                    renderingDocumentRetriever.setWaitForElementsMap(Collections.emptyMap());
                    try {
                        RenderingDocumentRetrieverPool.ReplaceReason replaceReason = classifyPoolReturn(renderingDocumentRetriever);

                        if (replaceReason != null) {
                            pool.replace(renderingDocumentRetriever, replaceReason);
                        } else {
                            pool.recycle(renderingDocumentRetriever);
                        }
                    } catch (Exception ex) {
                        pool.replace(renderingDocumentRetriever, RenderingDocumentRetrieverPool.ReplaceReason.RECYCLE_FAILED);
                    } finally {
                        renderingDocumentRetriever.clearInvalidation();
                    }
                }
            }

            LOGGER.info("Made request with " + label + " to " + url + " - goodDocument: " + result.goodDocument + " - time: " + stopWatch.getElapsedTimeString());

            if (retryDueToBroken && !retried) {
                retried = true;
                continue;
            }
            break;
        }
        return result;
    }

    /**
     * How long the render watchdog waits before it gives up on {@code getWebDocument} and destroys the driver.
     * <p>
     * <b>Why this is not simply {@code timeoutSeconds}.</b> It used to be, and that left the watchdog with
     * <em>zero</em> headroom over the timeouts it supervises: {@code timeoutSeconds} is also the driver's
     * {@code pageLoadTimeout} <em>and</em> the Selenium client's per-command {@code readTimeout}
     * ({@link RenderingDocumentRetriever}'s constructor). One {@code getWebDocument} issues several commands —
     * {@code getCurrentUrl}, optional cookie navigation, {@code get}, element waits, {@code getPageSource} — and
     * then parses the HTML locally, so a page that merely <em>approaches</em> its page-load timeout blew the
     * watchdog. Every trip calls {@code markInvalidatedByCallback}, which forces {@code pool.replace()}: a slow
     * page cost a whole Chrome relaunch. Worse, it self-amplifies, because the relaunches are what make pages slow.
     * <p>
     * The watchdog is a last-resort stop for a Selenium call that never returns at all; the inner timeouts are what
     * bound a merely slow page. So it is sized as a multiple of the inner bound plus slack for local parsing.
     *
     * @param timeoutSeconds the cascade's per-request timeout, which is also each inner Selenium bound
     * @param graceSeconds   extra slack for local work (parsing) that no Selenium timeout covers
     */
    static int renderWatchdogTimeout(int timeoutSeconds, int graceSeconds) {
        long inner = Math.max(1, timeoutSeconds);
        long computed = 2 * inner + Math.max(0, graceSeconds);
        return (int) Math.min(computed, Integer.MAX_VALUE);
    }

    public int getRenderWatchdogGraceSeconds() {
        return renderWatchdogGraceSeconds;
    }

    public void setRenderWatchdogGraceSeconds(int renderWatchdogGraceSeconds) {
        this.renderWatchdogGraceSeconds = renderWatchdogGraceSeconds;
    }

    /**
     * Decide whether a borrowed driver can go back into the pool. Pure and package-private so the decision that
     * drives all Chrome churn is unit-testable without a browser — the three conditions used to be inlined in a
     * {@code finally} block, which is why "which one fires?" could only be answered by adding logging in prod.
     * <p>
     * The evaluation order is load-bearing and unchanged: a null driver cannot be asked for its session, and a
     * driver whose session already went away is reported as {@code SESSION_NULL} rather than as whatever later
     * invalidated it.
     *
     * @return the reason it must be replaced, or {@code null} when it is healthy and can be recycled.
     */
    static RenderingDocumentRetrieverPool.ReplaceReason classifyPoolReturn(RenderingDocumentRetriever retriever) {
        if (retriever.getDriver() == null) {
            return RenderingDocumentRetrieverPool.ReplaceReason.DRIVER_NULL;
        }
        if (retriever.getDriver().getSessionId() == null) {
            return RenderingDocumentRetrieverPool.ReplaceReason.SESSION_NULL;
        }
        if (retriever.isInvalidatedByCallback()) {
            return RenderingDocumentRetrieverPool.ReplaceReason.INVALIDATED;
        }
        return null;
    }

    private void updateRequestTracker(String retrieverKey, boolean goodDocument) {
        recordRequest(retrieverKey, goodDocument ? RequestStats::recordSuccess : RequestStats::recordFailure);
    }

    private void recordRequest(String retrieverKey, Consumer<RequestStats> update) {
        RequestStats stats = requestTracker.get(retrieverKey);
        if (stats != null) {
            update.accept(stats);
        }
    }

    /**
     * Whether the stage under {@code retrieverKey} may be asked, given its {@link #pauseFailingRetriever} throttle.
     * Package-private (not private) so a test can assert that a throttle applies to exactly one stage's key — the
     * stages share this map, so a key collision silently makes one stage's failures skip another.
     */
    boolean shouldMakeRequest(String renderingDocumentRetrieverName) {
        Integer[] retrieverSettings = failingThresholdAndNumberOfRequestsToSkip.get(renderingDocumentRetrieverName);
        if (retrieverSettings == null) {
            return true;
        }
        RequestStats stats = requestTracker.get(renderingDocumentRetrieverName);
        return stats == null || !stats.shouldSkip(retrieverSettings[0], retrieverSettings[1]);
    }

    private boolean shouldMakeRequest(WebDocumentRetriever renderingDocumentRetriever) {
        if (renderingDocumentRetriever != null && renderingDocumentRetriever instanceof JsEnabledDocumentRetriever
                && ((JsEnabledDocumentRetriever) renderingDocumentRetriever).requestsLeft() < 1) {
            return false;
        }
        return shouldMakeRequest(renderingDocumentRetriever.getClass().getName());
    }

    public Integer getSuccessfulRequestCount(String retrieverKey) {
        RequestStats stats = requestTracker.get(retrieverKey);
        return stats == null ? null : stats.getSuccessful();
    }

    /**
     * The current run of consecutive failed requests for the given retriever (reset to 0 by any successful request),
     * or {@code null} when the retriever is not tracked in this cascade. A steadily growing value means the tier is
     * effectively dead even though the retriever keeps being asked.
     */
    public Integer getConsecutiveFailedRequestCount(String retrieverKey) {
        RequestStats stats = requestTracker.get(retrieverKey);
        return stats == null ? null : stats.getConsecutiveFailed();
    }

    /**
     * @return the request counts per retriever stage
     */
    public Map<String, RequestStats> getRequestStats() {
        return Collections.unmodifiableMap(requestTracker);
    }

    /**
     * @return a snapshot of the request counts per retriever stage as [consecutive failed requests, requests skipped in the current pause, successful
     * requests]; changing it does not change the tracker
     * @deprecated use {@link #getRequestStats()}
     */
    @Deprecated
    public Map<String, Integer[]> getRequestTracker() {
        Map<String, Integer[]> snapshot = new HashMap<>();
        requestTracker.forEach((key, stats) -> snapshot.put(key, new Integer[]{stats.getConsecutiveFailed(), stats.getPauseSkipped(), stats.getSuccessful()}));
        return snapshot;
    }

    public Map<String, Integer[]> getFailingThresholdAndNumberOfRequestsToSkip() {
        return failingThresholdAndNumberOfRequestsToSkip;
    }

    /**
     * Check whether the rendering retriever should be skipped for the given URL because
     * a previous attempt returned an interactive challenge page for that domain.
     */
    private boolean shouldSkipLocalRetrievalForDomain(String url) {
        String domain = UrlHelper.getDomain(url, false, false);
        if (domain == null) {
            return false;
        }
        Long addedAt = interactiveChallengeSkipDomains.get(domain);
        if (addedAt == null) {
            return false;
        }
        if (System.currentTimeMillis() - addedAt > INTERACTIVE_CHALLENGE_SKIP_DURATION_MS) {
            interactiveChallengeSkipDomains.remove(domain);
            LOGGER.info("Interactive-challenge skip expired for domain: {}", domain);
            return false;
        }
        LOGGER.info("Skipping rendering retriever for domain {} (interactive challenge detected previously)", domain);
        return true;
    }

    /**
     * If the document contains indicators of an interactive challenge (Cloudflare Turnstile,
     * Vercel checkpoint, etc.), mark the domain so the rendering retriever is skipped for
     * subsequent requests.
     * <p>
     * Auto-solving challenges (Akamai Bot Manager, see {@link #AUTO_SOLVING_CHALLENGE_INDICATORS})
     * are intentionally NOT included here — they usually clear themselves given a bit of wait
     * time on the live driver, so we keep the rendering retriever eligible for the domain.
     */
    private void checkAndMarkInteractiveChallenge(String url, Document document) {
        if (document == null) {
            return;
        }
        String html = HtmlHelper.getInnerXml(document);
        if (StringHelper.containsAny(html, INTERACTIVE_CHALLENGE_INDICATORS)) {
            String domain = UrlHelper.getDomain(url, false, false);
            if (domain != null) {
                interactiveChallengeSkipDomains.put(domain, System.currentTimeMillis());
                LOGGER.info("Interactive challenge detected for domain: {} — rendering retriever will be skipped for this domain", domain);
            }
        }
    }

    /**
     * Detect whether the document looks like an auto-solving bot-management challenge page
     * (Akamai Bot Manager interstitial, etc.) that should resolve itself if we just wait a bit
     * longer on the live driver.
     */
    /** Package-private so a test can pin which pages are waited on and which are not. */
    static boolean isAutoSolvingChallenge(Document document) {
        if (document == null) {
            return false;
        }
        String html = HtmlHelper.getInnerXml(document);
        return StringHelper.containsAny(html, AUTO_SOLVING_CHALLENGE_INDICATORS);
    }

    public int getAutoSolvingChallengeWaitSeconds() {
        return autoSolvingChallengeWaitSeconds;
    }

    public void setAutoSolvingChallengeWaitSeconds(int autoSolvingChallengeWaitSeconds) {
        this.autoSolvingChallengeWaitSeconds = autoSolvingChallengeWaitSeconds;
    }

    private boolean isGoodDocument(String requestedUrl, Document document) {
        if (document == null) {
            return false;
        }
        HttpResult httpResult = (HttpResult) document.getUserData("httpResult");
        if (httpResult != null && httpResult.getStatusCode() == 403) {
            return false;
        }
        // structural check before the textual ones: a document can be textually unsuspicious
        // (or even contain a good indicator) yet be the wrong page for the request — e.g. an
        // anti-bot redirect onto the home page. Good indicator texts must not rescue such a page.
        if (documentValidator != null) {
            try {
                if (!documentValidator.test(requestedUrl, document)) {
                    return false;
                }
            } catch (RuntimeException e) {
                LOGGER.warn("Document validator threw an exception for requestedUrl={} (documentURI={}); rejecting document", requestedUrl, document.getDocumentURI(), e);
                return false;
            }
        }
        String s = HtmlHelper.getInnerXml(document);
        if (!getGoodDocumentIndicatorTexts().isEmpty()) {
            boolean good = StringHelper.containsAny(s, getGoodDocumentIndicatorTexts());
            if (good) {
                return true;
            }
        }
        if (StringHelper.containsAny(s, getBadDocumentIndicatorTexts())) {
            return false;
        }
        return s.length() > 500;
    }

    @Override
    public void setTimeoutSeconds(int timeoutSeconds) {
        super.setTimeoutSeconds(timeoutSeconds);
        if (documentRetriever != null) {
            documentRetriever.getHttpRetriever().setConnectionTimeout((int) TimeUnit.SECONDS.toMillis(getTimeoutSeconds()));
        }
    }

    @Override
    public int requestsLeft() {
        return Integer.MAX_VALUE;
    }

    /**
     * Hand this domain to every cloud retriever of this cascade, so the ones that can switch rendering off fetch it
     * without JavaScript (see {@link JsEnabledDocumentRetriever#addNoRenderDomain(String)}; PhantomJS Cloud still
     * renders). Each retriever checks the URL itself, so unlike {@link #renderJs(boolean)} nothing is toggled per
     * request. The local rendering pools are free and unaffected.
     */
    @Override
    public void addNoRenderDomain(String domain) {
        super.addNoRenderDomain(domain);
        for (JsEnabledDocumentRetriever cloudDocumentRetriever : cloudDocumentRetrievers) {
            if (cloudDocumentRetriever != null) {
                cloudDocumentRetriever.addNoRenderDomain(domain);
            }
        }
    }

    public boolean renderJs(boolean renderJs) {
        boolean originalValue = false;
        for (JsEnabledDocumentRetriever cloudDocumentRetriever : cloudDocumentRetrievers) {
            if (cloudDocumentRetriever != null) {
                originalValue = cloudDocumentRetriever.isUseJsRendering();
                cloudDocumentRetriever.setUseJsRendering(renderJs);
            }
        }
        return originalValue;
    }

    public Document getWithFakeUserAgent(String url) {
        setFakeUserAgent();
        Document document = documentRetriever.getWebDocument(url);
        resetFakeUserAgent();
        return document;
    }

    private void setFakeUserAgent() {
        userAgent = documentRetriever.getGlobalHeaders().get("User-Agent");
        documentRetriever.getGlobalHeaders().put("User-Agent", "PostmanRuntime/7.51.0");
    }

    private void resetFakeUserAgent() {
        if (userAgent != null) {
            documentRetriever.getGlobalHeaders().put("User-Agent", userAgent);
        }
    }

    /**
     * The periodic tracker report. Identifies the cascade by {@link #getName() name} when it has one, and annotates
     * the role-keyed stealth row with the concrete pool class currently attached — so the report says both which
     * cascade it belongs to and which implementation is serving that stage.
     */
    public String getUsageSummaryMessage() {
        String cascadeName = name;
        // the name goes AFTER the original header literal, never inside it: log queries anchored on
        // "CascadingDocumentRetriever tracker status" predate naming and must keep matching
        StringBuilder sb = new StringBuilder("CascadingDocumentRetriever tracker status");
        if (cascadeName != null && !cascadeName.isEmpty()) {
            sb.append(" [").append(cascadeName).append(']');
        }
        sb.append(":\n");

        RenderingDocumentRetrieverPool cloakPool = cloakBrowserDocumentRetrieverPool;
        String cloakPoolClass = cloakPool == null ? null : cloakPool.getClass().getSimpleName();

        sb.append("  requestTracker:\n");
        for (Map.Entry<String, RequestStats> entry : requestTracker.entrySet()) {
            sb.append("    ").append(entry.getKey());
            if (CLOAK_POOL_TRACKER_KEY.equals(entry.getKey())) {
                sb.append(" [").append(cloakPoolClass == null ? "detached" : cloakPoolClass).append(']');
            }
            sb.append(" -> [").append(entry.getValue()).append("]\n");
        }

        sb.append("  failingThresholdAndNumberOfRequestsToSkip:\n");
        for (Map.Entry<String, Integer[]> entry : failingThresholdAndNumberOfRequestsToSkip.entrySet()) {
            Integer[] v = entry.getValue();
            sb.append("    ").append(entry.getKey()).append(" -> [failingThreshold=").append(v[0]).append(", numberOfRequestsToSkip=").append(v[1]).append("]\n");
        }
        return sb.toString();
    }

    private void logTrackerInfo() {
        try {
            LOGGER.info(getUsageSummaryMessage());
        } catch (Exception e) {
            LOGGER.warn("Failed to log tracker info", e);
        }
    }

    public int getPollTimeoutSeconds() {
        return pollTimeoutSeconds;
    }

    public void setPollTimeoutSeconds(int pollTimeoutSeconds) {
        this.pollTimeoutSeconds = pollTimeoutSeconds;
    }
}
