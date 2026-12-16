package com.flippingutilities.v2.model;

import com.flippingutilities.v2.ledger.IdSource;
import com.flippingutilities.v2.ledger.Ledger;
import com.flippingutilities.v2.ledger.PriceSource;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Runs a ledger fixture case through the real engine ({@link Ledger}) and compares its state with {@code expected}
 * (docs/v2/records.md §17, "Semantics for runners"). Invariants are checked after every input line.
 */
public final class EngineFixtureRunner
{
	private EngineFixtureRunner()
	{
	}

	/** Problems found running the case (empty = it passes). */
	public static List<String> run(JsonObject c, boolean reversed)
	{
		List<String> problems = new ArrayList<>();
		List<JsonObject> input = new ArrayList<>();
		for (JsonElement e : c.getAsJsonArray("input"))
		{
			input.add(e.getAsJsonObject());
		}
		if (reversed)
		{
			// fifo_v2 cases only: feed the lines backwards, then recalculate everything
			List<JsonObject> rev = new ArrayList<>(input);
			Collections.reverse(rev);
			Ledger l = feed(c, rev, problems);
			l.apply(null, DecisionRecord.builder().id("rematch-all").type(DecisionType.EDIT).op(DecisionOp.REMATCH)
				.pinned(true).madeAt(Long.MAX_VALUE / 2).origin(Origin.USER).build(), Long.MAX_VALUE / 2);
			compare(l, c.getAsJsonObject("expected"), "reversed+rematch", problems);
			return problems;
		}
		Ledger l = feed(c, input, problems);
		compare(l, c.getAsJsonObject("expected"), "expected", problems);
		if (c.has("checkpoints"))
		{
			for (JsonElement e : c.getAsJsonArray("checkpoints"))
			{
				JsonObject cp = e.getAsJsonObject();
				int after = cp.get("after").getAsInt();
				Ledger p = feed(c, input.subList(0, after), problems);
				compare(p, cp.getAsJsonObject("expected"), "checkpoint after " + after, problems);
			}
		}
		return problems;
	}

	static Ledger feed(JsonObject c, List<JsonObject> lines, List<String> problems)
	{
		JsonObject settings = c.has("settings") ? c.getAsJsonObject("settings") : new JsonObject();
		long window = settings.has("autoRematchWindowMs") ? settings.get("autoRematchWindowMs").getAsLong() : Ledger.DAY_MS;
		Ledger l = new Ledger(window, IdSource.sequential("x"), prices(c));
		return feed(l, lines, problems);
	}

	/** The case's price table ({@code settings.prices}) as a price source. */
	static PriceSource prices(JsonObject c)
	{
		JsonObject settings = c.has("settings") ? c.getAsJsonObject("settings") : new JsonObject();
		TreeMap<Integer, TreeMap<Long, Long>> prices = new TreeMap<>();
		if (settings.has("prices"))
		{
			for (JsonElement e : settings.getAsJsonArray("prices"))
			{
				JsonObject p = e.getAsJsonObject();
				prices.computeIfAbsent(p.get("it").getAsInt(), k -> new TreeMap<>()).put(p.get("at").getAsLong(), p.get("p").getAsLong());
			}
		}
		PriceSource ps = (item, at) -> {
			TreeMap<Long, Long> m = prices.get(item);
			if (m == null)
			{
				return null;
			}
			java.util.Map.Entry<Long, Long> e = m.floorEntry(at);
			return e == null ? null : e.getValue();
		};
		return ps;
	}

	static Ledger feed(Ledger l, List<JsonObject> lines, List<String> problems)
	{
		long lastArrival = 0;
		int n = 0;
		for (JsonObject raw : lines)
		{
			n++;
			JsonObject line = V2Fixtures.stripMeta(raw);
			LedgerRecord r = RecordCodec.fromJson(line);
			long arr = raw.has("@arr") ? raw.get("@arr").getAsLong() : defaultArrival(r, lastArrival);
			lastArrival = arr;
			try
			{
				List<LedgerRecord> out = l.apply(null, r, arr);
				for (LedgerRecord o : out)
				{
					List<String> p = RecordValidator.problems(o);
					if (!p.isEmpty())
					{
						problems.add("line " + n + ": engine wrote an invalid record " + RecordCodec.encode(o) + " " + p);
					}
				}
			}
			catch (RuntimeException ex)
			{
				problems.add("line " + n + " threw " + ex);
			}
			List<String> inv = l.checkInvariants();
			if (!inv.isEmpty())
			{
				problems.add("line " + n + ": invariants " + inv);
			}
		}
		return l;
	}

	static long defaultArrival(LedgerRecord r, long last)
	{
		if (r instanceof FillRecord)
		{
			return ((FillRecord) r).getAtMax();
		}
		if (r instanceof TradeRecord)
		{
			return ((TradeRecord) r).getUpdatedAt();
		}
		if (r instanceof MovementRecord)
		{
			return ((MovementRecord) r).getAt();
		}
		if (r instanceof DecisionRecord)
		{
			return ((DecisionRecord) r).getMadeAt();
		}
		if (r instanceof PolicyRecord)
		{
			return ((PolicyRecord) r).getSince();
		}
		return last;
	}

