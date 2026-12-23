package com.flippingutilities.osrscloud;

import com.flippingutilities.utilities.HttpHeaders;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

import java.io.IOException;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Blocking HTTP client for osrs.cloud: the better-auth device login, the Convex token exchange (the JWT sync v2 and
 * Convex take) and Convex mutations (the live slot push). Sync v2 has its own transport ({@code HttpSyncTransport}).
 * Calls block, so they must only be made from the osrs.cloud thread (never the client thread or the EDT).
 */
@Slf4j
public class SiteApi
{
	public static final String CLIENT_ID = "flipping-utilities";
	static final String DEVICE_GRANT = "urn:ietf:params:oauth:grant-type:device_code";
	private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");

	private final OkHttpClient http;
	private final Gson gson;
	private final Supplier<String> siteUrl;
	private final Supplier<String> convexUrl;

	public SiteApi(OkHttpClient http, Gson gson, Supplier<String> siteUrl, Supplier<String> convexUrl)
	{
		this.http = http;
		this.gson = gson;
		this.siteUrl = siteUrl;
		this.convexUrl = convexUrl;
	}

	// ------------------------------------------------------------------ device login (RFC 8628)

	@Data
	public static class DeviceCode
	{
		/** What the poll signs in with: as good as the token until the login is over. */
		@lombok.ToString.Exclude
		String device_code;
		String user_code;
		String verification_uri;
		String verification_uri_complete;
		int expires_in;
		int interval;
	}

	@Data
	public static class DeviceToken
	{
		@lombok.ToString.Exclude
		String access_token;
		String error;
		String error_description;
	}

	public DeviceCode requestDeviceCode() throws IOException, SiteApiException
	{
		JsonObject body = new JsonObject();
		body.addProperty("client_id", CLIENT_ID);
		return gson.fromJson(send(post(site("/api/auth/device/code"), body, null), true), DeviceCode.class);
	}

	/**
	 * One poll of the device token endpoint. Pending/slow_down/expired/denied come back as {@code error} (HTTP 400).
	 */
	public DeviceToken pollDeviceToken(String deviceCode) throws IOException, SiteApiException
	{
		JsonObject body = new JsonObject();
		body.addProperty("grant_type", DEVICE_GRANT);
		body.addProperty("device_code", deviceCode);
		body.addProperty("client_id", CLIENT_ID);
		try (Response response = http.newCall(post(site("/api/auth/device/token"), body, null)).execute())
		{
			String raw = bodyOf(response);
			if (response.isSuccessful() || response.code() == 400)
			{
				DeviceToken token = gson.fromJson(raw, DeviceToken.class);
				if (token != null && (token.access_token != null || token.error != null))
				{
					return token;
				}
			}
			throw SiteApiException.from(response.code(), raw, gson, response.header("Retry-After"));
		}
	}

	/**
	 * Exchanges the better-auth session token for a short-lived Convex JWT.
	 */
	public String fetchConvexToken(String sessionToken) throws IOException, SiteApiException
	{
		Request request = base(site("/api/auth/convex/token"), sessionToken).get().build();
		JsonObject json = gson.fromJson(send(request, false), JsonObject.class);
		if (!json.has("token") || json.get("token").isJsonNull())
		{
			throw new SiteApiException(500, "NO_TOKEN", "no token in the convex token response");
		}
		return json.get("token").getAsString();
	}

	// ------------------------------------------------------------------ convex

	/**
	 * Calls a Convex mutation through the Convex HTTP API and returns its value.
	 */
	public JsonElement convexMutation(String jwt, String path, Map<String, Object> args) throws IOException, SiteApiException
	{
		JsonObject body = new JsonObject();
		body.addProperty("path", path);
		body.add("args", gson.toJsonTree(args));
		body.addProperty("format", "json");
		Request request = base(trim(convexUrl.get()) + "/api/mutation", jwt)
			.post(RequestBody.create(JSON, gson.toJson(body))).build();
		JsonObject json = gson.fromJson(send(request, false), JsonObject.class);
		if (json.has("status") && "error".equals(json.get("status").getAsString()))
		{
			String message = json.has("errorMessage") ? json.get("errorMessage").getAsString() : "convex error";
			throw new SiteApiException(200, "CONVEX_ERROR", message);
		}
		return json.get("value");
	}

	// ------------------------------------------------------------------ plumbing

	/** The site's address, without a slash at its end. */
	String siteUrl()
	{
		return trim(siteUrl.get());
	}

	private String site(String path)
	{
		return siteUrl() + path;
	}

	private static String trim(String url)
	{
		String u = url == null ? "" : url.trim();
		return u.endsWith("/") ? u.substring(0, u.length() - 1) : u;
	}

	private Request.Builder base(String url, String bearer)
	{
		Request.Builder builder = new Request.Builder().url(url).header(HttpHeaders.USER_AGENT_HEADER, HttpHeaders.userAgent());
		if (bearer != null)
		{
			builder.header("Authorization", "Bearer " + bearer);
		}
		return builder;
	}

	private Request post(String url, JsonObject body, String bearer)
	{
		return base(url, bearer).post(RequestBody.create(JSON, gson.toJson(body))).build();
	}

	private String send(Request request, boolean anyJson) throws IOException, SiteApiException
	{
		try (Response response = http.newCall(request).execute())
		{
			String raw = bodyOf(response);
			if (!response.isSuccessful())
			{
				throw SiteApiException.from(response.code(), raw, gson, response.header("Retry-After"));
			}
			return raw;
		}
	}

	private static String bodyOf(Response response) throws IOException
	{
		ResponseBody body = response.body();
		return body == null ? "" : body.string();
	}
}
