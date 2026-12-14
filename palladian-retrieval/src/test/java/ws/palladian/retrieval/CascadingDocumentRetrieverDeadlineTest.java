package ws.palladian.retrieval;

import io.github.bonigarcia.wdm.config.DriverManagerType;
import org.junit.Test;
import org.openqa.selenium.remote.RemoteWebDriver;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

import javax.xml.parsers.DocumentBuilderFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * The per-call deadline of {@link CascadingDocumentRetriever#getWebDocument(String, List, Thread, java.util.function.Consumer, boolean, long)}:
 * an API request behind a proxy timeout must get an answer before the proxy gives up, and paid stages must not be
 * started for an answer nobody will receive.
 *
 * <p>Offline: the cascade has no local retriever or pools, only stubbed cloud stages.</p>
 */
public class CascadingDocumentRetrieverDeadlineTest {

    private static final String URL = "https://news.example/article/1";

    /** A cloud stage that waits {@code delayMillis}, then returns {@code result} (or throws {@code failure}). */
    private static class SlowStage extends JsEnabledDocumentRetriever {
        final List<String> requestedUrls = new ArrayList<>();
        final CountDownLatch finished = new CountDownLatch(1);
        final long delayMillis;
        final Document result;
        final RuntimeException failure;

        SlowStage(long delayMillis, Document result) {
            this(delayMillis, result, null);
        }

        SlowStage(long delayMillis, Document result, RuntimeException failure) {
            this.delayMillis = delayMillis;
            this.result = result;
            this.failure = failure;
        }

        @Override
        public Document getWebDocument(String url) {
            synchronized (requestedUrls) {
                requestedUrls.add(url);
            }
            try {
                Thread.sleep(delayMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                finished.countDown();
            }
            if (failure != null) {
                throw failure;
            }
            return result;
        }

        @Override
        public int requestsLeft() {
            return Integer.MAX_VALUE;
        }

        int requests() {
            synchronized (requestedUrls) {
                return requestedUrls.size();
            }
        }
    }

    /** A second stage class: the cascade keys its request counts by class. */
    private static final class OtherSlowStage extends SlowStage {
        OtherSlowStage(long delayMillis, Document result) {
            super(delayMillis, result);
        }
    }

    /** A &gt;500-char page, which passes the cascade's good-document check. */
    private static Document goodDoc() throws Exception {
        return doc(600);
    }

    /** A short page, which the cascade judges bad. */
    private static Document badDoc() throws Exception {
        return doc(20);
    }

    private static Document doc(int length) throws Exception {
        Document d = DocumentBuilderFactory.newInstance().newDocumentBuilder().newDocument();
        Element html = d.createElement("html");
        Element body = d.createElement("body");
        StringBuilder text = new StringBuilder("News. ");
        while (text.length() < length) {
            text.append("Some perfectly normal article text. ");
        }
        body.setTextContent(text.toString());
        html.appendChild(body);
        d.appendChild(html);
        d.setDocumentURI(URL);
        return d;
    }

    private static CascadingDocumentRetriever cascadeWith(JsEnabledDocumentRetriever... stages) {
        // casts disambiguate the (DocumentRetriever, pool, pool, JsEnabledDocumentRetriever...) constructor
        return new CascadingDocumentRetriever((DocumentRetriever) null, (RenderingDocumentRetrieverPool) null, (RenderingDocumentRetrieverPool) null, stages);
    }

    private static Document fetch(CascadingDocumentRetriever cascade, long deadlineMillis, List<String> explanation) {
        return cascade.getWebDocument(URL, explanation, null, null, false, deadlineMillis);
    }

    @Test
    public void withoutDeadlineEveryStageRunsAsBefore() throws Exception {
        SlowStage first = new SlowStage(0, null);
        OtherSlowStage second = new OtherSlowStage(0, goodDoc());
        CascadingDocumentRetriever cascade = cascadeWith(first, second);
        try {
            List<String> explanation = new ArrayList<>();
            Document result = fetch(cascade, CascadingDocumentRetriever.NO_DEADLINE, explanation);

            assertSame(second.result, result);
            assertEquals(1, first.requests());
            assertEquals(1, second.requests());
            assertFalse(CascadingDocumentRetriever.stoppedByDeadline(explanation));
        } finally {
            cascade.close();
        }
    }

    @Test
    public void goodDocumentWithinTheDeadlineIsReturned() throws Exception {
        SlowStage first = new SlowStage(50, goodDoc());
        CascadingDocumentRetriever cascade = cascadeWith(first);
        cascade.setMinimumCloudStageSeconds(0);
        try {
            List<String> explanation = new ArrayList<>();
            Document result = fetch(cascade, System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(5), explanation);

            assertSame(first.result, result);
            assertFalse(CascadingDocumentRetriever.stoppedByDeadline(explanation));
            assertEquals(1, cascade.getRequestStats().get(SlowStage.class.getName()).getSuccessful());
        } finally {
            cascade.close();
        }
    }

    @Test
    public void slowStageIsAbandonedAtTheDeadlineAndNoLaterStageStarts() throws Exception {
        SlowStage slow = new SlowStage(3000, goodDoc());
        OtherSlowStage next = new OtherSlowStage(0, goodDoc());
        CascadingDocumentRetriever cascade = cascadeWith(slow, next);
        cascade.setMinimumCloudStageSeconds(0);
        try {
            List<String> explanation = new ArrayList<>();
            long start = System.currentTimeMillis();
            Document result = fetch(cascade, start + 300, explanation);
            long took = System.currentTimeMillis() - start;

            assertNull("a stage that answers after the deadline must not be waited for", result);
            assertTrue("returned after " + took + " ms, the stage takes 3000 ms", took < 2000);
            assertEquals(1, slow.requests());
            assertEquals("no stage starts after the deadline", 0, next.requests());
            assertTrue(CascadingDocumentRetriever.stoppedByDeadline(explanation));

            CascadingDocumentRetriever.RequestStats stats = cascade.getRequestStats().get(SlowStage.class.getName());
            assertEquals(1, stats.getFailed());
            assertEquals("being slow must not pause the stage", 0, stats.getConsecutiveFailed());

            // the abandoned stage is left to finish on its own, not interrupted
            assertTrue(slow.finished.await(5, TimeUnit.SECONDS));
        } finally {
            cascade.close();
        }
    }

    @Test
    public void paidStageIsNotStartedWithTooLittleTimeLeft() throws Exception {
        SlowStage paid = new SlowStage(0, goodDoc());
        CascadingDocumentRetriever cascade = cascadeWith(paid);
        cascade.setMinimumCloudStageSeconds(10);
        try {
            List<String> explanation = new ArrayList<>();
            Document result = fetch(cascade, System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(5), explanation);

            assertNull(result);
            assertEquals("5 s left is under the 10 s minimum: the paid request would be abandoned yet billed", 0, paid.requests());
            assertTrue(CascadingDocumentRetriever.stoppedByDeadline(explanation));
        } finally {
            cascade.close();
        }
    }

    @Test
    public void badPageIsNotHandedOnWhenTheDeadlineStopsTheCascade() throws Exception {
        SlowStage first = new SlowStage(1200, badDoc());
        OtherSlowStage second = new OtherSlowStage(0, goodDoc());
        CascadingDocumentRetriever cascade = cascadeWith(first, second);
        cascade.setMinimumCloudStageSeconds(1);
        try {
            List<String> explanation = new ArrayList<>();
            // the first stage starts with ~2 s left (1 s spare over the minimum) and ends with ~0.8 s, under the minimum
            Document result = fetch(cascade, System.currentTimeMillis() + 2000, explanation);

            assertEquals(1, first.requests());
            assertEquals(0, second.requests());
            assertNull("the page the first stage judged bad must not be returned", result);
            assertTrue(CascadingDocumentRetriever.stoppedByDeadline(explanation));
        } finally {
            cascade.close();
        }
    }

    @Test
    public void whatAStageThrowsUnderADeadlineIsThrownToTheCaller() throws Exception {
        IllegalStateException failure = new IllegalStateException("provider down");
        SlowStage failing = new SlowStage(0, null, failure);
        CascadingDocumentRetriever cascade = cascadeWith(failing);
        cascade.setMinimumCloudStageSeconds(0);
        try {
            fetch(cascade, System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(5), new ArrayList<String>());
            fail("expected the stage's exception");
        } catch (IllegalStateException e) {
            assertSame(failure, e);
        } finally {
            cascade.close();
        }
    }

    @Test
    public void renderingStartsOnlyIfItsOwnTimeoutsFitBeforeTheDeadline() {
        CascadingDocumentRetriever cascade = cascadeWith();
        try {
            cascade.setTimeoutSeconds(10);
            cascade.setPollTimeoutSeconds(3);
            cascade.setAutoSolvingChallengeWaitSeconds(10);
            long now = System.currentTimeMillis();

            assertTrue(cascade.renderingFitsBeforeDeadline(CascadingDocumentRetriever.NO_DEADLINE));
            assertTrue("23 s of render timeouts fit in 60 s", cascade.renderingFitsBeforeDeadline(now + TimeUnit.SECONDS.toMillis(60)));
            assertFalse("23 s of render timeouts do not fit in 20 s", cascade.renderingFitsBeforeDeadline(now + TimeUnit.SECONDS.toMillis(20)));
        } finally {
            cascade.close();
        }
    }

    /** A real rendering pool that launches no browser; under a deadline that leaves no room for rendering it is never polled. */
    private static final class DriverlessPool extends RenderingDocumentRetrieverPool {
        DriverlessPool() {
            super(DriverManagerType.CHROME, 1);
        }

        @Override
        protected RenderingDocumentRetriever createRetriever() {
            return new RenderingDocumentRetriever((RemoteWebDriver) null);
        }
    }

    @Test
    public void aCallAfterTheDeadlineStartsNoStage() throws Exception {
        SlowStage stage = new SlowStage(0, goodDoc());
        CascadingDocumentRetriever cascade = cascadeWith(stage);
        cascade.setMinimumCloudStageSeconds(0);
        try {
            List<String> explanation = new ArrayList<>();
            Document result = fetch(cascade, System.currentTimeMillis() - 1, explanation);

            assertNull(result);
            assertEquals("not even a free stage may start after the deadline", 0, stage.requests());
            assertTrue(CascadingDocumentRetriever.stoppedByDeadline(explanation));
        } finally {
            cascade.close();
        }
    }

    @Test
    public void renderingThatNoLongerFitsIsSkippedButAPaidStageStillRuns() throws Exception {
        DriverlessPool pool = new DriverlessPool();
        SlowStage paid = new SlowStage(0, goodDoc());
        CascadingDocumentRetriever cascade = new CascadingDocumentRetriever((DocumentRetriever) null, pool, (RenderingDocumentRetrieverPool) null, paid);
        cascade.setTimeoutSeconds(10);
        cascade.setPollTimeoutSeconds(3);
        cascade.setAutoSolvingChallengeWaitSeconds(10);
        cascade.setMinimumCloudStageSeconds(10);
        try {
            List<String> explanation = new ArrayList<>();
            // 15 s left: rendering needs 23 s and is skipped, the paid stage needs 10 s and runs
            Document result = fetch(cascade, System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(15), explanation);

            assertSame(paid.result, result);
            assertEquals(1, paid.requests());
            assertEquals("the rendering stage was never asked", 0, cascade.getRequestStats().get(RenderingDocumentRetrieverPool.class.getName()).getRequests());
            assertTrue("the explanation records the skipped rendering", CascadingDocumentRetriever.stoppedByDeadline(explanation));
        } finally {
            cascade.close();
            pool.closePool();
        }
    }

    @Test
    public void anInterruptIsNotReportedAsADeadlineStop() throws Exception {
        SlowStage slow = new SlowStage(3000, goodDoc());
        final CascadingDocumentRetriever cascade = cascadeWith(slow);
        cascade.setMinimumCloudStageSeconds(0);
        final List<String> explanation = new ArrayList<>();
        final Document[] result = new Document[1];
        try {
            Thread caller = new Thread(() -> result[0] = fetch(cascade, System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(30), explanation));
            caller.start();
            Thread.sleep(300);
            caller.interrupt();
            caller.join(TimeUnit.SECONDS.toMillis(5));

            assertFalse("the caller returns right after the interrupt", caller.isAlive());
            assertNull(result[0]);
            assertFalse("an interrupt is not the time limit", CascadingDocumentRetriever.stoppedByDeadline(explanation));
            assertTrue(explanation.toString(), explanation.get(explanation.size() - 1).startsWith("interrupted while waiting for SlowStage"));
            assertEquals(0, cascade.getRequestStats().get(SlowStage.class.getName()).getConsecutiveFailed());
        } finally {
            cascade.close();
        }
    }

    @Test
    public void explanationWithoutTheDeadlineLineIsNotADeadlineStop() {
        assertFalse(CascadingDocumentRetriever.stoppedByDeadline(null));
        List<String> explanation = new ArrayList<>();
        explanation.add("used normal document retriever: fail in 1ms success count: 0");
        assertFalse(CascadingDocumentRetriever.stoppedByDeadline(explanation));
        explanation.add(CascadingDocumentRetriever.DEADLINE_EXPLANATION_PREFIX + " after 1s: not starting X, skipping the remaining stages");
        assertTrue(CascadingDocumentRetriever.stoppedByDeadline(explanation));
    }
}
