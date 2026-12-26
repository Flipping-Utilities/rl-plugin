package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.storage.AccountState;
import com.flippingutilities.v2.storage.AccountStore;
import com.flippingutilities.v2.storage.JournalEntry;
import com.flippingutilities.v2.storage.JournalLines;
import com.flippingutilities.v2.storage.Months;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What the client that plays recorded of an order when it couldn't know yet that the site has another order under its id
 * ({@link TwoUnderOneId}). With two clients on one PC the one that syncs finds that out, and what the other one writes is still under the
 * first id, with numbers and units counted from what it had seen. Its lines come through the inbox, so they are judged here before they are
 * journaled:
 * <ul>
 * <li>while the site's fills are coming, they wait with what this PC had seen of the order before;</li>
 * <li>after that they go to the order they are of. The other client reads in the account's state which one that is ({@link #WENT_ON}).</li>
 * </ul>
 * An order's line says how many units it had, so units that are journaled already aren't journaled again, also when a client was killed in
 * between. Ledger thread.
 */
final class LateUnits
{
	/** {@code {<the first id>: <the order's own>}}, until the client that plays writes under the second. */
	private static final String WENT_ON = "wentOn";
	private static final String LINES = "w";
	/** {@link #numberTaken}: that was settled already, and the batch is read again. */
	private static final JsonObject SETTLED = new JsonObject();

	private LateUnits()
	{
	}

	private static JsonObject in(AccountState state, String key)
	{
		JsonElement section = state.json().get(LedgerSync.SECTION);
		JsonElement o = section != null && section.isJsonObject() ? section.getAsJsonObject().get(key) : null;
		return o != null && o.isJsonObject() ? o.getAsJsonObject() : null;
	}

	/** The id the order recorded here under {@code trade} has now, when that is another order's; else null. */
	static String otherId(AccountState state, String trade)
	{
		JsonObject o = in(state, WENT_ON);
		return o == null || !o.has(trade) ? null : o.get(trade).getAsString();
	}

	/** (The caller saves the state.) */
	static void note(AccountState state, String trade, String as)
	{
		JsonObject section = state.section(LedgerSync.SECTION);
		if (!section.has(WENT_ON))
		{
			section.add(WENT_ON, new JsonObject());
		}
		section.getAsJsonObject(WENT_ON).addProperty(trade, as);
	}

	private static String tradeOf(LedgerRecord r)
	{
		return r instanceof TradeRecord ? ((TradeRecord) r).getId() : r instanceof FillRecord ? ((FillRecord) r).getTradeId() : "";
	}

	/**
	 * What to journal now of a batch that the player's client recorded.
	 *
	 * @param dead positions of lines that count no more
	 * @param here it was recorded by this client, which goes on after what sync brings by itself
	 */
	static List<AccountStore.Append> judged(AccountRuntime a, Set<Long> dead, List<AccountStore.Append> batch, boolean here) throws IOException
	{
		JsonObject coming = in(a.store.state(), LedgerSync.OVERTAKEN), others = in(a.store.state(), WENT_ON);
		if (coming == null && others == null && (here || !a.store.state().json().has(LedgerSync.SECTION)))
		{
			return batch;
		}
		Map<String, List<AccountStore.Append>> byTrade = new LinkedHashMap<>();
		for (AccountStore.Append x : batch)
		{
			byTrade.computeIfAbsent(tradeOf(x.getRecord()), k -> new ArrayList<>()).add(x);
		}
		List<AccountStore.Append> out = new ArrayList<>();
		boolean changed = false;
		for (Map.Entry<String, List<AccountStore.Append>> e : byTrade.entrySet())
		{
			String trade = e.getKey(), as = otherId(a.store.state(), trade);
			JsonObject waits = coming == null ? null : coming.getAsJsonObject(trade);
			if (waits == null && as == null && !here)
			{
				waits = numberTaken(a, dead, trade, e.getValue());
				if (waits == SETTLED)
				{
					waits = null;
					as = trade;
				}
			}
			if (waits != null)
			{
				wait(waits, e.getValue());
				changed = true;
			}
			else if (as != null)
			{
				under(a, dead, as, e.getValue()).forEach(s -> out.add(new AccountStore.Append(s.getRecord(), s.getArrivedAt(), s.getItems())));
			}
			else
			{
				out.addAll(e.getValue());
				// (its client knows by now: what it writes under the first id after this is the first order)
				changed |= others != null && others.entrySet().removeIf(o -> o.getValue().getAsString().equals(trade));
			}
		}
		if (changed)
		{
			a.store.saveState(); // (before the inbox moves on: a batch that is read again adds nothing)
		}
		return out;
	}

