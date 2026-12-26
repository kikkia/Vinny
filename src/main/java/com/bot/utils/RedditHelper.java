package com.bot.utils;

import com.bot.RedditConnection;
import com.bot.caching.SubredditCache;
import com.bot.exceptions.RedditRateLimitException;
import com.bot.exceptions.newstyle.NSFWNotAllowedException;
import com.jagrosh.jdautilities.command.CommandEvent;
import com.squareup.moshi.JsonDataException;
import net.dean.jraw.ApiException;
import net.dean.jraw.Endpoint;
import net.dean.jraw.NoSuchSubredditException;
import net.dean.jraw.RedditClient;
import net.dean.jraw.http.HttpResponse;
import net.dean.jraw.http.NetworkException;
import net.dean.jraw.models.Listing;
import net.dean.jraw.models.Submission;
import net.dean.jraw.models.SubredditSort;
import net.dean.jraw.models.TimePeriod;
import net.dean.jraw.pagination.DefaultPaginator;
import net.dean.jraw.references.SubredditReference;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.entities.emoji.Emoji;
import okhttp3.MediaType;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

public class RedditHelper {

    private static final Random random = new Random(System.currentTimeMillis());
    private static final Semaphore limiter = new Semaphore(3, true);
    private static final long NSFW_CACHE_TTL_MS = TimeUnit.MINUTES.toMillis(30);
    private static final int NSFW_CACHE_MAX_SIZE = 2000;
    private static final ConcurrentHashMap<String, NsfwCacheEntry> nsfwCache = new ConcurrentHashMap<>();

    private record NsfwCacheEntry(boolean nsfw, long expiresAtMs) {}

    public static String buildCacheKey(SubredditSort sortType, TimePeriod timePeriod, String subredditName) {
        String periodPart = timePeriod != null ? timePeriod.name() : "NONE";
        return sortType.name() + ":" + periodPart + ":" + subredditName.toLowerCase(Locale.ROOT);
    }

    public static void clearNsfwCache() {
        nsfwCache.clear();
    }

    public static void getRandomSubmissionAndSend(RedditConnection redditConnection,
                                                  CommandEvent commandEvent,
                                                  SubredditSort sortType,
                                                  TimePeriod timePeriod,
                                                  int limit,
                                                  boolean isChannelNSFW,
                                                  String subredditName) throws Exception {

        getRandomSubmissionAndSend(redditConnection,
                commandEvent,
                sortType,
                timePeriod,
                limit,
                isChannelNSFW,
                false,
                subredditName);
    }

