package com.opencodebuddy.util;

import java.net.http.HttpHeaders;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Shared rate-limit backoff state for unauthenticated api.github.com calls.
 * When any handler sees HTTP 403 with {@code x-ratelimit-remaining: 0}, sibling
 * handlers skip doomed API calls and go straight to their non-rate-limited fallback.
 */
public final class GithubRateLimit {

    private static final long FALLBACK_BACKOFF_MS = 5 * 60 * 1000L;
    private static final AtomicLong RATE_LIMITED_UNTIL_MS = new AtomicLong(0L);

    private GithubRateLimit() {
    }

    public static boolean isRateLimited() {
        return System.currentTimeMillis() < RATE_LIMITED_UNTIL_MS.get();
    }

    public static void recordFromHeaders(HttpHeaders headers) {
        if (headers == null) {
            return;
        }
        String resetRaw = headers.firstValue("x-ratelimit-reset").orElse("");
        if (!resetRaw.isEmpty()) {
            try {
                long resetSec = Long.parseLong(resetRaw.trim());
                if (resetSec > 0) {
                    long target = resetSec * 1000L;
                    RATE_LIMITED_UNTIL_MS.accumulateAndGet(target, Math::max);
                    return;
                }
            } catch (NumberFormatException ignored) {
                // Fall through to remaining check.
            }
        }
        String remaining = headers.firstValue("x-ratelimit-remaining").orElse("");
        if ("0".equals(remaining.trim())) {
            long target = System.currentTimeMillis() + FALLBACK_BACKOFF_MS;
            RATE_LIMITED_UNTIL_MS.accumulateAndGet(target, Math::max);
        }
    }
}
