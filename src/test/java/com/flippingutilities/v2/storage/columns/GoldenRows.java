package com.flippingutilities.v2.storage.columns;

import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.model.TxState;
import com.flippingutilities.v2.model.WriteoffMode;
import com.flippingutilities.v2.storage.JournalLines;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.UnaryOperator;

/**
 * Lines that take columns, for the golden file: one for each field and value columns may hold, alone, then all fields
 * together. {@link #EVERYTHING} is what they must cover; a line with a rarer field or value would become text and prove
 * nothing about the columns, so {@link #covered} looks at column rows only.
 */
final class GoldenRows
{
	/** "kind.key", "kind.key=value" and the special cases, frozen with version 1 of the format. */
	static final Set<String> EVERYTHING = new TreeSet<>(Arrays.asList((
		"t.i t.ac t.it t.b t.sl t.p t.q t.f t.sp t.st t.c t.u t.tk t.src t.x t.del t.est t.@a t.@s t.x+del"
			+ " t.b=true t.b=false t.st=ACTIVE t.st=COMPLETE t.st=CANCELLED"
			+ " f.t f.s f.ac f.it f.b f.q f.sp f.a0 f.a1 f.ql f.est f.@a f.@s f.b=true f.b=false"
			+ " f.ql=live f.ql=offline f.ql=legacy"
			+ " x.i x.ac x.ty x.st x.m x.pl x.in x.out x.c x.pr x.tx x.oc x.rt x.pf x.oa x.a x.wm x.why x.pv x.sup x.cr x.@a x.@i x.@s"
			+ " x.oc+rt x.untagged x.unevenIn x.unevenOut x.otherRef x.pv=decision x.pv=fifo"
			+ " x.ty=flip x.ty=reverse x.ty=recipe x.ty=alch x.ty=trade x.ty=transfer x.ty=writeoff x.ty=produced"
			+ " x.st=awaiting_rebuy x.m=v2 x.m=user x.m=legacy x.pl=merch x.pl=personal x.wm=loss x.wm=close").split(" ")));

	private static final int ITEM = 4151;
	private static final long AT = 1_767_300_000_000L;

	private final List<String> out = new ArrayList<>();
	private int ids;

	private GoldenRows()
	{
	}

	static List<String> lines()
	{
		GoldenRows r = new GoldenRows();
		r.trades();
		r.fills();
		r.transactions();
		return r.out;
	}

	private String id()
	{
		return String.format("%08x-1111-4222-8333-%012x", 0xabc00000L + ++ids, ids * 7919L);
	}

	private void add(LedgerRecord r)
	{
		out.add(JournalLines.encode(r, JournalLines.naturalTime(r), null, false));
	}

	private void add(LedgerRecord r, long arrivedAt, int[] items, boolean remote)
	{
		out.add(JournalLines.encode(r, arrivedAt, items, remote));
	}

	private TradeRecord trade(UnaryOperator<TradeRecord.TradeRecordBuilder> with)
	{
		long at = AT + ids * 1000L;
		return with.apply(TradeRecord.builder().id(id()).itemId(ITEM).buy(true).totalQty(9).filledQty(7).spent(1_000_003)
			.state(TradeState.COMPLETE).createdAt(at - 777).updatedAt(at)).build();
	}

	private void trades()
	{
		List<UnaryOperator<TradeRecord.TradeRecordBuilder>> one = Arrays.asList(b -> b, b -> b.account("golden"), b -> b.buy(false),
			b -> b.slot(5), b -> b.offerPrice(142_858L), b -> b.ticksToFirstFill(12), b -> b.source("plugin"), b -> b.excluded(true),
			b -> b.deleted(true), b -> b.extra("{\"est\":1}"), b -> b.state(TradeState.ACTIVE), b -> b.state(TradeState.CANCELLED));
		one.forEach(w -> add(trade(w)));
		TradeRecord all = trade(b -> b.account("golden").slot(3).offerPrice(150_000L).ticksToFirstFill(4).source("site").excluded(true)
			.deleted(true).extra("{\"est\":1}"));
		add(all);
		add(all, all.getUpdatedAt() + 55, null, false);
		add(trade(b -> b), AT + 999, null, true);
	}

	private FillRecord fill(String trade, int seq, UnaryOperator<FillRecord.FillRecordBuilder> with)
	{
		long at = AT + ids * 1000L;
		return with.apply(FillRecord.builder().tradeId(trade).seq(seq).itemId(ITEM).buy(true).qty(7).spent(1_000_003).atMin(at).atMax(at)
			.quality(Quality.LIVE)).build();
	}

	private void fills()
	{
		List<UnaryOperator<FillRecord.FillRecordBuilder>> one = Arrays.asList(b -> b, b -> b.account("golden"), b -> b.buy(false),
			b -> b.atMax(AT + 5_000_000), b -> b.extra("{\"est\":1}"), b -> b.quality(Quality.OFFLINE), b -> b.quality(Quality.LEGACY));
		String trade = id();
		int seq = 0;
		for (UnaryOperator<FillRecord.FillRecordBuilder> w : one)
		{
			add(fill(trade, seq++, w));
		}
		FillRecord all = fill(id(), 1, b -> b.account("golden").atMax(AT + 9_000_000).extra("{\"est\":1}").quality(Quality.OFFLINE));
		add(all, all.getAtMax() + 55, null, true);
	}

