package com.flippingutilities.sync;

import com.flippingutilities.utilities.HttpHeaders;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Blocking HTTP client for osrs.cloud: the better-auth device login, the Convex token exchange, the player sync
 * endpoints ({@code /api/sync/v1}) and Convex mutations. Ported from the WIP DiscordOauthHandler /
 * ConvexRequestHandler. Calls block, so they must only be made from the sync thread (never the client thread or
 * the EDT).
 */
@Slf4j
public class SiteApi
{
	public static final String CLIENT_ID = "flipping-utilities";
	static final String DEVICE_GRANT = "urn:ietf:params:oauth:grant-type:device_code";
	private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");

	private final OkHttpClient http;
	private final Gson gson;
	/** Serializes nulls: the contract's nullable fields are sent explicitly. */
	private final Gson wireGson;
	private final Supplier<String> siteUrl;
	private final Supplier<String> convexUrl;

	public SiteApi(OkHttpClient http, Gson gson, Supplier<String> siteUrl, Supplier<String> convexUrl)
	{
		this.http = http;
		this.gson = gson;
		this.wireGson = gson.newBuilder().serializeNulls().create();
		this.siteUrl = siteUrl;
		this.convexUrl = convexUrl;
	}

	// ------------------------------------------------------------------ device login (RFC 8628)

	@Data
	public static class DeviceCode
	{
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

	// ------------------------------------------------------------------ sync endpoints

	@Data
	public static class PushResult
	{
		String id;
		Long rev;
		String status;
		String reason;
	}

	@Data
	public static class PushResponse
	{
		List<PushResult> results;
		Long cursor;
	}

	@Data
	public static class PullResponse
	{
		List<Trade> trades;
		long cursor;
		boolean hasMore;
	}

	@Data
	public static class Prefs
	{
		String flipAlgorithm;
		Long hybridCutoverAt;
	}

	@Data
	public static class AccountInfo
	{
		String accountId;
		String game;
		String rsn;
	}

	public void putAccount(String jwt, String accountId, String game, String rsn) throws IOException, SiteApiException
	{
		JsonObject body = new JsonObject();
		body.addProperty("accountId", accountId);
		body.addProperty("game", game);
		body.addProperty("rsn", rsn);
		send(base(site("/api/sync/v1/accounts"), jwt).put(RequestBody.create(JSON, gson.toJson(body))).build(), false);
	}

	public List<AccountInfo> getAccounts(String jwt) throws IOException, SiteApiException
	{
		String raw = send(base(site("/api/sync/v1/accounts"), jwt).get().build(), false);
		return gson.fromJson(raw, new com.google.gson.reflect.TypeToken<List<AccountInfo>>(){}.getType());
	}

	public PushResponse push(String jwt, String deviceId, List<Trade> trades) throws IOException, SiteApiException
	{
		JsonObject body = new JsonObject();
		body.addProperty("deviceId", deviceId);
		body.add("trades", wireGson.toJsonTree(trades));
		Request request = base(site("/api/sync/v1/push"), jwt).post(RequestBody.create(JSON, wireGson.toJson(body))).build();
		return gson.fromJson(send(request, false), PushResponse.class);
	}

	public PullResponse pull(String jwt, String game, long since, int limit) throws IOException, SiteApiException
	{
		HttpUrl url = HttpUrl.parse(site("/api/sync/v1/pull")).newBuilder()
			.addQueryParameter("game", game)
			.addQueryParameter("since", Long.toString(since))
			.addQueryParameter("limit", Integer.toString(limit))
			.build();
		return gson.fromJson(send(base(url.toString(), jwt).get().build(), false), PullResponse.class);
	}

	public Prefs getPrefs(String jwt) throws IOException, SiteApiException
	{
		return gson.fromJson(send(base(site("/api/sync/v1/prefs"), jwt).get().build(), false), Prefs.class);
	}

	public void putPrefs(String jwt, Prefs prefs) throws IOException, SiteApiException
	{
		send(base(site("/api/sync/v1/prefs"), jwt).put(RequestBody.create(JSON, wireGson.toJson(prefs))).build(), false);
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

	private String site(String path)
	{
		return trim(siteUrl.get()) + path;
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
