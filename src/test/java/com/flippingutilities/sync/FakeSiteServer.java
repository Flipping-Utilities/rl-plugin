package com.flippingutilities.sync;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

/**
 * An in-memory osrs.cloud for tests, plugged into OkHttp as an interceptor so no socket is ever opened. It implements
 * the server side of the player sync contract: device login, convex token exchange, accounts, push (with the merge
 * rules), pull, prefs, and records Convex mutations.
 */
public class FakeSiteServer implements Interceptor
{
	public static final String SITE = "https://site.test";
	public static final String CONVEX = "https://convex.test";
	private static final MediaType JSON = MediaType.parse("application/json");

	private final Gson gson = new Gson();
	public final List<String> requests = new CopyOnWriteArrayList<>();
	public final List<JsonObject> convexMutations = new CopyOnWriteArrayList<>();
	public final List<Integer> pushSizes = new CopyOnWriteArrayList<>();

	public String userId = "user-1";
	public String validSession = "session-1";
	public int pendingPolls = 1;
	public long now = 1_767_225_600_000L;
	/** Fail the next n sync calls with 401 (simulates an expired JWT). */
	public int unauthorizedSyncCalls;
	/** Fail the next n sync calls with {@link #failStatus} (and {@link #retryAfter} as Retry-After when set). */
	public int failingSyncCalls;
	public int failStatus = 503;
	public String retryAfter;
	public int tokenExchanges;
	public final Map<String, String> accountOwners = new HashMap<>();
	public final Map<String, JsonObject> accounts = new LinkedHashMap<>();
	public final Map<String, Trade> rows = new LinkedHashMap<>();
	public long rev;
	public SiteApi.Prefs prefs = defaultPrefs();

	static SiteApi.Prefs defaultPrefs()
	{
		SiteApi.Prefs p = new SiteApi.Prefs();
		p.setFlipAlgorithm("hybrid");
		return p;
	}

	public OkHttpClient client()
	{
		return new OkHttpClient.Builder().addInterceptor(this).build();
	}

	public static String jwt(String sub, long expEpochSeconds)
	{
		Base64.Encoder enc = Base64.getUrlEncoder().withoutPadding();
		String header = enc.encodeToString("{\"alg\":\"none\"}".getBytes(StandardCharsets.UTF_8));
		String payload = enc.encodeToString(("{\"sub\":\"" + sub + "\",\"name\":\"Tester\",\"exp\":" + expEpochSeconds + "}")
			.getBytes(StandardCharsets.UTF_8));
		return header + "." + payload + ".sig";
	}

	/** Stores a trade as if another device or the site had pushed it. */
	public synchronized Trade put(Trade t)
	{
		Trade stored = t.copy();
		stored.setRev(++rev);
		rows.put(stored.getId(), stored);
		return stored;
	}

	@Override
	public synchronized Response intercept(Chain chain) throws IOException
	{
		Request request = chain.request();
		String url = request.url().toString();
		String path = request.url().encodedPath();
		String body = bodyOf(request);
		requests.add(request.method() + " " + path);

		if (url.startsWith(CONVEX))
		{
			if (!authorized(request))
			{
				return respond(request, 401, "{\"code\":\"Unauthenticated\"}");
			}
			convexMutations.add(gson.fromJson(body, JsonObject.class));
			return respond(request, 200, "{\"status\":\"success\",\"value\":8,\"logLines\":[]}");
		}
		switch (request.method() + " " + path)
		{
			case "POST /api/auth/device/code":
				return respond(request, 200, "{\"device_code\":\"dev-1\",\"user_code\":\"ABCD-1234\",\"verification_uri\":\""
					+ SITE + "/plugin-login\",\"verification_uri_complete\":\"" + SITE + "/plugin-login?code=ABCD-1234\","
					+ "\"expires_in\":600,\"interval\":1}");
			case "POST /api/auth/device/token":
				if (pendingPolls-- > 0)
				{
					return respond(request, 400, "{\"error\":\"authorization_pending\",\"error_description\":\"pending\"}");
				}
				return respond(request, 200, "{\"access_token\":\"" + validSession + "\",\"token_type\":\"Bearer\",\"expires_in\":604800}");
			case "GET /api/auth/convex/token":
				if (!("Bearer " + validSession).equals(request.header("Authorization")))
				{
					return respond(request, 401, "{\"code\":\"UNAUTHORIZED\",\"message\":\"no session\"}");
				}
				tokenExchanges++;
				return respond(request, 200, "{\"token\":\"" + jwt(userId, now / 1000 + 900) + "\"}");
			default:
				break;
		}
		if (!path.startsWith("/api/sync/v1/"))
		{
			return respond(request, 404, "{}");
		}
		if (failingSyncCalls > 0)
		{
			failingSyncCalls--;
			Response failure = error(request, failStatus, "UNAVAILABLE", "down");
			return retryAfter == null ? failure : failure.newBuilder().header("Retry-After", retryAfter).build();
		}
		if (unauthorizedSyncCalls > 0)
		{
			unauthorizedSyncCalls--;
			return error(request, 401, "UNAUTHORIZED", "expired");
		}
		if (!authorized(request))
		{
			return error(request, 401, "UNAUTHORIZED", "bad token");
		}
		switch (request.method() + " " + path)
		{
			case "PUT /api/sync/v1/accounts":
			{
				JsonObject a = gson.fromJson(body, JsonObject.class);
				String accountId = a.get("accountId").getAsString();
				String owner = accountOwners.get(accountId);
				if (owner != null && !owner.equals(userId))
				{
					return error(request, 409, "ACCOUNT_OWNED_BY_OTHER_USER", "owned");
				}
				accountOwners.put(accountId, userId);
				accounts.put(accountId + "|" + a.get("game").getAsString(), a);
				return respond(request, 200, gson.toJson(a));
			}
			case "GET /api/sync/v1/accounts":
			{
				JsonArray list = new JsonArray();
				accounts.values().forEach(list::add);
				return respond(request, 200, gson.toJson(list));
			}
			case "POST /api/sync/v1/push":
				return respond(request, 200, push(gson.fromJson(body, JsonObject.class)));
			case "GET /api/sync/v1/pull":
			{
				String game = request.url().queryParameter("game");
				long since = Long.parseLong(request.url().queryParameter("since"));
				int limit = Integer.parseInt(request.url().queryParameter("limit"));
				List<Trade> page = rows.values().stream()
					.filter(t -> game.equals(t.getGame()) && t.getRev() > since)
					.sorted(Comparator.comparingLong(Trade::getRev))
					.collect(Collectors.toList());
				boolean hasMore = page.size() > limit;
				page = new ArrayList<>(page.subList(0, Math.min(limit, page.size())));
				long cursor = page.isEmpty() ? since : page.get(page.size() - 1).getRev();
				JsonObject out = new JsonObject();
				out.add("trades", gson.toJsonTree(page));
				out.addProperty("cursor", cursor);
				out.addProperty("hasMore", hasMore);
				return respond(request, 200, gson.toJson(out));
			}
			case "GET /api/sync/v1/prefs":
				return respond(request, 200, new Gson().newBuilder().serializeNulls().create().toJson(prefs));
			case "PUT /api/sync/v1/prefs":
				prefs = gson.fromJson(body, SiteApi.Prefs.class);
				return respond(request, 200, gson.toJson(prefs));
			default:
				return respond(request, 404, "{}");
		}
	}

