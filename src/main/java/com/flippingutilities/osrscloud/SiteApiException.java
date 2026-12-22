package com.flippingutilities.osrscloud;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import lombok.Getter;

/**
 * An error response from osrs.cloud. The sync endpoints answer {@code {error: {code, message}}}; better-auth answers
 * {@code {code, message}} or {@code {error, error_description}}.
 */
@Getter
public class SiteApiException extends Exception
{
	public static final String ACCOUNT_OWNED_BY_OTHER_USER = "ACCOUNT_OWNED_BY_OTHER_USER";

	private final int status;
	private final String code;
	/** Seconds to wait from {@code Retry-After}, or 0 (absent, or an HTTP date). */
	private final long retryAfterSeconds;

	public SiteApiException(int status, String code, String message)
	{
		this(status, code, message, 0);
	}

	public SiteApiException(int status, String code, String message, long retryAfterSeconds)
	{
		super(status + " " + code + ": " + message);
		this.status = status;
		this.code = code;
		this.retryAfterSeconds = retryAfterSeconds;
	}

	public boolean isUnauthorized()
	{
		return status == 401;
	}

	/** Worth retrying later: rate limits, server errors, timeouts. */
	public boolean isRetryable()
	{
		return status == 429 || status == 408 || status >= 500;
	}

	static SiteApiException from(int status, String raw, Gson gson)
	{
		return from(status, raw, gson, null);
	}

	static SiteApiException from(int status, String raw, Gson gson, String retryAfter)
	{
		String code = "HTTP_" + status;
		String message = raw == null ? "" : raw;
		try
		{
			JsonElement parsed = gson.fromJson(raw, JsonElement.class);
			if (parsed != null && parsed.isJsonObject())
			{
				JsonObject obj = parsed.getAsJsonObject();
				JsonObject error = obj.has("error") && obj.get("error").isJsonObject() ? obj.getAsJsonObject("error") : obj;
				if (error.has("code") && error.get("code").isJsonPrimitive())
				{
					code = error.get("code").getAsString();
				}
				else if (obj.has("error") && obj.get("error").isJsonPrimitive())
				{
					code = obj.get("error").getAsString();
				}
				if (error.has("message") && error.get("message").isJsonPrimitive())
				{
					message = error.get("message").getAsString();
				}
				else if (obj.has("error_description") && obj.get("error_description").isJsonPrimitive())
				{
					message = obj.get("error_description").getAsString();
				}
			}
		}
		catch (RuntimeException ignored)
		{
			//not json, keep the raw body as the message
		}
		long wait = 0;
		try
		{
			wait = retryAfter == null ? 0 : Math.max(0, Long.parseLong(retryAfter.trim()));
		}
		catch (NumberFormatException ignored)
		{
			// an HTTP date: the default backoff applies
		}
		return new SiteApiException(status, code, message.length() > 300 ? message.substring(0, 300) : message, wait);
	}
}
