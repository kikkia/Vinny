package com.bot.caching;

import com.bot.metrics.MetricsManager;
import com.bot.utils.Logger;

import java.util.ArrayList;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * This is an in-memory cache for caching any type of objects. This can be used to cache things that may take a while to
 * get/make or are very commonly used.
 * TODO: Eventually we should shift this off to something like redis.
 */
public class Cache<V> {
    private final Logger LOGGER = new Logger(this.getClass().getName());

    protected final ConcurrentHashMap cacheMap;
    private final MetricsManager metricsManager;
    private final String name;
    private final int maxIdleLifetime;
    private final int maxTotalLifetime; // Default 10 Mins, JDA caching does timeout eventually, we want to refresh this before it craps out
    private final int maxSize;
    private final int cleanupInterval;
    private final ScheduledExecutorService executorService;

    protected Cache(String name, int max, int maxIdleLifetime, int cleanupInterval) {
        this(name, max, maxIdleLifetime, cleanupInterval, 600, MetricsManager.Companion.getInstance());
    }

    protected Cache(String name, int max, int maxIdleLifetime, int cleanupInterval, int maxTotalLifetime, MetricsManager metricsManager) {
        this.maxIdleLifetime = maxIdleLifetime;
        this.maxTotalLifetime = maxTotalLifetime;
        this.maxSize = max;
        this.cleanupInterval = cleanupInterval;

        this.name = name;
        this.cacheMap = new ConcurrentHashMap<>(Math.max(maxSize, 16));
        this.metricsManager = metricsManager;

        ThreadFactory threadFactory = runnable -> {
            Thread thread = new Thread(runnable, "cache-cleanup-" + name);
            thread.setDaemon(true);
            return thread;
        };
        this.executorService = new ScheduledThreadPoolExecutor(1, threadFactory);

        // Starts a thread that will cleanup the cache every CHECK_INTERVAL seconds
        if (this.maxIdleLifetime > 0 && this.cleanupInterval > 0) {
            executorService.scheduleAtFixedRate(this::cleanup, cleanupInterval, cleanupInterval, TimeUnit.SECONDS);
        }
        LOGGER.info(name + " cache initialized");
    }

    protected void onEvicted(String key, V value) {
    }

    @SuppressWarnings("unchecked")
    public void put(String key, V value) {
        CacheObject<V> previous = (CacheObject<V>) cacheMap.put(key, new CacheObject<>(value));
        if (previous != null && previous.value != value) {
            onEvicted(key, previous.value);
        }
        if (maxSize > 0 && cacheMap.size() > maxSize) {
            cleanup();
            while (cacheMap.size() > maxSize) {
                String oldestKey = null;
                long oldestAccess = Long.MAX_VALUE;
                for (Object entryKey : cacheMap.keySet()) {
                    CacheObject<V> candidate = (CacheObject<V>) cacheMap.get(entryKey);
                    if (candidate != null && candidate.lastAccessed < oldestAccess) {
                        oldestAccess = candidate.lastAccessed;
                        oldestKey = (String) entryKey;
                    }
                }
                if (oldestKey == null) {
                    break;
                }
                removeEntity(oldestKey);
            }
        }
    }

    @SuppressWarnings("unchecked")
    public V get(String key) {
        CacheObject<V> cacheObject = (CacheObject<V>) cacheMap.get(key);

        try {
            if (cacheObject == null) {
                if (metricsManager != null) {
                    metricsManager.markCacheMiss(name);
                }
                return null;
            } else {
                if (metricsManager != null) {
                    metricsManager.markCacheHit(name);
                }
                cacheObject.lastAccessed = System.currentTimeMillis();
                return cacheObject.value;
            }
        } finally {
            if (metricsManager != null) {
                metricsManager.updateCacheSize(name, cacheMap.size());
            }
        }
    }

    public void remove(String key) {
        removeEntity(key);
    }

    @SuppressWarnings("unchecked")
    public void removeAll() {
        for (Object key : new ArrayList<>(cacheMap.keySet())) {
            removeEntity((String) key);
        }
    }

    public int size() {
        synchronized (cacheMap) {
            return cacheMap.size();
        }
    }

    @SuppressWarnings("unchecked")
    public void cleanup() {
        try {
            long now = System.currentTimeMillis();
            ArrayList<String> deleteKeys = new ArrayList<>();

            for (Object key : cacheMap.keySet()) {
                CacheObject<V> cacheObject = (CacheObject<V>) cacheMap.get(key);

                if (cacheObject != null
                        && ((maxIdleLifetime > 0 && now > ((maxIdleLifetime * 1000L) + cacheObject.lastAccessed))
                        || (maxTotalLifetime > 0 && now > (maxTotalLifetime * 1000L) + cacheObject.addedTime))) {
                    deleteKeys.add((String) key);
                }
            }

            for (String deleteKey : deleteKeys) {
                removeEntity(deleteKey);
            }
        } catch (Throwable t) {
            LOGGER.warning("Exception during cache cleanup for " + name, t instanceof Exception ? (Exception) t : null);
        }
    }

    @SuppressWarnings("unchecked")
    protected void removeEntity(String key) {
        CacheObject<V> removed = (CacheObject<V>) cacheMap.remove(key);
        if (removed != null) {
            onEvicted(key, removed.value);
        }
    }
}
