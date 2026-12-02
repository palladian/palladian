package ws.palladian.retrieval.search.audio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import org.junit.Assume;
import org.junit.Test;

import ws.palladian.retrieval.search.MultifacetQuery;
import ws.palladian.retrieval.search.OpenverseTestCredentials;
import ws.palladian.retrieval.search.RateLimitedException;
import ws.palladian.retrieval.search.SearcherException;

public class OpenverseAudioSearcherTest {

    @Test
    public void testOpenverseSearcher() throws SearcherException {
        var openverseSearcher = new OpenverseAudioSearcher(OpenverseTestCredentials.clientId(), OpenverseTestCredentials.clientSecret());

        var query = new MultifacetQuery.Builder().setText("mozart nachtmusik allegro").setResultCount(10).create();
        try {
            var result = openverseSearcher.search(query);
            // CollectionHelper.print(result);
            assertEquals(1, result.getResultList().size());
            assertEquals("Mozart - Eine kleine Nachtmusik - 1. Allegro", result.getResultList().get(0).getTitle());
            assertEquals("https://upload.wikimedia.org/wikipedia/commons/2/24/Mozart_-_Eine_kleine_Nachtmusik_-_1._Allegro.ogg", result.getResultList().get(0).getUrl());
            assertEquals("https://upload.wikimedia.org/wikipedia/commons/2/24/Mozart_-_Eine_kleine_Nachtmusik_-_1._Allegro.ogg", result.getResultList().get(0).getAudioUrl());
            assertEquals(Long.valueOf(1), result.getTotalResultCount());
        } catch (RateLimitedException e) {
            // the Openverse quota is counted per IP: 100 requests/minute and 10,000/day with credentials, but only
            // 20/minute and 200/day anonymously, and that budget is shared with everyone behind the same egress
            // address. Either can be spent through no fault of ours, so skip rather than fail the build here --
            // every other HTTP status still fails loudly, and now says what it was
            Assume.assumeNoException("Openverse rate limit exceeded", e);
        }
    }

    @Test
    public void testOpenverseSearcherInvalidKey() throws SearcherException {
        try {
            var openverseSearcher = new OpenverseAudioSearcher("invalid", "invalid");
            openverseSearcher.search("mozart nachtmusik allegro", 10);
            fail();
        } catch (SearcherException e) {
            assertEquals("HTTP status 401 from token endpoint: {\"error\":\"invalid_client\"}", e.getMessage());
        }
    }

}
