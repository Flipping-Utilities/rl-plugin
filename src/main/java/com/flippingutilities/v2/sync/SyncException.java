package com.flippingutilities.v2.sync;

import lombok.Getter;

/** An error answer of the sync API ({@code {error: {code, message}}}). */
@Getter
public class SyncException extends Exception
{
	private final int status;
	private final String code;
	/** Seconds to wait from {@code Retry-After}, or 0. */
	private final long retryAfterSeconds;
	/** The account isn't on the site because the player removed it there. */
	private final boolean removed;

	public SyncException(int status, String code, String message, long retryAfterSeconds)
	{
		this(status, code, message, retryAfterSeconds, false);
	}

	public SyncException(int status, String code, String message, long retryAfterSeconds, boolean removed)
	{
		super(status + " " + code + ": " + message);
		this.status = status;
		this.code = code;
		this.retryAfterSeconds = retryAfterSeconds;
		this.removed = removed;
	}

	public SyncException(int status, String code, String message)
	{
		this(status, code, message, 0);
	}

	/** Worth retrying later: rate limits, server errors, the database being down. */
	public boolean isRetryable()
	{
		return status == 429 || status >= 500 || status == 408;
	}

	public boolean isUnauthorized()
	{
		return status == 401;
	}
}