	private String push(JsonObject body)
	{
		Trade[] trades = gson.fromJson(body.get("trades"), Trade[].class);
		pushSizes.add(trades.length);
		JsonArray results = new JsonArray();
		for (Trade incoming : trades)
		{
			JsonObject r = new JsonObject();
			r.addProperty("id", incoming.getId());
			String owner = accountOwners.get(incoming.getAccountId());
			if (owner != null && !owner.equals(userId))
			{
				r.addProperty("status", "rejected");
				r.addProperty("reason", "ACCOUNT_OWNED_BY_OTHER_USER");
				results.add(r);
				continue;
			}
			Trade stored = rows.get(incoming.getId());
			Trade merged;
			if (stored == null)
			{
				merged = incoming.copy();
			}
			else
			{
				merged = stored.copy();
				if (TradeMerge.incomingFactsWin(stored, incoming))
				{
					merged.setFilledQty(incoming.getFilledQty());
					merged.setSpent(incoming.getSpent());
					merged.setState(incoming.getState());
					merged.setUpdatedAt(incoming.getUpdatedAt());
					merged.setTotalQty(incoming.getTotalQty());
					merged.setOfferPrice(incoming.getOfferPrice());
					merged.setTicksToFirstFill(incoming.getTicksToFirstFill());
					merged.setSlot(incoming.getSlot());
					merged.setCreatedAt(incoming.getCreatedAt());
				}
				if (TradeMerge.incomingUserFieldsWin(stored, incoming))
				{
					merged.setNote(incoming.getNote());
					merged.setExcluded(incoming.isExcluded());
					merged.setDeleted(incoming.isDeleted());
					merged.setModifiedAt(incoming.getModifiedAt());
				}
			}
			if (stored == null || !TradeMerge.fingerprint(stored).equals(TradeMerge.fingerprint(merged)))
			{
				merged.setRev(++rev);
				rows.put(merged.getId(), merged);
			}
			else
			{
				merged = stored;
			}
			r.addProperty("rev", merged.getRev());
			r.addProperty("status", TradeMerge.fingerprint(merged).equals(TradeMerge.fingerprint(incoming)) ? "ok" : "merged");
			results.add(r);
		}
		JsonObject out = new JsonObject();
		out.add("results", results);
		out.addProperty("cursor", rev);
		return gson.toJson(out);
	}

	private boolean authorized(Request request)
	{
		String header = request.header("Authorization");
		if (header == null || !header.startsWith("Bearer "))
		{
			return false;
		}
		JsonObject claims = SiteAuth.claimsOf(header.substring(7));
		return claims != null && userId.equals(claims.get("sub").getAsString())
			&& claims.get("exp").getAsLong() * 1000 > now;
	}

	private Response error(Request request, int status, String code, String message)
	{
		return respond(request, status, "{\"error\":{\"code\":\"" + code + "\",\"message\":\"" + message + "\"}}");
	}

	private static Response respond(Request request, int status, String json)
	{
		return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("fake")
			.body(ResponseBody.create(JSON, json)).build();
	}

	private static String bodyOf(Request request) throws IOException
	{
		if (request.body() == null)
		{
			return "";
		}
		Buffer buffer = new Buffer();
		request.body().writeTo(buffer);
		return buffer.readUtf8();
	}
}
