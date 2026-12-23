package com.flippingutilities.osrscloud;

/**
 * The wait before the next attempt after failed syncs (sync v2): doubles from {@code minMs}
 * with each failure up to {@code maxMs}, never shorter than the server's Retry-After, the longest at once for a refusal
 * that retrying won't fix, plus a random part as long as the wait itself ({@link #MAX_JITTER_MS} at most), so PCs that failed
 * together (a restart of the site) don't come back together.
 */
public final class RetryBackoff
{
	static final long MAX_JITTER_MS = 60_000;

	private RetryBackoff()
	{
	}

	/**
	 * @param failures     failed attempts in a row, this one included (1 for the first)
	 * @param retryAfterMs the server's Retry-After, 0 when it gave none
	 * @param permanent    the server refused the request itself (a 4xx other than 408/429)
	 * @param unitJitter   a random number in [0, 1)
	 */
	public static long delayMs(long minMs, long maxMs, int failures, long retryAfterMs, boolean permanent, double unitJitter)
	{
		long backoff = permanent ? maxMs : Math.min(maxMs, minMs << Math.min(Math.max(failures, 1) - 1, 10));
		backoff = Math.max(backoff, retryAfterMs);
		return backoff + (long) (unitJitter * Math.min(backoff, MAX_JITTER_MS));
	}
}
