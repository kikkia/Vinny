package utils;

import com.bot.RedditConnection;
import com.bot.utils.RedditHelper;
import com.squareup.moshi.JsonDataException;
import net.dean.jraw.ApiException;
import net.dean.jraw.NoSuchSubredditException;
import net.dean.jraw.RedditClient;
import net.dean.jraw.http.HttpRequest;
import net.dean.jraw.http.HttpResponse;
import net.dean.jraw.http.NetworkAdapter;
import net.dean.jraw.models.OAuthData;
import net.dean.jraw.models.SubredditSort;
import net.dean.jraw.models.TimePeriod;
import net.dean.jraw.oauth.AuthManager;
import okhttp3.MediaType;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.BufferedSource;
import org.junit.Before;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class RedditHelperTest {

    @Before
    public void setUp() {
        RedditHelper.clearNsfwCache();
        RedditConnection.resetRenewCooldownForTests();
    }

    @Test
    public void testParseSubredditNsfwHandlesOtherSubmissionType() {
        String meIrlJson = "{\"kind\":\"t5\",\"data\":{\"display_name\":\"me_irl\",\"submission_type\":\"other\",\"over18\":false}}";
        assertFalse(RedditHelper.parseSubredditNsfwFromAboutJson("me_irl", meIrlJson));

        String nsfwJson = "{\"kind\":\"t5\",\"data\":{\"display_name\":\"testnsfw\",\"submission_type\":\"other\",\"over18\":true}}";
        assertTrue(RedditHelper.parseSubredditNsfwFromAboutJson("testnsfw", nsfwJson));
    }

    @Test(expected = NoSuchSubredditException.class)
    public void testParseSubredditNsfwThrowsForMissingSubredditListing() {
        String missingJson = "{\"kind\":\"Listing\",\"data\":{\"children\":[]}}";
        RedditHelper.parseSubredditNsfwFromAboutJson("doesnotexist_12345", missingJson);
    }

    @Test(expected = NoSuchSubredditException.class)
    public void testParseSubredditNsfwThrowsForMalformedJson() {
        RedditHelper.parseSubredditNsfwFromAboutJson("bad", "<html>not json</html>");
    }

    @Test
    public void testBuildCacheKeyIncludesSortPeriodAndLowercasedSubreddit() {
        String key1 = RedditHelper.buildCacheKey(SubredditSort.TOP, TimePeriod.WEEK, "Pics");
        String key2 = RedditHelper.buildCacheKey(SubredditSort.TOP, TimePeriod.WEEK, "pics");
        String key3 = RedditHelper.buildCacheKey(SubredditSort.TOP, TimePeriod.MONTH, "pics");
        String key4 = RedditHelper.buildCacheKey(SubredditSort.HOT, TimePeriod.WEEK, "pics");

        assertEquals("TOP:WEEK:pics", key1);
        assertEquals(key1, key2);
        assertFalse(key1.equals(key3));
        assertFalse(key1.equals(key4));
    }

    @Test
    public void testIsSubredditNsfwCachesWithinTtlRefreshesOnExpiryAndDoesNotCacheErrors() {
        RedditClient client = mock(RedditClient.class);
        AuthManager authManager = mock(AuthManager.class);
        HttpRequest.Builder stubBuilder = new HttpRequest.Builder().url("https://oauth.reddit.com/r/pics/about");
        HttpResponse nsfwResponse = mock(HttpResponse.class);
        when(nsfwResponse.getBody()).thenReturn("{\"kind\":\"t5\",\"data\":{\"over18\":true}}");

        when(client.getAuthManager()).thenReturn(authManager);
        when(authManager.canRenew()).thenReturn(false);
        when(client.requestStub()).thenReturn(
                new HttpRequest.Builder().url("https://oauth.reddit.com/r/pics/about"),
                new HttpRequest.Builder().url("https://oauth.reddit.com/r/pics/about"),
                new HttpRequest.Builder().url("https://oauth.reddit.com/r/pics/about"),
                stubBuilder
        );
        when(client.request(any(HttpRequest.class)))
                .thenReturn(nsfwResponse)
                .thenThrow(new RuntimeException("transient failure"))
                .thenReturn(nsfwResponse);

        AtomicLong now = new AtomicLong(1_000_000L);
        assertTrue(RedditHelper.isSubredditNsfw(client, "Pics", now::get));
        // Cached hit with different case
        assertTrue(RedditHelper.isSubredditNsfw(client, "pics", now::get));
        verify(client, times(1)).request(any(HttpRequest.class));

        // After TTL expires, exception is thrown and NOT cached
        now.addAndGet(TimeUnit.MINUTES.toMillis(31));
        try {
            RedditHelper.isSubredditNsfw(client, "pics", now::get);
            fail("Expected transient failure");
        } catch (RuntimeException expected) {
            assertEquals("transient failure", expected.getMessage());
        }

        // Subsequent call retries instead of using stale or cached error
        assertTrue(RedditHelper.isSubredditNsfw(client, "pics", now::get));
        verify(client, times(3)).request(any(HttpRequest.class));
    }

    @Test
    public void testExecuteWithAuthRetryTranslatesUnauthorizedJsonDataExceptionAndRetries() {
        RedditClient client = mock(RedditClient.class);
        AtomicInteger attempts = new AtomicInteger(0);
        AtomicInteger renewals = new AtomicInteger(0);

        String result = RedditHelper.executeWithAuthRetry(
                client,
                () -> {
                    if (attempts.getAndIncrement() == 0) {
                        throw new JsonDataException("Expected NUMBER but was {reason=UNAUTHORIZED}");
                    }
                    return "ok";
                },
                () -> false,
                () -> {
                    renewals.incrementAndGet();
                    return true;
                }
        );
        assertEquals("ok", result);
        assertEquals(2, attempts.get());
        assertEquals(1, renewals.get());

        // When retry also fails with UNAUTHORIZED JsonDataException, translate to ApiException("403")
        try {
            RedditHelper.executeWithAuthRetry(
                    client,
                    () -> {
                        throw new JsonDataException("Expected NUMBER but was {reason=UNAUTHORIZED}");
                    },
                    () -> false,
                    () -> true
            );
            fail("Expected ApiException");
        } catch (ApiException e) {
            assertEquals("403", e.getCode());
        }
    }

    @Test
    public void testClosingNetworkAdapterClosesRawResponseAndCachesBody() {
        assertBodyClosedAndReadable(200, "{\"ok\":true}");
        assertBodyClosedAndReadable(500, "<html>error</html>");
    }

    private void assertBodyClosedAndReadable(int code, String payload) {
        AtomicBoolean closed = new AtomicBoolean(false);
        byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
        ResponseBody trackingBody = new ResponseBody() {
            @Override
            public MediaType contentType() {
                return MediaType.parse("application/json");
            }

            @Override
            public long contentLength() {
                return bytes.length;
            }

            @Override
            public BufferedSource source() {
                return new Buffer().write(bytes);
            }

            @Override
            public void close() {
                closed.set(true);
                super.close();
            }
        };

        Response raw = new Response.Builder()
                .request(new Request.Builder().url("https://oauth.reddit.com/test").build())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("test")
                .body(trackingBody)
                .build();

        NetworkAdapter delegate = mock(NetworkAdapter.class);
        HttpRequest req = new HttpRequest.Builder().url("https://oauth.reddit.com/test").build();
        when(delegate.execute(req)).thenReturn(new HttpResponse(raw));

        RedditConnection.ClosingNetworkAdapter adapter = new RedditConnection.ClosingNetworkAdapter(delegate);
        HttpResponse res = adapter.execute(req);

        assertTrue("Expected raw OkHttp Response body to be closed for status " + code, closed.get());
        assertEquals(payload, res.getBody());
    }

    @Test
    public void testEnsureFreshTokenRenewsWithinBufferAndSkipsWhenFresh() {
        RedditClient client = mock(RedditClient.class);
        AuthManager authManager = mock(AuthManager.class);
        OAuthData expiringSoon = mock(OAuthData.class);
        OAuthData fresh = mock(OAuthData.class);

        long nowMs = 1_000_000L;
        when(expiringSoon.getExpiration()).thenReturn(new Date(nowMs + 30_000L));
        when(fresh.getExpiration()).thenReturn(new Date(nowMs + 300_000L));

        when(client.getAuthManager()).thenReturn(authManager);
        when(authManager.canRenew()).thenReturn(true);
        when(authManager.needsRenewing()).thenReturn(false);

        when(authManager.getCurrent()).thenReturn(fresh);
        assertFalse(RedditConnection.ensureFreshToken(client, 60_000L, nowMs));
        verify(authManager, times(0)).renew();

        when(authManager.getCurrent()).thenReturn(expiringSoon);
        assertTrue(RedditConnection.ensureFreshToken(client, 60_000L, nowMs));
        verify(authManager, times(1)).renew();
    }
}