	/** A purchase and a sale of 7 units whose totals don't divide, then a transaction taking units 2 to 5 of each. */
	private void transaction(UnaryOperator<TransactionRecord.TransactionRecordBuilder> with, long late, int[] items, boolean remote)
	{
		String buy = id();
		String sell = id();
		add(fill(buy, 0, b -> b.spent(1_000_005)));
		add(fill(sell, 0, b -> b.buy(false).spent(1_300_001)));
		TransactionRecord x = with.apply(TransactionRecord.builder().id(id()).type(TxKind.FLIP).method(Method.V2)
			.input(Leg.of("f:" + buy + ":0", 2, 5)).output(Leg.of("f:" + sell + ":0", 2, 5))
			.cost(428_574L).proceeds(557_143L).tax(11_142).profit(117_427L).closedAt(AT + ids * 1000L)).build();
		add(x, JournalLines.naturalTime(x) + late, items, remote);
	}

	private void transactions()
	{
		int[] tagged = {ITEM};
		List<UnaryOperator<TransactionRecord.TransactionRecordBuilder>> one = new ArrayList<>(Arrays.asList(b -> b,
			b -> b.account("golden"), b -> b.state(TxState.AWAITING_REBUY), b -> b.otherCost(31), b -> b.retained(17),
			b -> b.openedAt(AT - 5), b -> b.reason("gone"), b -> b.provenance("fifo@1"), b -> b.provenance("decision:" + id()),
			b -> b.supersedes(id()), b -> b.createdAt(AT + 77), b -> b.cost(null).profit(null), b -> b.proceeds(null).profit(null),
			b -> b.input(Leg.of("m:" + id(), 0, 4))));
		for (TxKind k : TxKind.values())
		{
			one.add(b -> b.type(k));
		}
		for (Method m : Method.values())
		{
			one.add(b -> b.method(m));
		}
		for (Pool p : Pool.values())
		{
			one.add(b -> b.pool(p));
		}
		for (WriteoffMode m : WriteoffMode.values())
		{
			one.add(b -> b.type(TxKind.WRITEOFF).writeoffMode(m));
		}
		one.forEach(w -> transaction(w, 0, tagged, false));
		UnaryOperator<TransactionRecord.TransactionRecordBuilder> all = b -> b.account("golden").state(TxState.AWAITING_REBUY)
			.method(Method.USER).pool(Pool.MERCH).otherCost(31).retained(17).openedAt(AT - 5).writeoffMode(WriteoffMode.LOSS).reason("gone")
			.provenance("decision:" + id()).supersedes(id()).createdAt(AT + 77);
		transaction(all, 55, tagged, true);
		transaction(all, 55, new int[]{2, ITEM, 11_840}, false);
		transaction(all, 0, null, false);
		transaction(b -> b, 0, null, false);
	}

	/**
	 * The store's reading of a line: a transaction that doesn't name its items gets them from its fills. These lines are of one
	 * item, so its number is enough here.
	 */
	static JournalLines.Decoded decode(String line)
	{
		JournalLines.Decoded d;
		try
		{
			d = JournalLines.decode(line, 0);
		}
		catch (RuntimeException e)
		{
			return null;
		}
		return d.record instanceof TransactionRecord && d.items.length == 0
			? new JournalLines.Decoded(d.record, d.arrivedAt, new int[]{ITEM}, d.remote, true) : d;
	}

	/** What the lines, each stored as a column row, cover of {@link #EVERYTHING}. */
	static Set<String> covered(List<String> columnRows)
	{
		Set<String> out = new TreeSet<>();
		Map<String, long[]> fills = new HashMap<>();
		for (String line : columnRows)
		{
			JsonObject o = new JsonParser().parse(line).getAsJsonObject();
			String k = o.get("k").getAsString();
			for (Map.Entry<String, JsonElement> e : o.entrySet())
			{
				out.add(k + "." + e.getKey());
				if (e.getValue().isJsonPrimitive())
				{
					out.add(k + "." + e.getKey() + "=" + e.getValue().getAsString().replaceFirst("[:@].*", ""));
				}
			}
			for (String[] both : new String[][]{{"x", "del"}, {"oc", "rt"}})
			{
				if (o.has(both[0]) && o.has(both[1]))
				{
					out.add(k + "." + both[0] + "+" + both[1]);
				}
			}
			if (k.equals("f"))
			{
				fills.put("f:" + o.get("t").getAsString() + ":" + o.get("s").getAsLong(),
					new long[]{o.get("q").getAsLong(), o.get("sp").getAsLong()});
			}
			else if (k.equals("x"))
			{
				if (!o.has("@i"))
				{
					out.add("x.untagged");
				}
				legs(o.getAsJsonArray("in"), fills, "x.unevenIn", out);
				legs(o.getAsJsonArray("out"), fills, "x.unevenOut", out);
			}
		}
		return out;
	}

	/** Notes the legs from inside a fill whose gp depends on how the fill's total is split. */
	private static void legs(JsonArray legs, Map<String, long[]> fills, String uneven, Set<String> out)
	{
		for (JsonElement e : legs == null ? new JsonArray() : legs)
		{
			JsonArray leg = e.getAsJsonArray();
			long[] fill = fills.get(leg.get(0).getAsString());
			if (fill == null)
			{
				out.add("x.otherRef");
				continue;
			}
			long from = leg.get(1).getAsLong();
			long to = leg.get(2).getAsLong();
			long share = fill[1] * to / fill[0] - fill[1] * from / fill[0];
			if (from > 0 && share != fill[1] * (to - from) / fill[0])
			{
				out.add(uneven);
			}
		}
	}
}
