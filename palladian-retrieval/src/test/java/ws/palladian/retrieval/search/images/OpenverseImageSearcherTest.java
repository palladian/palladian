package ws.palladian.retrieval.search.images;

import org.junit.Assume;
import org.junit.Test;
import ws.palladian.retrieval.search.MultifacetQuery;
import ws.palladian.retrieval.search.OpenverseTestCredentials;
import ws.palladian.retrieval.search.RateLimitedException;
import ws.palladian.retrieval.search.SearcherException;

import static org.junit.Assert.*;

public class OpenverseImageSearcherTest {

    @Test
    public void testOpenverseSearcher() throws SearcherException {
        var openverseSearcher = new OpenverseImageSearcher(OpenverseTestCredentials.clientId(), OpenverseTestCredentials.clientSecret());

        var query = new MultifacetQuery.Builder().setText("paul klee moonrise and sunset").setResultCount(10).create();
        try {
            var result = openverseSearcher.search(query);
            // CollectionHelper.print(result);
            assertTrue(result.getResultList().size() >= 2);
            assertEquals("Paul Klee - Moonrise and Sunset 1919", result.getResultList().get(0).getTitle());
            assertEquals("https://live.staticflickr.com/36/100935017_82a6798049_b.jpg", result.getResultList().get(0).getUrl());
            assertEquals("https://live.staticflickr.com/36/100935017_82a6798049_b.jpg", result.getResultList().get(0).getImageUrl());
        } catch (RateLimitedException e) {
            // the Openverse quota is counted per IP: 100 requests/minute and 10,000/day with credentials, but only
            // 20/minute and 200/day anonymously, and that budget is shared with everyone behind the same egress
            // address. Either can be spent through no fault of ours, so skip rather than fail the build here --
            // every other HTTP status still fails loudly, and now says what it was
            Assume.assumeNoException("Openverse rate limit exceeded", e);
        }
    }

    @Test
    public void testOpenverseSearcherInvalidKey() {
        try {
            var openverseSearcher = new OpenverseImageSearcher("invalid", "invalid");
            openverseSearcher.search("paul klee", 10);
            fail();
        } catch (SearcherException e) {
            assertEquals("HTTP status 401 from token endpoint: {\"error\":\"invalid_client\"}", e.getMessage());
        }
    }
}