    public static String getRandomSubmission(SubredditSort sortType,
                                             TimePeriod timePeriod,
                                             String subredditName,
                                             boolean isNsfwAllowed) throws Exception {

        RedditClient client = RedditConnection.getInstance().client;
        SubredditReference subreddit = client.subreddit(subredditName);

        if (!isNsfwAllowed && isSubredditNsfw(client, subredditName)) {
            throw new NSFWNotAllowedException("NSFW_NOT_ALLOWED_EXCEPTION");
        }

        SubredditCache cache = SubredditCache.getInstance();
        String cacheKey = buildCacheKey(sortType, timePeriod, subredditName);
        List<Listing<Submission>> submissions = cache.get(cacheKey);
        if (submissions == null) {
            boolean acquired = false;
            try {
                acquired = limiter.tryAcquire(10, TimeUnit.SECONDS);
                if (acquired) {
                    submissions = cache.get(cacheKey);
                    if (submissions == null) {
                        DefaultPaginator<Submission> paginator = subreddit
                                .posts()
                                .limit(150)
                                .timePeriod(timePeriod)
                                .sorting(sortType)
                                .build();

                        submissions = executeWithAuthRetry(client, () -> paginator.accumulate(1));
                        cache.put(cacheKey, submissions);
                    }
                } else {
                    throw new RedditRateLimitException("Reddit API access is currently rate-limited. Please try again later.");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RedditRateLimitException("Request was interrupted while waiting for Reddit API access");
            } finally {
                if (acquired) {
                    limiter.release();
                }
            }
        }

        if (submissions == null || submissions.isEmpty()) {
            throw new NoSuchSubredditException(subredditName, null);
        }
        Listing<Submission> page = submissions.get(0); // Get the only page
        Submission submission = getRandomSubmission(page, false, isNsfwAllowed);// Get random child post from the page
        if (submission == null) {
            throw new NoSuchSubredditException(subredditName, null);
        }
        return submission.getUrl().contains("redgifs") ? "https://vinny-fxreddit.kikkia.workers.dev/" + submission.getId() :
                "https://rxddit.com/" + submission.getId();
    }

    public static void getRandomSubmissionAndSend(RedditConnection redditConnection,
                                                  CommandEvent commandEvent,
                                                  SubredditSort sortType,
                                                  TimePeriod timePeriod,
                                                  int limit,
                                                  boolean isChannelNSFW,
                                                  boolean postOnly,
                                                  String subredditName) throws Exception {
        // If the subreddit name contains an invalid character throw a error response
        if (!subredditName.matches("^[^<>@!#$%^&*() ,.=+;]+$")) {
            commandEvent.reply(commandEvent.getClient().getError() + " Invalid subreddit. Please ensure you are using only the name with no symbols.");
            return;
        }

        SubredditReference subreddit = redditConnection.client
                .subreddit(subredditName);

        if (!isChannelNSFW && isSubredditNsfw(redditConnection.client, subredditName)) {
            commandEvent.reply(commandEvent.getClient().getWarning() + " NSFW subreddit detected and NSFW is not enabled on this channel. " +
                    "Please make sure that nsfw is enabled in the discord channel settings");
            return;
        }

        SubredditCache cache = SubredditCache.getInstance();
        String cacheKey = buildCacheKey(sortType, timePeriod, subredditName);
        List<Listing<Submission>> submissions = cache.get(cacheKey);
        if (submissions == null) {
            boolean acquired = false;
            try {
                acquired = limiter.tryAcquire(10, TimeUnit.SECONDS);
                if (acquired) {
                    submissions = cache.get(cacheKey);
                    if (submissions == null) {
                        DefaultPaginator<Submission> paginator = subreddit
                                .posts()
                                .limit(limit)
                                .timePeriod(timePeriod)
                                .sorting(sortType)
                                .build();

                        submissions = executeWithAuthRetry(redditConnection.client, () -> paginator.accumulate(1));
                        cache.put(cacheKey, submissions);
                    }
                } else {
                    throw new RedditRateLimitException("Reddit API access is currently rate-limited. Please try again later.");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RedditRateLimitException("Request was interrupted while waiting for Reddit API access");
            } finally {
                if (acquired) {
                    limiter.release();
                }
            }
        }

        if (submissions == null || submissions.isEmpty()) {
            throw new NoSuchSubredditException(subredditName, null);
        }
        Listing<Submission> page = submissions.get(0); // Get the only page
        Submission submission = getRandomSubmission(page, false, isChannelNSFW);// Get random child post from the page
        if (submission == null) {
            throw new NoSuchSubredditException(subredditName, null);
        }

        String buttonId = "refresh-reddit-" + subredditName + "-" + sortType.name() + "-" + timePeriod.name();
        Button refreshButton = Button.primary(buttonId, Emoji.fromUnicode("\uD83D\uDD04"));
        String url = submission.getUrl().contains("redgifs") ? "https://vinny-fxreddit.kikkia.workers.dev/" + submission.getId() :
                "https://rxddit.com/" + submission.getId();
        commandEvent.getChannel().sendMessage(url).addComponents(ActionRow.of(refreshButton)).queue();
    }

    private static Submission getRandomSubmission(Listing<Submission> submissions, boolean stickyAllowed) {
        return getRandomSubmission(submissions, stickyAllowed, true);
    }

    private static Submission getRandomSubmission(Listing<Submission> submissions, boolean stickyAllowed, boolean nsfwAllowed) {
        if (submissions.getChildren().isEmpty()) {
            return null;
        }

        Submission toReturn = submissions.getChildren().get(random.nextInt(submissions.getChildren().size()));

        if (!stickyAllowed && toReturn.isStickied()) {
            int tries = 1;
            while (toReturn.isStickied() && tries < 10) {
                toReturn = submissions.getChildren().get(random.nextInt(submissions.getChildren().size()));
                tries++;
            }
        }
        if (toReturn.isNsfw() && !nsfwAllowed) {
            // Submission is nsfw but sub is not. Try 10 times to find non nsfw-post
            int tries = 1;
            while (toReturn.isNsfw() && tries < 10) {
                toReturn = submissions.getChildren().get(random.nextInt(submissions.getChildren().size()));
                tries++;
            }
            if (toReturn.isNsfw()) {
                throw new NSFWNotAllowedException("NSFW_NOT_ALLOWED_EXCEPTION");
            }
        }
        return toReturn;
    }

    public static String getRandomCopyPasta(RedditConnection redditConnection) {
        String subredditName = "copypasta";
        SubredditReference subreddit = redditConnection.client
                .subreddit(subredditName);

        SubredditSort sortType = SubredditSort.TOP;
        DefaultPaginator<Submission> paginator = subreddit
                .posts()
                .limit(1000)
                .timePeriod(TimePeriod.ALL)
                .sorting(sortType)
                .build();

        SubredditCache cache = SubredditCache.getInstance();
        String cacheKey = buildCacheKey(sortType, TimePeriod.ALL, subredditName);
        List<Listing<Submission>> submissions = cache.get(cacheKey);

        if (submissions == null) {
            submissions = executeWithAuthRetry(redditConnection.client, () -> paginator.accumulate(1));
            cache.put(cacheKey, submissions);
        }

        if (submissions == null || submissions.isEmpty()) {
            throw new NoSuchSubredditException(subredditName, null);
        }
        Listing<Submission> page = submissions.get(0); // Get the only page
        Submission submission = getRandomSubmission(page, false);// Get random child post from the page
        if (submission == null) {
            throw new NoSuchSubredditException(subredditName, null);
        }
        return submission.getSelfText();
    }

    public static <T> T executeWithAuthRetry(RedditClient client, Supplier<T> action) {
        return executeWithAuthRetry(
                client,
                action,
                () -> RedditConnection.ensureFreshToken(client),
                () -> RedditConnection.forceRenewIfCooldownElapsed(client)
        );
    }

    public static <T> T executeWithAuthRetry(RedditClient client,
                                             Supplier<T> action,
                                             BooleanSupplier proactiveRenewer,
                                             BooleanSupplier forcedRenewer) {
        proactiveRenewer.getAsBoolean();
        try {
            return action.get();
        } catch (JsonDataException e) {
            if (!isUnauthorizedJsonError(e)) {
                throw e;
            }
            if (forcedRenewer.getAsBoolean()) {
                try {
                    return action.get();
                } catch (JsonDataException retryEx) {
                    if (isUnauthorizedJsonError(retryEx)) {
                        throw buildUnauthorizedApiException();
                    }
                    throw retryEx;
                }
            }
            throw buildUnauthorizedApiException();
        }
    }

    private static ApiException buildUnauthorizedApiException() {
        Response raw = new Response.Builder()
                .request(new Request.Builder().url("https://oauth.reddit.com/").build())
                .protocol(Protocol.HTTP_1_1)
                .code(403)
                .message("Forbidden")
                .body(ResponseBody.create("{\"reason\":\"UNAUTHORIZED\"}", MediaType.get("application/json")))
                .build();
        try {
            HttpResponse httpResponse = new HttpResponse(raw);
            httpResponse.getBody();
            return new ApiException(
                    "403",
                    "Subreddit is private, quarantined, or unauthorized",
                    Collections.emptyList(),
                    new NetworkException(httpResponse)
            );
        } finally {
            raw.close();
        }
    }

    private static boolean isUnauthorizedJsonError(Throwable error) {
        Throwable current = error;
        while (current != null) {
            String msg = current.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase(Locale.ROOT);
                if (lower.contains("unauthorized") || msg.contains("Expected NUMBER")) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    public static boolean isSubredditNsfw(RedditClient client, String subredditName) {
        return isSubredditNsfw(client, subredditName, System::currentTimeMillis);
    }

    public static boolean isSubredditNsfw(RedditClient client, String subredditName, LongSupplier clock) {
        String key = subredditName.toLowerCase(Locale.ROOT);
        long now = clock.getAsLong();
        NsfwCacheEntry cached = nsfwCache.get(key);
        if (cached != null && cached.expiresAtMs() > now) {
            return cached.nsfw();
        }

        boolean nsfw = executeWithAuthRetry(client, () -> {
            HttpResponse response = client.request(
                    client.requestStub().endpoint(Endpoint.GET_SUBREDDIT_ABOUT, subredditName).build()
            );
            return parseSubredditNsfwFromAboutJson(subredditName, response.getBody());
        });

        if (nsfwCache.size() >= NSFW_CACHE_MAX_SIZE) {
            nsfwCache.clear();
        }
        nsfwCache.put(key, new NsfwCacheEntry(nsfw, clock.getAsLong() + NSFW_CACHE_TTL_MS));
        return nsfw;
    }

    public static boolean parseSubredditNsfwFromAboutJson(String subredditName, String body) {
        try {
            JSONObject root = new JSONObject(body);
            if (!"t5".equals(root.optString("kind"))) {
                throw new NoSuchSubredditException(subredditName, null);
            }
            JSONObject data = root.optJSONObject("data");
            if (data == null) {
                throw new NoSuchSubredditException(subredditName, null);
            }
            return data.optBoolean("over18", false);
        } catch (JSONException e) {
            throw new NoSuchSubredditException(subredditName, e);
        }
    }
}
