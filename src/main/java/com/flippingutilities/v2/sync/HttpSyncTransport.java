package com.flippingutilities.v2.sync;

import com.flippingutilities.v2.model.Kinds;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.RecordCodec;
import com.flippingutilities.v2.model.RecordFormatException;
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
import java.util.function.Supplier;
import java.util.zip.GZIPOutputStream;
import lombok.extern.slf4j.Slf4j;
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

	private final OkHttpClient http;
	private final Supplier<String> siteUrl;
	private final TokenSource tokens;

	public HttpSyncTransport(OkHttpClient http, Supplier<String> siteUrl, TokenSource tokens)
	{
		this.http = http;
		this.siteUrl = siteUrl;
		this.tokens = tokens;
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
		return SyncWire.Hello.builder()
			.protocol(integer(o, "protocol", 0))
			.schema(integer(o, "schema", 0))
			.taxVersion(integer(o, "taxVersion", 0))
			.minClient(str(o, "minClient"))
			.maxPushRecords(integer(limits, "pushRecords", 1000))
			.maxPull(integer(limits, "pullMax", 1000))
			.leaseTtlMs(number(lease, "ttlMs", 120_000))
			.leaseRenewMs(number(lease, "renewMs", 30_000))
			.cursor(o.has("cursor") && !o.get("cursor").isJsonNull() ? o.get("cursor").getAsLong() : null)
			.resync(o.has("resync") && o.get("resync").getAsBoolean())
			.build();
	}

	@Override
	public SyncWire.Lease lease(String game, String accountId, String deviceId, boolean release)
		throws IOException, SyncException
	{
		JsonObject body = new JsonObject();
		body.addProperty("game", game);
		body.addProperty("accountId", accountId);
		body.addProperty("deviceId", deviceId);
		body.addProperty("op", release ? "release" : "acquire");
		JsonObject o = object(send(request(url("lease").build(), false).post(json(body.toString())).build()));
		return SyncWire.Lease.builder()
			.accountId(str(o, "accountId"))
			.held(bool(o, "held"))
			.epoch(number(o, "epoch", 0))
			.expiresAt(number(o, "expiresAt", 0))
			.acquiredRev(number(o, "acquiredRev", 0))
			.heldByOther(bool(o, "heldByOther"))
			.build();
	}

	@Override
	public SyncWire.PushResponse push(String game, String deviceId, long since, List<SyncLedger.Outgoing> records)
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
				r.has("rev") ? r.get("rev").getAsLong() : null, str(r, "reason"), conflicts));
		}
		List<String> sideVoids = new ArrayList<>();
		for (JsonElement e : arr(o, "sideVoids"))
		{
			sideVoids.add(str(e.getAsJsonObject(), "i"));
		}
		return SyncWire.PushResponse.builder().results(results).sideVoids(sideVoids).cursor(number(o, "cursor", 0)).build();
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
		for (JsonElement e : arr(o, "records"))
		{
			try
			{
				records.add(decode(e.getAsJsonObject()));
			}
			catch (RecordFormatException | IllegalStateException ex)
			{
				// a record this version can't read: skip it rather than stall the sync forever
				log.warn("skipping an unreadable pulled record: {}", ex.getMessage());
			}
		}
		return SyncWire.PullPage.builder()
			.records(records)
			.cursor(number(o, "cursor", since))
			.hasMore(bool(o, "hasMore"))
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
		Request.Builder builder = new Request.Builder().url(url).header("User-Agent", "FlippingUtilities");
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

	private String send(Request request) throws IOException, SyncException
	{
		try (Response response = http.newCall(request).execute())
		{
			ResponseBody body = response.body();
			String raw = body == null ? "" : body.string();
			if (!response.isSuccessful())
			{
				throw error(response.code(), raw, response.header("Retry-After"));
			}
			return raw;
		}
	}

	static SyncException error(int status, String raw, String retryAfter)
	{
		String code = "HTTP_" + status;
		String message = raw == null ? "" : raw;
		try
		{
			JsonObject o = object(raw);
			JsonObject e = obj(o, "error");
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
		return new SyncException(status, code, message.length() > 300 ? message.substring(0, 300) : message, wait);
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

	private static long number(JsonObject o, String key, long fallback)
	{
		return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsLong() : fallback;
	}
}