	static void compare(Ledger l, JsonObject expected, String where, List<String> problems)
	{
		Set<String> want = new TreeSet<>();
		List<String> wantList = new ArrayList<>();
		for (JsonElement e : expected.getAsJsonArray("transactions"))
		{
			wantList.add(normalize(e.getAsJsonObject()));
		}
		List<String> gotList = new ArrayList<>();
		for (TransactionRecord t : l.transactions())
		{
			gotList.add(normalize(RecordCodec.toJson(t)));
		}
		Collections.sort(wantList);
		Collections.sort(gotList);
		if (!wantList.equals(gotList))
		{
			problems.add(where + ": transactions differ\n  want " + wantList + "\n  got  " + gotList);
		}
		Set<String> wantU = new TreeSet<>();
		if (expected.has("unfunded"))
		{
			for (JsonElement e : expected.getAsJsonArray("unfunded"))
			{
				JsonObject u = e.getAsJsonObject();
				wantU.add(u.get("r").getAsString() + "[" + u.get("u0") + "," + u.get("u1") + ")");
			}
			Set<String> gotU = new TreeSet<>();
			for (Ledger.OpenUnits u : l.unfunded())
			{
				gotU.add(u.ref + "[" + u.from + "," + u.to + ")");
			}
			if (!wantU.equals(gotU))
			{
				problems.add(where + ": unfunded differ: want " + wantU + " got " + gotU);
			}
		}
		if (expected.has("lots"))
		{
			Set<String> wantL = new TreeSet<>();
			for (JsonElement e : expected.getAsJsonArray("lots"))
			{
				JsonObject u = e.getAsJsonObject();
				wantL.add(u.get("r").getAsString() + "[" + u.get("u0") + "," + u.get("u1") + ")" + u.get("pl").getAsString()
					+ " c=" + (u.has("c") ? u.get("c").getAsString() : "null"));
			}
			Set<String> gotL = new TreeSet<>();
			for (Ledger.OpenUnits u : l.openLots())
			{
				gotL.add(u.ref + "[" + u.from + "," + u.to + ")" + u.pool.wire() + " c=" + u.value());
			}
			if (!wantL.equals(gotL))
			{
				problems.add(where + ": lots differ: want " + wantL + " got " + gotL);
			}
		}
		if (expected.has("movements"))
		{
			Set<String> wantM = new TreeSet<>();
			for (JsonElement e : expected.getAsJsonArray("movements"))
			{
				wantM.add(e.getAsJsonObject().toString());
			}
			Set<String> gotM = new TreeSet<>();
			for (MovementRecord m : l.engineMovements())
			{
				gotM.add(RecordCodec.toJson(m).toString());
			}
			if (!wantM.equals(gotM))
			{
				problems.add(where + ": engine movements differ: want " + wantM + " got " + gotM);
			}
		}
		if (expected.has("profit") && expected.get("profit").getAsLong() != l.profit())
		{
			problems.add(where + ": profit want " + expected.get("profit") + " got " + l.profit());
		}
		if (expected.has("suggestions"))
		{
			Set<String> keys = new TreeSet<>();
			for (SuggestionRecord s : l.suggestions())
			{
				keys.add(s.getKey());
			}
			for (JsonElement e : expected.getAsJsonArray("suggestions"))
			{
				if (!keys.contains(e.getAsString()))
				{
					problems.add(where + ": missing suggestion " + e.getAsString() + " (have " + keys + ")");
				}
			}
		}
	}

	/** Drops i/cr/sup/pv/n; sorts legs by (ref, from) except a recipe with a tree. */
	static String normalize(JsonObject x)
	{
		JsonObject j = x.deepCopy();
		for (String k : new String[]{"i", "cr", "sup", "pv", "n"})
		{
			j.remove(k);
		}
		boolean keepOrder = j.has("tree");
		if (!keepOrder)
		{
			for (String k : new String[]{"in", "out", "mk"})
			{
				if (j.has(k))
				{
					List<JsonArray> legs = new ArrayList<>();
					j.getAsJsonArray(k).forEach(e -> legs.add(e.getAsJsonArray()));
					legs.sort((a, b) -> {
						int r = a.get(0).getAsString().compareTo(b.get(0).getAsString());
						return r != 0 ? r : Long.compare(a.get(1).getAsLong(), b.get(1).getAsLong());
					});
					JsonArray sorted = new JsonArray();
					legs.forEach(sorted::add);
					j.add(k, sorted);
				}
			}
		}
		return new TreeMap<>(toMap(j)).toString();
	}

	private static java.util.Map<String, String> toMap(JsonObject j)
	{
		java.util.Map<String, String> m = new TreeMap<>();
		for (java.util.Map.Entry<String, JsonElement> e : j.entrySet())
		{
			m.put(e.getKey(), e.getValue().toString());
		}
		return m;
	}
}
