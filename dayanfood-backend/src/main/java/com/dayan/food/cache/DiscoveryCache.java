package com.dayan.food.cache;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/** Bounded public-only cache. It never stores session or private account data. */
@Component
public class DiscoveryCache {

    private final DiscoveryVersion versions;
    private final boolean enabled;
    private final Semaphore requests;
    private final Semaphore origin;
    private final long originWaitMs;
    private final Map<String, Entry> cache = new LinkedHashMap<>(256, 0.75f, true);
    private final ConcurrentHashMap<String, CompletableFuture<Object>> inflight = new ConcurrentHashMap<>();

    private record Entry(long expires, Object value) {}

    @Autowired
    public DiscoveryCache(
            DiscoveryVersion versions,
            @Value("${app.discovery-cache.enabled:false}") boolean enabled,
            @Value("${app.discovery-cache.max-requests:128}") int maxRequests,
            @Value("${app.discovery-cache.max-origin:16}") int maxOrigin,
            @Value("${app.discovery-cache.origin-wait-ms:1000}") long originWaitMs
    ) {
        this.versions = versions;
        this.enabled = enabled;
        this.requests = new Semaphore(Math.max(1, maxRequests), true);
        this.origin = new Semaphore(Math.max(1, maxOrigin), true);
        this.originWaitMs = Math.max(50L, originWaitMs);
    }

    public DiscoveryCache(DiscoveryVersion versions, boolean enabled) {
        this(versions, enabled, 128, 16, 1000L);
    }

    public long version() {
        return versions.current();
    }

    public <T> T get(String query, boolean admitted, Supplier<T> loader) {
        if (!requests.tryAcquire()) {
            throw busy();
        }
        try {
            if (!enabled) {
                return loadDirect(loader);
            }
            return guarded(query, admitted, loader);
        } finally {
            requests.release();
        }
    }

    private <T> T loadDirect(Supplier<T> loader) {
        boolean acquired = false;
        try {
            if (!origin.tryAcquire(originWaitMs, TimeUnit.MILLISECONDS)) {
                throw busy();
            }
            acquired = true;
            return loader.get();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw busy();
        } finally {
            if (acquired) {
                origin.release();
            }
        }
    }

    private <T> T guarded(String query, boolean admitted, Supplier<T> loader) {
        for (int attempt = 0; attempt < 2; attempt++) {
            long version = versions.current();
            String key = version + ":" + digest(query);
            Entry entry = null;
            if (admitted) {
                synchronized (cache) {
                    entry = cache.get(key);
                }
            }
            if (entry != null && entry.expires() > System.nanoTime() && versions.current() == version) {
                @SuppressWarnings("unchecked")
                T hit = (T) entry.value();
                return hit;
            }
            T result = load(key, loader);
            if (versions.current() != version) {
                continue;
            }
            if (admitted) {
                synchronized (cache) {
                    cache.put(key, new Entry(System.nanoTime() + TimeUnit.SECONDS.toNanos(30), result));
                    while (cache.size() > 256) {
                        cache.remove(cache.keySet().iterator().next());
                    }
                }
            }
            return result;
        }
        throw new ResponseStatusException(HttpStatus.CONFLICT, "公开数据正在更新，请重试");
    }

    private <T> T load(String key, Supplier<T> loader) {
        CompletableFuture<Object> mine = new CompletableFuture<>();
        CompletableFuture<Object> existing = inflight.putIfAbsent(key, mine);
        if (existing != null) {
            try {
                @SuppressWarnings("unchecked")
                T result = (T) existing.get(2, TimeUnit.SECONDS);
                return result;
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw busy();
            } catch (ExecutionException ex) {
                if (ex.getCause() instanceof RuntimeException cause) {
                    throw cause;
                }
                throw busy();
            } catch (TimeoutException ex) {
                throw busy();
            }
        }
        boolean acquired = false;
        try {
            // Unique random queries cannot allocate unbounded waiters or cache entries.
            if (inflight.size() > 64 || !origin.tryAcquire(originWaitMs, TimeUnit.MILLISECONDS)) {
                throw busy();
            }
            acquired = true;
            T result = loader.get();
            mine.complete(result);
            return result;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            mine.completeExceptionally(ex);
            throw busy();
        } catch (RuntimeException | Error ex) {
            mine.completeExceptionally(ex);
            throw ex;
        } finally {
            if (acquired) {
                origin.release();
            }
            inflight.remove(key, mine);
        }
    }

    private String digest(String query) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(query.getBytes(StandardCharsets.UTF_8))
            );
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private ResponseStatusException busy() {
        return new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "公共查询繁忙，请稍后重试");
    }
}
