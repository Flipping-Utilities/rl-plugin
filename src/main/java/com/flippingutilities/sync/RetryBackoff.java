package com.flippingutilities.sync;

/**
 * The wait before the next attempt after failed syncs, shared by the v1 and v2 engines: doubles from {@code minMs}
 * with each failure up to {@code maxMs}, never shorter than the server's Retry-After, the longest at once for a refusal
 * that retrying won't fix, plus up to 20 % of jitter so PCs that failed together don't come back together.
 */
public final class RetryBackoff
{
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
		return backoff + (long) (unitJitter * backoff * 0.2);
	}
}
