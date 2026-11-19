package com.flippingutilities.sync;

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

	public SiteApiException(int status, String code, String message)
	{
		super(status + " " + code + ": " + message);
		this.status = status;
		this.code = code;
	}

	public boolean isUnauthorized()
	{
		return status == 401;
	}

	static SiteApiException from(int status, String raw, Gson gson)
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
		return new SiteApiException(status, code, message.length() > 300 ? message.substring(0, 300) : message);
	}
}
