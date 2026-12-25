package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.RecordCodec;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.model.TransactionRecord;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * {@link DerivedState#getEngineState()}: what the engine needs besides open lots to continue in order without old
 * months loaded. Book watermarks (last matched outflow, pending late data), merch_next progress and open shorts with
 * their sale's facts. Compact JSON, Gson tree API only.
 */
final class EngineStateCodec
{
	private EngineStateCodec()
	{
	}

	/** What {@link #seed} found besides what goes into the ledger. */
	static final class Seeded
	{
		final List<int[]> ties = new ArrayList<>();
		/** The accounts here that the account was linked with when its state was saved. */
		final Set<String> linked = new HashSet<>();
		/** {@link EngineState#notApplied} of the account. */
		final Map<String, EngineState.NotApplied> notApplied = new HashMap<>();
		/** {@link SyncRoles#saveWaiting}, when there was something. */
		JsonObject waits;
	}

	private static final String LINKED = "with";

	/**
	 * State of the given books, restricted to one account's shorts and open trades (null = every account).
	 *
	 * @param waits {@link SyncRoles#saveWaiting}, or null
	 */
	static String encode(Ledger l, Set<String> bookKeys, String account, List<int[]> ties, Set<String> linked,
		Map<String, EngineState.NotApplied> notApplied, JsonObject waits)
	{
		JsonObject o = new JsonObject();
		o.addProperty("v", 1);
		JsonArray with = new JsonArray();
		new TreeSet<>(linked).forEach(with::add);
		o.add(LINKED, with);
		JsonArray books = new JsonArray();
		for (Book b : l.exportBooks(bookKeys))
		{
			JsonArray a = new JsonArray();
			a.add(b.scope);
			a.add(b.item);
			a.add(key(b.lastOutflow));
			a.add(b.lateFrom == null ? JsonNull.INSTANCE : key(b.lateFrom));
			JsonArray an = new JsonArray();
			b.lateAnchors.forEach(an::add);
			a.add(an);
			books.add(a);
		}
		o.add("books", books);
		JsonObject merch = new JsonObject();
		for (Map.Entry<String, Long> e : l.merchProgress().entrySet())
		{
			if (e.getValue() != 0)
			{
				merch.addProperty(e.getKey(), e.getValue());
			}
		}
		o.add("merch", merch);
		JsonArray shorts = new JsonArray();
		for (Ledger.ShortState s : l.exportShorts(bookKeys))
		{
			if (account != null && !account.equals(s.account))
			{
				continue;
			}
			JsonObject j = new JsonObject();
			j.add("x", RecordCodec.toJson(s.tx));
			j.addProperty("r", s.saleRef);
			j.addProperty("ac", s.account);
			j.addProperty("it", s.item);
			j.addProperty("q", s.qty);
			if (s.total != null)
			{
				j.addProperty("t", s.total);
			}
			j.addProperty("tx", s.tax);
			j.addProperty("o", s.orderTime);
			j.addProperty("c", s.tieCreated);
			shorts.add(j);
		}
		o.add("shorts", shorts);
		// trades still running: their fills keep arriving after their month left the hot window
		JsonArray trades = new JsonArray();
		for (TradeRecord t : l.trades().values())
		{
			if (t.getState() == TradeState.ACTIVE && (account == null || account.equals(t.getAccount())))
			{
				trades.add(RecordCodec.toJson(t));
			}
		}
		o.add("trades", trades);
		JsonArray ts = new JsonArray();
		for (int[] t : ties)
		{
			JsonArray a = new JsonArray();
			for (int i : t)
			{
				a.add(i);
			}
			ts.add(a);
		}
		o.add("ties", ts);
		if (!notApplied.isEmpty())
		{
			JsonObject na = new JsonObject();
			notApplied.forEach((id, n) ->
			{
				JsonArray a = new JsonArray();
				a.add(n.item);
				a.add(n.at);
				na.add(id, a);
			});
			o.add("notApplied", na);
		}
		if (waits != null)
		{
			o.add("waits", waits);
		}
		return o.toString();
	}

	/** Seeds a hot ledger from an encoded state. */
	@SuppressWarnings("deprecation")
	static Seeded seed(Ledger l, String encoded)
	{
		Seeded out = new Seeded();
		if (encoded == null || encoded.isEmpty())
		{
			return out;
		}
		JsonObject o = new JsonParser().parse(encoded).getAsJsonObject();
		for (JsonElement e : o.getAsJsonArray("books"))
		{
			JsonArray a = e.getAsJsonArray();
			List<String> anchors = new ArrayList<>();
			a.get(4).getAsJsonArray().forEach(x -> anchors.add(x.getAsString()));
			l.seedBook(a.get(0).getAsString(), a.get(1).getAsInt(), key(a.get(2)),
				a.get(3).isJsonNull() ? null : key(a.get(3)), anchors);
		}
		for (Map.Entry<String, JsonElement> e : o.getAsJsonObject("merch").entrySet())
		{
			l.seedMerchProgress(e.getKey(), e.getValue().getAsLong());
		}
		for (JsonElement e : o.getAsJsonArray("shorts"))
		{
			JsonObject j = e.getAsJsonObject();
			TransactionRecord x = (TransactionRecord) RecordCodec.fromJson(j.getAsJsonObject("x"));
			l.seedShort(x, j.get("r").getAsString(), j.get("ac").getAsString(), j.get("it").getAsInt(), j.get("q").getAsLong(),
				j.has("t") ? j.get("t").getAsLong() : null, j.get("tx").getAsLong(), j.get("o").getAsLong(), j.get("c").getAsLong());
		}
		if (o.has("trades"))
		{
			for (JsonElement e : o.getAsJsonArray("trades"))
			{
				l.restoreChoice(RecordCodec.fromJson(e.getAsJsonObject()), 0);
			}
		}
		if (o.has("notApplied"))
		{
			o.getAsJsonObject("notApplied").entrySet().forEach(e -> out.notApplied.put(e.getKey(),
				new EngineState.NotApplied(e.getValue().getAsJsonArray().get(0).getAsInt(), e.getValue().getAsJsonArray().get(1).getAsLong())));
		}
		if (o.has("ties"))
		{
			for (JsonElement e : o.getAsJsonArray("ties"))
			{
				JsonArray a = e.getAsJsonArray();
				int[] t = new int[a.size()];
				for (int i = 0; i < t.length; i++)
				{
					t[i] = a.get(i).getAsInt();
				}
				out.ties.add(t);
			}
		}
		if (o.has(LINKED))
		{
			o.getAsJsonArray(LINKED).forEach(e -> out.linked.add(e.getAsString()));
		}
		if (o.has("waits"))
		{
			out.waits = o.getAsJsonObject("waits");
		}
		return out;
	}

	private static JsonArray key(OKey k)
	{
		JsonArray a = new JsonArray();
		a.add(k.time);
		a.add(k.cls);
		a.add(k.created);
		a.add(k.id);
		a.add(k.seq);
		return a;
	}

	private static OKey key(JsonElement e)
	{
		JsonArray a = e.getAsJsonArray();
		return new OKey(a.get(0).getAsLong(), a.get(1).getAsInt(), a.get(2).getAsLong(), a.get(3).getAsString(), a.get(4).getAsInt());
	}
}
