package com.flippingutilities.v2.sync;

import com.flippingutilities.utilities.HttpHeaders;
import com.flippingutilities.v2.model.Kinds;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.RecordCodec;
import com.flippingutilities.v2.model.RecordFormatException;
import com.flippingutilities.v2.settings.BuildInfo;
import com.flippingutilities.v2.storage.JournalLines;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.zip.GZIPOutputStream;
import lombok.extern.slf4j.Slf4j;
import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * {@link SyncTransport} over HTTP to {@code {site}/api/sync/v2}. Push bodies above {@link #GZIP_FROM} bytes are gzipped;
 * OkHttp asks for and inflates gzipped pulls by itself. Uses only Gson's tree API (no Gson instance), so it works with
 * the Gson RuneLite ships. Blocking: call it from the sync thread only.
 *
 * <p>Every request says which plugin asks ({@link SyncWire#CLIENT_HEADER}, the User-Agent) and which protocols it speaks
 * ({@link SyncWire#PROTOCOL_HEADER}), so the site can answer older plugins differently or refuse them (426).
 * {@link #beginStop()} cancels the calls in flight and switches to the stop client (short timeouts) for the last push
 * and the lease releases.</p>
 */
@Slf4j
public class HttpSyncTransport implements SyncTransport
{
	static final int GZIP_FROM = 8 * 1024;
	private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");

	/** Kinds the server requires an account on. */
	private static final List<String> ACCOUNT_KINDS = java.util.Arrays.asList(
		Kinds.TRADE, Kinds.FILL, Kinds.MOVEMENT, Kinds.TRANSACTION, Kinds.SUGGESTION);

	/** Supplies the bearer token (a site JWT), or null when signed out. May block to refresh it. */
	public interface TokenSource
	{
		String token() throws IOException, SyncException;
	}

	private volatile OkHttpClient http;
	private final OkHttpClient stopHttp;
	private final Supplier<String> siteUrl;
	private final TokenSource tokens;
	private final String clientVersion;
	private final String userAgent;
	/** Calls being executed (the sync thread's): cancelled by {@link #beginStop()}. */
	private final Set<Call> inFlight = ConcurrentHashMap.newKeySet();

	public HttpSyncTransport(OkHttpClient http, Supplier<String> siteUrl, TokenSource tokens)
	{
		this(http, http, siteUrl, tokens, BuildInfo.get().version());
	}

	/**
	 * {@code http} for the rounds, {@code stopHttp} (short timeouts) once {@link #beginStop()} was called;
	 * {@code clientVersion} is sent as {@link SyncWire#CLIENT_HEADER}.
	 */
	public HttpSyncTransport(OkHttpClient http, OkHttpClient stopHttp, Supplier<String> siteUrl, TokenSource tokens,
		String clientVersion)
	{
		this.http = http;
		this.stopHttp = stopHttp == null ? http : stopHttp;
		this.siteUrl = siteUrl;
		this.tokens = tokens;
		this.clientVersion = clientVersion == null ? "dev" : clientVersion;
		this.userAgent = HttpHeaders.userAgent(this.clientVersion);
	}

	/**
	 * The plugin stops: calls in flight are cancelled (the round they belong to gives up), later calls use the stop
	 * client. Callable from any thread.
	 */
	public void beginStop()
	{
		http = stopHttp;
		for (Call c : inFlight)
		{
			c.cancel();
		}
	}

	@Override
	public SyncWire.Hello hello(Long since) throws IOException, SyncException
	{
		HttpUrl.Builder url = url("hello");
		if (since != null)
		{
			url.addQueryParameter("since", Long.toString(since));
		}
		JsonObject o = object(send(request(url.build(), true).get().build()));
		JsonObject limits = obj(o, "limits");
		JsonObject lease = obj(o, "lease");
		List<Integer> protocols = new ArrayList<>();
		for (JsonElement e : arr(o, "protocols"))
		{
			if (e.isJsonPrimitive() && e.getAsJsonPrimitive().isNumber())
			{
				protocols.add(e.getAsInt());
			}
		}
		return SyncWire.Hello.builder()
			.protocol(integer(o, "protocol", 0))
			.protocols(protocols)
			.schema(integer(o, "schema", 0))
			.taxVersion(integer(o, "taxVersion", 0))
			.minClient(str(o, "minClient"))
			.maxPushRecords(integer(limits, "pushRecords", 1000))
			.maxPull(integer(limits, "pullMax", 1000))
			.leaseTtlMs(number(lease, "ttlMs", 120_000))
			.leaseRenewMs(number(lease, "renewMs", 30_000))
			.seen(has(o, "features", "seen"))
			.tradeMoves(has(o, "features", "trade-moves"))
			.cursor(rev(o, "cursor"))
			// "resync": null is false (has() is true for a JSON null)
			.resync(bool(o, "resync"))
			.build();
	}

	@Override
	public SyncWire.Lease lease(String game, String accountId, String deviceId, boolean release, boolean playing, boolean idle)
		throws IOException, SyncException
	{
		JsonObject body = new JsonObject();
		body.addProperty("game", game);
		body.addProperty("accountId", accountId);
		body.addProperty("deviceId", deviceId);
		body.addProperty("op", release ? "release" : "acquire");
		body.addProperty("playing", playing);
		if (idle)
		{
			body.addProperty("idle", true);
		}
		JsonObject o = object(send(request(url("lease").build(), false).post(json(body.toString())).build()));
		return SyncWire.Lease.builder()
			.accountId(str(o, "accountId"))
			.held(bool(o, "held"))
			.epoch(number(o, "epoch", 0))
			.expiresAt(number(o, "expiresAt", 0))
			.acquiredRev(number(o, "acquiredRev", 0))
			.heldByOther(bool(o, "heldByOther"))
			.ttlMs(number(o, "ttlMs", 0))
			.expiresInMs(number(o, "expiresInMs", 0))
			.renewMs(number(o, "renewMs", 0))
			.rev(rev(o, "rev"))
			.build();
	}

	@Override
	public SyncWire.PushResponse push(String game, String deviceId, long since, Long seen, List<SyncLedger.Outgoing> records)
		throws IOException, SyncException
	{
		JsonArray array = new JsonArray();
		for (SyncLedger.Outgoing out : records)
		{
			array.add(encode(out));
		}
		JsonObject body = new JsonObject();
		body.addProperty("deviceId", deviceId);
		body.addProperty("game", game);
		body.addProperty("since", since);
		if (seen != null)
		{
			body.addProperty("seen", seen);
		}
		body.add("records", array);
		byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
		Request.Builder request = request(url("push").build(), false);
		if (bytes.length >= GZIP_FROM)
		{
			request.header("Content-Encoding", "gzip").post(RequestBody.create(JSON, gzip(bytes)));
		}
		else
		{
			request.post(RequestBody.create(JSON, bytes));
		}
		JsonObject o = object(send(request.build()));
		List<SyncResult> results = new ArrayList<>();
		for (JsonElement e : arr(o, "results"))
		{
			JsonObject r = e.getAsJsonObject();
			List<String> conflicts = new ArrayList<>();
			for (JsonElement c : arr(r, "conflicts"))
			{
				conflicts.add(c.getAsString());
			}
			results.add(new SyncResult(str(r, "k"), str(r, "id"), str(r, "status"),
				r.has("rev") && !r.get("rev").isJsonNull() ? r.get("rev").getAsLong() : null, str(r, "reason"), conflicts));
		}
		int sideVoids = 0;
		for (JsonElement ignored : arr(o, "sideVoids"))
		{
			sideVoids++;
		}
		return SyncWire.PushResponse.builder().results(results).sideVoids(sideVoids).base(rev(o, "base")).cursor(rev(o, "cursor"))
			.build();
	}

	@Override
	public SyncWire.PullPage pull(String game, long since, int limit) throws IOException, SyncException
	{
		HttpUrl url = url("pull")
			.addQueryParameter("game", game)
			.addQueryParameter("since", Long.toString(since))
			.addQueryParameter("limit", Integer.toString(limit))
			.build();
		JsonObject o = object(send(request(url, false).get().build()));
		List<SyncWire.Remote> records = new ArrayList<>();
		int unreadable = 0;
		for (JsonElement e : arr(o, "records"))
		{
			try
			{
				records.add(decode(e.getAsJsonObject()));
			}
			catch (RecordFormatException | IllegalStateException ex)
			{
				// a record this version can't read: skipped so the sync doesn't stall, and counted so the engine pulls
				// the page again once the plugin is updated
				unreadable++;
				log.warn("skipping an unreadable pulled record: {}", ex.getMessage());
			}
		}
		return SyncWire.PullPage.builder()
			.records(records)
			.cursor(number(o, "cursor", since))
			.hasMore(bool(o, "hasMore"))
			.unreadable(unreadable)
			.build();
	}

	// ------------------------------------------------------------------ encoding

	/**
	 * The record's codec JSON, its account when the journal implies it, and the journal's storage metadata (arrival
	 * {@code @a} and items {@code @i}, which the site keeps as unknown keys): another PC journals the line exactly as
	 * here, so its engine replays the same lines in the same order.
	 */
	public static JsonObject encode(SyncLedger.Outgoing out)
	{
		JsonObject json = RecordCodec.toJson(out.getRecord());
		if (!json.has("ac") && out.getAccount() != null && ACCOUNT_KINDS.contains(out.getRecord().kind()))
		{
			json.addProperty("ac", out.getAccount());
		}
		if (out.getArrivedAt() > 0)
		{
			json.addProperty(JournalLines.ARRIVAL, out.getArrivedAt());
		}
		if (out.getItems() != null && out.getItems().length > 0
			&& !java.util.Arrays.equals(out.getItems(), JournalLines.derivedItems(out.getRecord())))
		{
			JsonArray a = new JsonArray();
			for (int i : out.getItems())
			{
				a.add(i);
			}
			json.add(JournalLines.ITEMS, a);
		}
		return json;
	}

	/** A pulled record: its storage metadata taken out (see {@link #encode}), the rest decoded. */
	static SyncWire.Remote decode(JsonObject json)
	{
		Long arrival = null;
		int[] items = null;
		List<String> meta = new ArrayList<>();
		for (java.util.Map.Entry<String, JsonElement> en : json.entrySet())
		{
			if (en.getKey().startsWith("@"))
			{
				meta.add(en.getKey());
			}
		}
		if (!meta.isEmpty())
		{
			json = json.deepCopy();
			try
			{
				if (json.has(JournalLines.ARRIVAL))
				{
					arrival = json.get(JournalLines.ARRIVAL).getAsLong();
				}
				if (json.has(JournalLines.ITEMS) && json.get(JournalLines.ITEMS).isJsonArray())
				{
					JsonArray a = json.getAsJsonArray(JournalLines.ITEMS);
					items = new int[a.size()];
					for (int i = 0; i < items.length; i++)
					{
						items[i] = a.get(i).getAsInt();
					}
				}
			}
			catch (RuntimeException ex)
			{
				arrival = null;
				items = null;
			}
			for (String k : meta)
			{
				json.remove(k);
			}
		}
		return new SyncWire.Remote(RecordCodec.fromJson(json), arrival, items);
	}

	static byte[] gzip(byte[] bytes) throws IOException
	{
		ByteArrayOutputStream buffer = new ByteArrayOutputStream(bytes.length / 4 + 64);
		try (GZIPOutputStream gz = new GZIPOutputStream(buffer))
		{
			gz.write(bytes);
		}
		return buffer.toByteArray();
	}

	// ------------------------------------------------------------------ plumbing

	private HttpUrl.Builder url(String endpoint)
	{
		String base = siteUrl.get() == null ? "" : siteUrl.get().trim();
		if (base.endsWith("/"))
		{
			base = base.substring(0, base.length() - 1);
		}
		HttpUrl parsed = HttpUrl.parse(base + "/api/sync/v2/" + endpoint);
		if (parsed == null)
		{
			throw new IllegalStateException("bad site url: " + base);
		}
		return parsed.newBuilder();
	}

	private Request.Builder request(HttpUrl url, boolean tokenOptional) throws IOException, SyncException
	{
		Request.Builder builder = new Request.Builder().url(url)
			.header(HttpHeaders.USER_AGENT_HEADER, userAgent)
			.header(SyncWire.CLIENT_HEADER, clientVersion)
			.header(SyncWire.PROTOCOL_HEADER, protocols());
		String token = tokens.token();
		if (token != null)
		{
			builder.header("Authorization", "Bearer " + token);
		}
		else if (!tokenOptional)
		{
			throw new SyncException(401, "UNAUTHORIZED", "not signed in");
		}
		return builder;
	}

	private static RequestBody json(String text)
	{
		return RequestBody.create(JSON, text.getBytes(StandardCharsets.UTF_8));
	}

	/** {@code "2"}, or {@code "2,3"} once a plugin speaks several. */
	private static String protocols()
	{
		StringBuilder sb = new StringBuilder();
		for (Integer p : SyncWire.PROTOCOLS)
		{
			if (sb.length() > 0)
			{
				sb.append(',');
			}
			sb.append(p);
		}
		return sb.toString();
	}

	private String send(Request request) throws IOException, SyncException
	{
		Call call = http.newCall(request);
		inFlight.add(call);
		try (Response response = call.execute())
		{
			ResponseBody body = response.body();
			String raw = body == null ? "" : body.string();
			if (!response.isSuccessful())
			{
				throw error(response.code(), raw, response.header("Retry-After"));
			}
			return raw;
		}
		finally
		{
			inFlight.remove(call);
		}
	}

	static SyncException error(int status, String raw, String retryAfter)
	{
		String code = "HTTP_" + status;
		String message = raw == null ? "" : raw;
		boolean removed = false;
		try
		{
			JsonObject o = object(raw);
			JsonObject e = obj(o, "error");
			removed = e.has("removed") && e.get("removed").getAsBoolean();
			if (e.has("code"))
			{
				code = e.get("code").getAsString();
			}
			if (e.has("message"))
			{
				message = e.get("message").getAsString();
			}
		}
		catch (IOException | RuntimeException ignored)
		{
			// not our JSON error shape: keep the raw body
		}
		long wait = 0;
		try
		{
			wait = retryAfter == null ? 0 : Long.parseLong(retryAfter.trim());
		}
		catch (NumberFormatException ignored)
		{
			// an HTTP date: use the default backoff
		}
		return new SyncException(status, code, message.length() > 300 ? message.substring(0, 300) : message, wait, removed);
	}

	@SuppressWarnings("deprecation")
	private static JsonObject object(String raw) throws IOException
	{
		try
		{
			JsonElement e = new JsonParser().parse(raw);
			if (e == null || !e.isJsonObject())
			{
				throw new IOException("expected a JSON object");
			}
			return e.getAsJsonObject();
		}
		catch (JsonParseException | IllegalStateException ex)
		{
			throw new IOException("bad JSON from the site: " + ex.getMessage(), ex);
		}
	}

	private static JsonObject obj(JsonObject o, String key)
	{
		return o.has(key) && o.get(key).isJsonObject() ? o.getAsJsonObject(key) : new JsonObject();
	}

	private static Iterable<JsonElement> arr(JsonObject o, String key)
	{
		return o.has(key) && o.get(key).isJsonArray() ? o.getAsJsonArray(key) : Collections.emptyList();
	}

	private static String str(JsonObject o, String key)
	{
		return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : null;
	}

	private static boolean bool(JsonObject o, String key)
	{
		return o.has(key) && !o.get(key).isJsonNull() && o.get(key).getAsBoolean();
	}

	private static int integer(JsonObject o, String key, int fallback)
	{
		return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsInt() : fallback;
	}

	private static Long rev(JsonObject o, String key)
	{
		return o.has(key) && !o.get(key).isJsonNull() ? Long.valueOf(o.get(key).getAsLong()) : null;
	}

	/** Whether the list {@code key} has the word. */
	private static boolean has(JsonObject o, String key, String word)
	{
		for (JsonElement e : arr(o, key))
		{
			if (e.isJsonPrimitive() && word.equals(e.getAsString()))
			{
				return true;
			}
		}
		return false;
	}

	private static long number(JsonObject o, String key, long fallback)
	{
		return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsLong() : fallback;
	}
}
