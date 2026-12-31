package com.example.coderag.ratelimit;

import com.example.coderag.exception.RateLimitException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

@Service
public class RateLimiterService {

    private static final Logger log = LoggerFactory.getLogger(RateLimiterService.class);
    private static final long ONE_HOUR_MS = 3600_000L;

    public enum ActionType {
        IMPORT,
        CHAT,
        INTELLIGENCE,
        LOGIN,
        REGISTER
    }

    private final int importPerHour;
    private final int chatPerHour;
    private final int intelligencePerHour;
    private final int loginPerHour;
    private final int registerPerHour;
    private final boolean usePostgres;
    private final JdbcTemplate jdbcTemplate;

    private final Map<String, Deque<Long>> requestHistory = new ConcurrentHashMap<>();
    private final AtomicLong checkCount = new AtomicLong(0);

    @Autowired
    public RateLimiterService(
            @Value("${app.rate-limit.import-per-hour:5}") int importPerHour,
            @Value("${app.rate-limit.chat-per-hour:30}") int chatPerHour,
            @Value("${app.rate-limit.intelligence-per-hour:15}") int intelligencePerHour,
            @Value("${app.rate-limit.login-per-hour:20}") int loginPerHour,
            @Value("${app.rate-limit.register-per-hour:10}") int registerPerHour,
            @Value("${app.rate-limit.store:memory}") String store,
            @Autowired(required = false) JdbcTemplate jdbcTemplate
    ) {
        this.importPerHour = importPerHour;
        this.chatPerHour = chatPerHour;
        this.intelligencePerHour = intelligencePerHour;
        this.loginPerHour = loginPerHour;
        this.registerPerHour = registerPerHour;
        this.jdbcTemplate = jdbcTemplate;
        this.usePostgres = "postgres".equalsIgnoreCase(store) && jdbcTemplate != null;
    }

    // Backwards-compatible constructor for existing unit tests
    public RateLimiterService(int importPerHour, int chatPerHour, int intelligencePerHour) {
        this(importPerHour, chatPerHour, intelligencePerHour, 20, 10, "memory", null);
    }

    public void checkRateLimit(UUID userId, ActionType action) {
        if (userId == null) {
            return;
        }
        checkRateLimitByKey(action.name() + ":" + userId, action, getMaxAllowedForAction(action));
    }

    public void checkAuthRateLimit(String clientIp, String email, ActionType action) {
        int limit = getMaxAllowedForAction(action);
        String safeIp = (clientIp == null || clientIp.isBlank()) ? "unknown" : clientIp.trim();
        checkRateLimitByKey(action.name() + ":ip:" + safeIp, action, limit);

        if (email != null && !email.isBlank()) {
            String normalizedEmail = email.trim().toLowerCase();
            checkRateLimitByKey(action.name() + ":email:" + normalizedEmail, action, limit);
        }
    }

    private void checkRateLimitByKey(String key, ActionType action, int maxAllowed) {
        if (usePostgres) {
            checkPostgresBucket(key, action, maxAllowed);
        } else {
            checkMemoryBucket(key, action, maxAllowed);
        }
    }

    private void checkPostgresBucket(String key, ActionType action, int maxAllowed) {
        Instant now = Instant.now();
        Instant expiresAt = now.plusMillis(ONE_HOUR_MS);

        // Opportunistic purge of expired buckets so table stays small
        if (checkCount.incrementAndGet() % 50 == 0) {
            try {
                jdbcTemplate.update("DELETE FROM rate_limit_buckets WHERE expires_at < ?", Timestamp.from(now));
            } catch (Exception ex) {
                log.debug("Failed to purge expired rate limit buckets: {}", ex.getMessage());
            }
        }

        // Atomic fixed/rolling 1-hour window upsert
        var row = jdbcTemplate.queryForMap(
                """
                INSERT INTO rate_limit_buckets (bucket_key, window_start, request_count, expires_at)
                VALUES (?, ?, 1, ?)
                ON CONFLICT (bucket_key) DO UPDATE SET
                    window_start = CASE
                        WHEN rate_limit_buckets.expires_at <= ? THEN ?
                        ELSE rate_limit_buckets.window_start
                    END,
                    request_count = CASE
                        WHEN rate_limit_buckets.expires_at <= ? THEN 1
                        ELSE rate_limit_buckets.request_count + 1
                    END,
                    expires_at = CASE
                        WHEN rate_limit_buckets.expires_at <= ? THEN ?
                        ELSE rate_limit_buckets.expires_at
                    END
                RETURNING request_count, expires_at
                """,
                key,
                Timestamp.from(now),
                Timestamp.from(expiresAt),
                Timestamp.from(now),
                Timestamp.from(now),
                Timestamp.from(now),
                Timestamp.from(now),
                Timestamp.from(expiresAt)
        );

        int count = ((Number) row.get("request_count")).intValue();
        Timestamp bucketExpiresAt = (Timestamp) row.get("expires_at");

        if (count > maxAllowed) {
            long retryAfterSeconds = Math.max(1L, (bucketExpiresAt.getTime() - now.toEpochMilli() + 999L) / 1000L);
            log.warn("Postgres rate limit exceeded for key {} on action {} ({}/{}/hr)", key, action, count, maxAllowed);
            throw new RateLimitException(action.name(), retryAfterSeconds);
        }
    }

    private void checkMemoryBucket(String key, ActionType action, int maxAllowed) {
        long now = Instant.now().toEpochMilli();
        long windowStart = now - ONE_HOUR_MS;

        // Opportunistic eviction of completely stale keys to prevent unbounded map growth
        if (checkCount.incrementAndGet() % 100 == 0) {
            requestHistory.entrySet().removeIf(entry -> {
                Deque<Long> q = entry.getValue();
                synchronized (q) {
                    while (!q.isEmpty() && q.peekFirst() <= windowStart) {
                        q.pollFirst();
                    }
                    return q.isEmpty();
                }
            });
        }

        Deque<Long> timestamps = requestHistory.computeIfAbsent(key, k -> new ArrayDeque<>());

        synchronized (timestamps) {
            while (!timestamps.isEmpty() && timestamps.peekFirst() <= windowStart) {
                timestamps.pollFirst();
            }

            if (timestamps.size() >= maxAllowed) {
                long oldest = timestamps.peekFirst() != null ? timestamps.peekFirst() : windowStart;
                long retryAfterSeconds = Math.max(1, ((oldest + ONE_HOUR_MS) - now + 999) / 1000);
                log.warn("Rate limit exceeded for key {} on action {} (limit: {}/hr). Retry in {}s",
                        key, action, maxAllowed, retryAfterSeconds);
                throw new RateLimitException(action.name(), retryAfterSeconds);
            }

            timestamps.addLast(now);
        }
    }

    private int getMaxAllowedForAction(ActionType action) {
        return switch (action) {
            case IMPORT -> importPerHour;
            case CHAT -> chatPerHour;
            case INTELLIGENCE -> intelligencePerHour;
            case LOGIN -> loginPerHour;
            case REGISTER -> registerPerHour;
        };
    }

    public void reset() {
        requestHistory.clear();
        if (usePostgres) {
            jdbcTemplate.update("DELETE FROM rate_limit_buckets");
        }
    }
}
