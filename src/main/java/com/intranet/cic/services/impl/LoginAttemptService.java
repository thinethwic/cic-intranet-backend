package com.intranet.cic.services.impl;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;

/**
 * Tracks failed logins per email and applies a temporary lock.
 *
 * - After {@code max-attempts} consecutive failures the email is locked.
 * - Lock time escalates on repeated lockouts: base, 2x, 4x, ... up to max-lock-seconds.
 * - A successful login clears everything for that email.
 * - Entries are forgotten after {@code forget-after-minutes} without activity.
 *
 * State is in memory (single backend instance). For multiple instances,
 * move this state to the database or Redis.
 */
@Service
public class LoginAttemptService {

    private record State(int failures, int lockLevel, Instant lockedUntil) {}

    private final int maxAttempts;
    private final long baseLockSeconds;
    private final long maxLockSeconds;
    private final Cache<String, State> cache;

    public LoginAttemptService(
            @Value("${app.security.login.max-attempts:3}") int maxAttempts,
            @Value("${app.security.login.base-lock-seconds:10}") long baseLockSeconds,
            @Value("${app.security.login.max-lock-seconds:300}") long maxLockSeconds,
            @Value("${app.security.login.forget-after-minutes:30}") long forgetAfterMinutes) {

        this.maxAttempts = maxAttempts;
        this.baseLockSeconds = baseLockSeconds;
        this.maxLockSeconds = maxLockSeconds;
        this.cache = Caffeine.newBuilder()
                .expireAfterWrite(Duration.ofMinutes(forgetAfterMinutes))
                .maximumSize(100_000)
                .build();
    }

    private String key(String email) {
        return email == null ? "" : email.trim().toLowerCase();
    }

    /** Seconds left on the lock, or 0 if the email is not locked. */
    public long secondsRemaining(String email) {
        State s = cache.getIfPresent(key(email));
        if (s == null || s.lockedUntil() == null) {
            return 0;
        }
        long millis = Duration.between(Instant.now(), s.lockedUntil()).toMillis();
        return millis > 0 ? (millis + 999) / 1000 : 0; // round up
    }

    public boolean isLocked(String email) {
        return secondsRemaining(email) > 0;
    }

    /**
     * Records a failed attempt.
     *
     * @return true if this failure caused a new lock
     */
    public boolean recordFailure(String email) {
        boolean[] justLocked = {false};

        cache.asMap().compute(key(email), (k, s) -> {
            int failures = (s == null ? 0 : s.failures()) + 1;
            int level = (s == null ? 0 : s.lockLevel());
            Instant until = (s == null ? null : s.lockedUntil());

            if (failures >= maxAttempts) {
                long seconds = Math.min(baseLockSeconds * (1L << Math.min(level, 20)), maxLockSeconds);
                until = Instant.now().plusSeconds(seconds);
                level = Math.min(level + 1, 20);
                failures = 0;
                justLocked[0] = true;
            }
            return new State(failures, level, until);
        });

        return justLocked[0];
    }

    public void recordSuccess(String email) {
        cache.invalidate(key(email));
    }
}
