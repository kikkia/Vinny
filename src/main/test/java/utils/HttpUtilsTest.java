package utils;

import com.bot.exceptions.InvalidInputException;
import com.bot.utils.HttpUtils;
import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class HttpUtilsTest {

    @Test
    public void testDirectYoutubeChannelIdAndChannelUrl() throws Exception {
        String channelId = "UCXuqSBlHAE6Xw-yeJA0Tunw";
        assertEquals(channelId, HttpUtils.getYoutubeIdForChannelUrl(channelId));
        assertEquals(channelId, HttpUtils.getYoutubeIdForChannelUrl("https://www.youtube.com/channel/" + channelId));
        assertEquals(channelId, HttpUtils.getYoutubeIdForChannelUrl("youtube.com/channel/" + channelId + "/videos"));
    }

    @Test
    public void testNormalizeYoutubeUrl() throws Exception {
        assertEquals("https://www.youtube.com/@LinusTechTips", HttpUtils.normalizeYoutubeUrl("@LinusTechTips"));
        assertEquals("https://www.youtube.com/@LinusTechTips", HttpUtils.normalizeYoutubeUrl("www.youtube.com/@LinusTechTips"));
        assertEquals("https://www.youtube.com/c/SomeChannel", HttpUtils.normalizeYoutubeUrl("https://www.youtube.com/c/SomeChannel"));
    }

    @Test(expected = InvalidInputException.class)
    public void testInvalidYoutubeUrlThrows() throws Exception {
        HttpUtils.normalizeYoutubeUrl("https://example.com/@someone");
    }

    @Test
    public void testExtractYoutubeChannelIdFromHtml() {
        String metaHtml = "<html><head><meta itemprop=\"identifier\" content=\"UCXuqSBlHAE6Xw-yeJA0Tunw\"></head></html>";
        assertEquals("UCXuqSBlHAE6Xw-yeJA0Tunw", HttpUtils.extractYoutubeChannelIdFromHtml(metaHtml));

        String canonicalHtml = "<html><head><link rel=\"canonical\" href=\"https://www.youtube.com/channel/UCXuqSBlHAE6Xw-yeJA0Tunw\"></head></html>";
        assertEquals("UCXuqSBlHAE6Xw-yeJA0Tunw", HttpUtils.extractYoutubeChannelIdFromHtml(canonicalHtml));

        String jsonHtml = "{\"channelMetadataRenderer\":{\"externalId\":\"UCXuqSBlHAE6Xw-yeJA0Tunw\"}}";
        assertEquals("UCXuqSBlHAE6Xw-yeJA0Tunw", HttpUtils.extractYoutubeChannelIdFromHtml(jsonHtml));

        assertNull(HttpUtils.extractYoutubeChannelIdFromHtml("<html><body>No id</body></html>"));
    }

    @Test
    public void testSanitizeWebhookContentTruncatesAndReplacesAtAndHandlesBlank() {
        String longPhrase = "a".repeat(2500);
        String truncated = HttpUtils.sanitizeWebhookContent(longPhrase);
        assertEquals(2000, truncated.length());
        assertTrue(truncated.endsWith("..."));

        assertEquals("hello (at)everyone", HttpUtils.sanitizeWebhookContent("hello @everyone"));
        assertEquals("...", HttpUtils.sanitizeWebhookContent("   "));
        assertEquals("...", HttpUtils.sanitizeWebhookContent(null));
        assertEquals("héllo 🚀", HttpUtils.sanitizeWebhookContent("héllo 🚀"));
    }

    @Test
    public void testSanitizeWebhookUsernameHandlesForbiddenAndLengthLimits() {
        assertEquals("Vinny", HttpUtils.sanitizeWebhookUsername("Clyde"));
        assertEquals("Vinny", HttpUtils.sanitizeWebhookUsername("cLyDe"));
        assertEquals("Admin", HttpUtils.sanitizeWebhookUsername("Discord Admin"));
        assertEquals("Vinny", HttpUtils.sanitizeWebhookUsername("a"));
        assertEquals("Vinny", HttpUtils.sanitizeWebhookUsername(null));
        assertEquals("Vinny", HttpUtils.sanitizeWebhookUsername("```"));

        String longName = "n".repeat(100);
        assertEquals(80, HttpUtils.sanitizeWebhookUsername(longName).length());
    }

    @Test
    public void testBuildCommentWebhookPayloadProducesValidSanitizedJson() {
        JSONObject payload = HttpUtils.buildCommentWebhookPayload(
                "hi @user " + "🚀".repeat(5) + " " + "x".repeat(2100),
                "Discord Clyde Bot",
                "https://cdn.example.com/avatar.png"
        );
        assertEquals("Bot", payload.getString("username"));
        assertEquals("https://cdn.example.com/avatar.png", payload.getString("avatar_url"));
        assertTrue(payload.getString("content").length() <= 2000);
        assertFalse(payload.getString("content").contains("@"));
        assertTrue(payload.getString("content").contains("🚀"));
    }
}
