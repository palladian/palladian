package ws.palladian.retrieval.search.images;

import org.junit.Test;
import ws.palladian.helper.io.FileHelper;
import ws.palladian.helper.io.ResourceHelper;
import ws.palladian.persistence.json.JsonObject;
import ws.palladian.retrieval.resources.WebImage;

import java.util.List;

import static org.junit.Assert.assertEquals;

public class KlipySearcherTest {
    private static JsonObject fixture() throws Exception {
        return new JsonObject(FileHelper.readFileToString(ResourceHelper.getResourceFile("/apiresponse/klipyResponse.json")));
    }

    @Test
    public void testParseReturnsMediumGifs() throws Exception {
        List<WebImage> results = KlipySearcher.parse(fixture(), 10);
        assertEquals(3, results.size());

        WebImage dog = results.get(0);
        assertEquals("Happy Dog", dog.getTitle());
        assertEquals("https://static.klipy.com/ii/a/md-dog.gif", dog.getImageUrl());
        assertEquals("https://static.klipy.com/ii/a/md-dog.gif", dog.getUrl());
        assertEquals(640, dog.getWidth());
        assertEquals(610, dog.getHeight());

        assertEquals("https://static.klipy.com/ii/c/md-pizza.gif", results.get(2).getImageUrl());
    }

    @Test
    public void testParseFallsBackToHdWithoutMediumGif() throws Exception {
        WebImage cat = KlipySearcher.parse(fixture(), 10).get(1);
        assertEquals("https://static.klipy.com/ii/b/hd-cat.gif", cat.getImageUrl());
        assertEquals(415, cat.getWidth());
        assertEquals(498, cat.getHeight());
    }

    @Test
    public void testParseRespectsResultCount() throws Exception {
        assertEquals(2, KlipySearcher.parse(fixture(), 2).size());
    }
}
