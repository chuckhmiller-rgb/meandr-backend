package com.meandr.meandrDataServices.service;

import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Date;
import java.time.LocalDate;

@Slf4j
@Component
@RequiredArgsConstructor
public class BeautifyRateLimiter {

    public static final int GUEST_DAILY_LIMIT = 5;
    private static final int KEEP_DAYS = 3;

    private final JdbcTemplate jdbc;

    @PostConstruct
    void createTable() {
        jdbc.execute("CREATE TABLE IF NOT EXISTS beautify_usage ("
                + "usage_key VARCHAR(100) NOT NULL, "
                + "usage_date DATE NOT NULL, "
                + "calls INT NOT NULL DEFAULT 0, "
                + "PRIMARY KEY (usage_key, usage_date))");
    }

    @Transactional
    public void checkGuest(String ip) {
        String who = (ip == null || ip.isBlank()) ? "unknown" : ip;
        int used;
        try {
            used = increment("guest:" + who);
        } catch (DataAccessException e) {
            // A database hiccup should not lock everyone out; log it and let the request through.
            log.warn("Beautify limiter could not count for {}: {}", who, e.getMessage());
            return;
        }
        if (used > GUEST_DAILY_LIMIT) {
            log.info("Beautify limit reached for guest {} ({} today)", who, used);
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                    "You've used today's " + GUEST_DAILY_LIMIT
                    + " free route searches. Create a free account to get more.");
        }
    }
    
        @Transactional
    public boolean allowGuest(String ip, String bucket, int limit) {
        String who = (ip == null || ip.isBlank()) ? "unknown" : ip;
        try {
            int used = increment("guest:" + bucket + ":" + who);
            if (used > limit) {
                log.info("Guest limit reached for {} on {} ({} today)", who, bucket, used);
            }
            return used <= limit;
        } catch (DataAccessException e) {
            log.warn("Guest limiter could not count for {} on {}: {}", who, bucket, e.getMessage());
            return true; // fail open, same as checkGuest
        }
    }

    private int increment(String key) {
        Date today = Date.valueOf(LocalDate.now());
        jdbc.update("INSERT INTO beautify_usage (usage_key, usage_date, calls) VALUES (?, ?, 1) "
                + "ON DUPLICATE KEY UPDATE calls = calls + 1", key, today);
        Integer calls = jdbc.queryForObject(
                "SELECT calls FROM beautify_usage WHERE usage_key = ? AND usage_date = ?",
                Integer.class, key, today);
        return calls == null ? 1 : calls;
    }

    @Scheduled(cron = "0 15 2 * * *") // daily at 2:15am
    public void purgeOldUsage() {
        int removed = jdbc.update("DELETE FROM beautify_usage WHERE usage_date < ?",
                Date.valueOf(LocalDate.now().minusDays(KEEP_DAYS)));
        log.info("Beautify limiter: purged {} old usage rows", removed);
    }
}