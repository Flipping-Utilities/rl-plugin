package com.flippingutilities.itemview;

import java.io.IOException;
import java.time.Duration;

/**
 * An HTTP error answer, with its {@code Retry-After} (seconds) when the server sent one. Caches use it to tell a rate
 * limit (429: wait at least what the server asked, for every key of that host) from an ordinary failure.
 */
public final class HttpStatusException extends IOException {
    /** How long an ordinary failure is remembered: an outage costs one request per key per window, not one per view. */
    public static final Duration FAILURE_TTL = Duration.ofSeconds(30);
    /** The least a 429 is waited out (when it comes without a usable Retry-After). */
    public static final Duration RATE_LIMIT_MIN = Duration.ofSeconds(60);
    /** The most a Retry-After is honoured (a bogus header must not stop requests for the session). */
    public static final Duration RATE_LIMIT_MAX = Duration.ofMinutes(15);

    private final int status;
    private final long retryAfterSeconds;

    public HttpStatusException(String message, int status, String retryAfter) {
        super(message);
        this.status = status;
        this.retryAfterSeconds = parseRetryAfter(retryAfter);
    }

    public int getStatus() {
        return status;
    }

    public long getRetryAfterSeconds() {
        return retryAfterSeconds;
    }

    public boolean isRateLimited() {
        return status == 429;
    }

    static long parseRetryAfter(String value) {
        if (value == null) {
            return 0;
        }
        try {
            return Math.max(0, Long.parseLong(value.trim()));
        } catch (NumberFormatException e) {
            // an HTTP date: use the default wait
            return 0;
        }
    }

    /** The rate limit behind {@code error} (unwrapping future wrappers), or null when it is another failure. */
    public static HttpStatusException rateLimit(Throwable error) {
        // future wrappers (CompletionException, ExecutionException) and mapping stages nest the cause a few levels deep
        Throwable t = error;
        for (int i = 0; t != null && i < 8; i++) {
            if (t instanceof HttpStatusException && ((HttpStatusException) t).isRateLimited()) {
                return (HttpStatusException) t;
            }
            t = t.getCause();
        }
        return null;
    }

    /** How long to stop asking after a 429: Retry-After, at least {@link #RATE_LIMIT_MIN}, at most {@link #RATE_LIMIT_MAX}. */
    public Duration rateLimitWait() {
        Duration asked = Duration.ofSeconds(retryAfterSeconds);
        if (asked.compareTo(RATE_LIMIT_MIN) < 0) {
            return RATE_LIMIT_MIN;
        }
        return asked.compareTo(RATE_LIMIT_MAX) > 0 ? RATE_LIMIT_MAX : asked;
    }
}