	private static void wait(JsonObject order, List<AccountStore.Append> batch)
	{
		if (!order.has(LINES))
		{
			order.add(LINES, new JsonArray());
		}
		batch.forEach(x -> order.getAsJsonArray(LINES).add(JournalLines.encode(x.getRecord(), x.getArrivedAt(), x.getItems())));
	}

	/** The lines that wait with an order until its other fills are here, as they were recorded. */
	static List<AccountStore.Append> waiting(JsonObject order)
	{
		List<AccountStore.Append> out = new ArrayList<>();
		if (order.has(LINES))
		{
			for (JsonElement l : order.getAsJsonArray(LINES))
			{
				JournalLines.Decoded d = JournalLines.decode(l.getAsString(), 0);
				out.add(new AccountStore.Append(d.record, d.arrivedAt, d.items));
			}
		}
		return out;
	}

	/**
	 * The site's fills came between the other client's last look at the journal and this batch. One can have the number of the batch's fill,
	 * which would count for nothing. Or that number is free, and the units it is counted from aren't the ones that are here: the order would
	 * have more than its line says. It is as if it had been journaled before they came ({@link LedgerSync#OVERTAKEN}).
	 *
	 * @return null: it goes on after what is here
	 */
	private static JsonObject numberTaken(AccountRuntime a, Set<Long> dead, String trade, List<AccountStore.Append> batch) throws IOException
	{
		FillRecord fill = null;
		TradeRecord line = null;
		long more = 0;
		for (AccountStore.Append x : batch)
		{
			if (x.getRecord() instanceof FillRecord)
			{
				fill = fill == null ? (FillRecord) x.getRecord() : fill;
				more += ((FillRecord) x.getRecord()).getQty();
			}
			else
			{
				line = (TradeRecord) x.getRecord();
			}
		}
		if (fill == null)
		{
			return null;
		}
		FillRecord first = fill;
		TradeRecord says = line;
		List<JournalEntry> seen = new ArrayList<>(), own = new ArrayList<>();
		Map<Integer, FillRecord> there = new LinkedHashMap<>();
		boolean[] remote = {false}, read = {false};
		a.store.loadItem(first.getItemId(), arrivedFrom(line, first), e ->
		{
			if (!trade.equals(tradeOf(e.getRecord())))
			{
				return;
			}
			FillRecord f = e.getRecord() instanceof FillRecord ? (FillRecord) e.getRecord() : null;
			boolean before = f == null || f.getSeq() < first.getSeq(), counts = !dead.contains(e.getPosition());
			if (before && !e.isRemote())
			{
				own.add(e);
				read[0] |= f == null && says != null && counts && !isOlder((TradeRecord) e.getRecord(), says)
					&& ((TradeRecord) e.getRecord()).getUpdatedAt() >= says.getUpdatedAt();
			}
			if (before && counts)
			{
				seen.add(e);
			}
			if (f != null && counts)
			{
				remote[0] |= e.isRemote();
				there.putIfAbsent(f.getSeq(), f);
			}
		});
		FillRecord taken = there.get(first.getSeq());
		long units = there.values().stream().mapToLong(FillRecord::getQty).sum();
		if (!remote[0] || (taken != null ? taken.equals(first) : line == null || units + more <= line.getFilledQty()))
		{
			return null;
		}
		if (read[0])
		{
			return SETTLED; // (its line is here)
		}
		// (it can have counted from the fills of this PC that made way)
		List<JournalEntry> from = line != null && units(seen) + more != line.getFilledQty() && units(own) + more == line.getFilledQty() ? own : seen;
		for (AccountStore.Append x : batch)
		{
			from.add(new JournalEntry(Months.of(x.getArrivedAt()), -1, x.getArrivedAt(), new int[]{first.getItemId()}, x.getRecord(), false));
		}
		return LedgerSync.overtaken(a.store.state(), first, from);
	}

