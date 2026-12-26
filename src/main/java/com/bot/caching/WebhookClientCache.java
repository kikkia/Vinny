package com.bot.caching;

import club.minnced.discord.webhook.WebhookClient;
import com.bot.metrics.MetricsManager;
import com.bot.utils.Logger;

public class WebhookClientCache {
    private static final int DEFAULT_MAX_SIZE = 1000;
    private static final int DEFAULT_CACHE_CHECK_INTERVAL = 300;   // 5 min
    private static final int DEFAULT_CACHE_OBJECT_LIFETIME = 3600; // 1 hour
    private static final int DEFAULT_MAX_TOTAL_LIFETIME = 7200;    // 2 hours

    private final Logger logger;

    private static WebhookClientCache instance;
    private final CustomWebhookCache cache;
    private final int MAX_SIZE;
    private final int CACHE_OBJECT_LIFETIME;
    private final int CACHE_CHECK_INTERVAL;
    private final int MAX_TOTAL_LIFETIME;

    public static WebhookClientCache getInstance() {
        if (instance == null) {
            instance = new WebhookClientCache();
        }
        return instance;
    }

    private WebhookClientCache() {
        this(
                DEFAULT_MAX_SIZE,
                DEFAULT_CACHE_OBJECT_LIFETIME,
                DEFAULT_CACHE_CHECK_INTERVAL,
                DEFAULT_MAX_TOTAL_LIFETIME,
                MetricsManager.Companion.getInstance()
        );
    }

    public WebhookClientCache(int maxSize, int maxIdleSeconds, int checkIntervalSeconds, int maxTotalSeconds, MetricsManager metricsManager) {
        this.MAX_SIZE = maxSize;
        this.CACHE_OBJECT_LIFETIME = maxIdleSeconds;
        this.CACHE_CHECK_INTERVAL = checkIntervalSeconds;
        this.MAX_TOTAL_LIFETIME = maxTotalSeconds;

        this.logger = new Logger(this.getClass().getName());
        this.cache = new CustomWebhookCache("webhook", MAX_SIZE, CACHE_OBJECT_LIFETIME, CACHE_CHECK_INTERVAL, MAX_TOTAL_LIFETIME, metricsManager);
    }

    public void put(String key, WebhookClient value) {
        cache.put(key, value);
    }

    public WebhookClient get(String key) {
        return cache.get(key);
    }

    public void remove(String key) {
        cache.remove(key);
    }

    public void removeAll() {
        cache.removeAll();
    }

    public int getSize() {
        return cache.size();
    }

    public int getCacheCheckIntervalSeconds() {
        return CACHE_CHECK_INTERVAL;
    }

    public int getCacheObjectLifetimeSeconds() {
        return CACHE_OBJECT_LIFETIME;
    }

    public int getMaxTotalLifetimeSeconds() {
        return MAX_TOTAL_LIFETIME;
    }

    public class CustomWebhookCache extends Cache<WebhookClient> {

        CustomWebhookCache(String name, int max, int maxIdleLifetime, int cleanupInterval, int maxTotalLifetime, MetricsManager metricsManager) {
            super(name, max, maxIdleLifetime, cleanupInterval, maxTotalLifetime, metricsManager);
        }

        @Override
        protected void onEvicted(String key, WebhookClient value) {
            if (value == null) {
                return;
            }
            try {
                value.close();
            } catch (Exception e) {
                logger.warning("Exception closing evicted webhook client for key " + key, e);
            }
        }
    }
}