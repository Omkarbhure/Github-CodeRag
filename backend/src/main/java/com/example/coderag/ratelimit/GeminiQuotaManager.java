package com.example.coderag.ratelimit;

import com.example.coderag.exception.GeminiQuotaExceededException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Date;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

@Component
public class GeminiQuotaManager {

    private static final Logger log = LoggerFactory.getLogger(GeminiQuotaManager.class);

    private final long dailyQuota;
    private final boolean quotaEnabled;
    private final boolean usePostgres;
    private final JdbcTemplate jdbcTemplate;

    private volatile LocalDate currentDate;
    private final AtomicLong callCounter = new AtomicLong(0);

    @Autowired
    public GeminiQuotaManager(
            @Value("${app.gemini.daily-quota:1500}") long dailyQuota,
            @Value("${app.gemini.quota-enabled:true}") boolean quotaEnabled,
            @Value("${app.rate-limit.store:memory}") String store,
            @Autowired(required = false) JdbcTemplate jdbcTemplate
    ) {
        this.dailyQuota = dailyQuota;
        this.quotaEnabled = quotaEnabled;
        this.jdbcTemplate = jdbcTemplate;
        this.usePostgres = "postgres".equalsIgnoreCase(store) && jdbcTemplate != null;
        this.currentDate = LocalDate.now(ZoneOffset.UTC);
    }

    // Backwards-compatible constructor for unit tests
    public GeminiQuotaManager(long dailyQuota, boolean quotaEnabled) {
        this(dailyQuota, quotaEnabled, "memory", null);
    }

    public void acquireQuota() {
        if (!quotaEnabled) {
            return;
        }
        if (usePostgres) {
            acquirePostgresQuota();
        } else {
            acquireMemoryQuota();
        }
    }

    private void acquirePostgresQuota() {
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        // Atomic upsert that only increments when below dailyQuota
        List<Long> updatedRows = jdbcTemplate.query(
                """
                INSERT INTO gemini_daily_quota (quota_date, call_count, updated_at)
                VALUES (?, 1, CURRENT_TIMESTAMP)
                ON CONFLICT (quota_date) DO UPDATE
                    SET call_count = gemini_daily_quota.call_count + 1,
                        updated_at = CURRENT_TIMESTAMP
                    WHERE gemini_daily_quota.call_count < ?
                RETURNING call_count
                """,
                (rs, rowNum) -> rs.getLong(1),
                Date.valueOf(today),
                dailyQuota
        );

        if (updatedRows.isEmpty()) {
            log.warn("Gemini global daily quota reached ({} calls) for date {}. Rejecting request.", dailyQuota, today);
            throw new GeminiQuotaExceededException(dailyQuota);
        }

        long updated = updatedRows.get(0);
        if (updated == 1) {
            // Purge old quota rows older than 30 days once per new UTC day
            try {
                jdbcTemplate.update("DELETE FROM gemini_daily_quota WHERE quota_date < ?", Date.valueOf(today.minusDays(30)));
            } catch (Exception ex) {
                log.debug("Could not expire old gemini_daily_quota rows: {}", ex.getMessage());
            }
        }
        if (updated % 100 == 0 || updated >= dailyQuota - 50) {
            log.info("Gemini API daily usage: {}/{} calls", updated, dailyQuota);
        }
    }

    private synchronized void acquireMemoryQuota() {
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        if (!today.equals(currentDate)) {
            log.info("Resetting daily Gemini quota counter for new date: {}", today);
            currentDate = today;
            callCounter.set(0);
        }

        long currentCount = callCounter.get();
        if (currentCount >= dailyQuota) {
            log.warn("Gemini global daily quota reached: {} / {} calls. Rejecting request.", currentCount, dailyQuota);
            throw new GeminiQuotaExceededException(dailyQuota);
        }

        long updated = callCounter.incrementAndGet();
        if (updated % 100 == 0 || updated >= dailyQuota - 50) {
            log.info("Gemini API daily usage: {}/{} calls", updated, dailyQuota);
        }
    }

    public long getUsageToday() {
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        if (usePostgres) {
            Long count = jdbcTemplate.queryForObject(
                    "SELECT COALESCE((SELECT call_count FROM gemini_daily_quota WHERE quota_date = ?), 0)",
                    Long.class,
                    Date.valueOf(today)
            );
            return count != null ? count : 0L;
        }
        if (!today.equals(currentDate)) {
            return 0;
        }
        return callCounter.get();
    }

    public long getDailyQuota() {
        return dailyQuota;
    }

    public boolean isQuotaEnabled() {
        return quotaEnabled;
    }

    public synchronized void reset() {
        callCounter.set(0);
        currentDate = LocalDate.now(ZoneOffset.UTC);
        if (usePostgres) {
            jdbcTemplate.update("DELETE FROM gemini_daily_quota");
        }
    }
}