	/**
	 * The month from which the order's lines can have arrived, null: any. Another PC's clock can be behind, and a line is filed by when that PC
	 * recorded it.
	 */
	private static YearMonth arrivedFrom(TradeRecord order, FillRecord fill)
	{
		return order == null || order.getCreatedAt() <= 0 || order.getCreatedAt() > fill.getAtMax() ? null : Months.of(order.getCreatedAt()).minusMonths(1);
	}

	private static long units(List<JournalEntry> lines)
	{
		Map<Integer, Long> out = new LinkedHashMap<>();
		for (JournalEntry e : lines)
		{
			if (e.getRecord() instanceof FillRecord)
			{
				out.putIfAbsent(((FillRecord) e.getRecord()).getSeq(), ((FillRecord) e.getRecord()).getQty());
			}
		}
		return out.values().stream().mapToLong(Long::longValue).sum();
	}

	private static void lines(AccountRuntime a, Set<Long> dead, String trade, int item, AccountStore.Sink sink) throws IOException
	{
		a.store.loadItem(item, e ->
		{
			if (trade.equals(tradeOf(e.getRecord())) && !dead.contains(e.getPosition()))
			{
				sink.accept(e);
			}
		});
	}

	/** These lines as lines of the order {@code as}: only the units it doesn't have yet, after those it has. */
	static List<StoredRecord> under(AccountRuntime a, Set<Long> dead, String as, List<AccountStore.Append> batch) throws IOException
	{
		List<StoredRecord> out = new ArrayList<>();
		if (batch.isEmpty())
		{
			return out;
		}
		LedgerRecord r = batch.get(0).getRecord();
		int item = r instanceof TradeRecord ? ((TradeRecord) r).getItemId() : ((FillRecord) r).getItemId();
		TradeRecord[] known = {null};
		List<FillRecord> fills = new ArrayList<>();
		Set<Integer> seqs = new HashSet<>();
		lines(a, dead, as, item, e ->
		{
			if (e.getRecord() instanceof TradeRecord)
			{
				known[0] = (TradeRecord) e.getRecord();
			}
			else if (seqs.add(((FillRecord) e.getRecord()).getSeq()))
			{
				fills.add((FillRecord) e.getRecord());
			}
		});
		long units = fills.stream().mapToLong(FillRecord::getQty).sum(), spent = fills.stream().mapToLong(FillRecord::getSpent).sum(),
			until = fills.stream().mapToLong(FillRecord::getAtMax).max().orElse(0);
		int seq = fills.stream().mapToInt(FillRecord::getSeq).max().orElse(-1) + 1;
		TradeRecord t = null;
		for (AccountStore.Append x : batch)
		{
			if (x.getRecord() instanceof TradeRecord)
			{
				t = (TradeRecord) x.getRecord();
				TradeRecord now = known[0] == null ? t.toBuilder().id(as).build() : t.toBuilder().id(as).createdAt(known[0].getCreatedAt())
					.ticksToFirstFill(known[0].getTicksToFirstFill()).build();
				if (known[0] == null || !now.equals(known[0]) && !isOlder(t, known[0]))
				{
					out.add(StoredRecord.of(x.getArrivedAt(), new int[]{item}, now));
					known[0] = now;
				}
				continue;
			}
			FillRecord f = (FillRecord) x.getRecord();
			long more = t == null ? f.getQty() : t.getFilledQty() - units;
			if (more <= 0)
			{
				continue;
			}
			long coins = t == null ? f.getSpent() : Math.max(0, t.getSpent() - spent);
			out.add(StoredRecord.of(x.getArrivedAt(), new int[]{item}, f.toBuilder().tradeId(as).seq(seq++).qty(more).spent(coins)
				.atMin(more > f.getQty() ? Math.min(f.getAtMin(), until) : f.getAtMin()).build()));
			units += more;
			spent += coins;
			until = Math.max(until, f.getAtMax());
		}
		return out;
	}

	/** It was read before, or the order went on since. */
	private static boolean isOlder(TradeRecord t, TradeRecord known)
	{
		return t.getFilledQty() < known.getFilledQty() || t.getFilledQty() == known.getFilledQty() && t.getState() == TradeState.ACTIVE
			&& known.getState() != TradeState.ACTIVE;
	}
}
