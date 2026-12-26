package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.Edits;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.storage.AccountStore;
import com.flippingutilities.v2.storage.JournalEntry;
import com.flippingutilities.v2.storage.JournalLines;
import com.flippingutilities.v2.storage.LongIntMap;
import com.flippingutilities.v2.storage.Months;
import java.io.IOException;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Orders of a 1.x file from before 1.x gave them ids, that another PC sent under other ones. 1.x gave such an order a random id at a
 * later start: another one on each PC that had a copy of the file. They are the same order when item, side, slot, time, units and gp
 * are: a slot holds one order at a time, so equal ones are one that a file has twice. As many of them as both sides have are the same;
 * those one side has more go up. Later orders are never compared: their id is their own.
 * <p>
 * Read in two rounds over the months of that time: which ids are on one side only, and only then what those orders say. An order can have
 * come later than that, to the site or to this PC (imported late, taken over with an old file): when one side has some that the other
 * doesn't, all months are read.
 */
final class OldOrders
{
	/** 1.x has ids since January 2022, in the version players got when their client started again: from here on every order has its own. */
	static final long NAMED_SINCE = 1_646_092_800_000L; // 2022-03-01
	private static final YearMonth LAST = YearMonth.of(2022, 3);
	private static final int KNOWN = 1;
	private static final int SENT = 2;

	private final LongIntMap here = new LongIntMap(1 << 10);
	private final LongIntMap there = new LongIntMap(1 << 10);
	/** Item, side, slot, time, units and gp -> the ids on that side. */
	private final Map<String, List<String>> ours = new TreeMap<>();
	private final Map<String, List<String>> theirs = new HashMap<>();
	private final List<Long> idsThere = new ArrayList<>();
	/** Trades that were marked as given back, or taken again since: when that was, and whether it is given back now ({@link GivenBack}). */
	private final Map<String, TradeRecord> moved = new HashMap<>();
	/** Those of this PC that never go up as this account's. */
	private final Set<String> others = new HashSet<>();
	/** The site has orders this PC doesn't: otherwise there is nothing to compare, only to count. */
	private boolean compared;
	private boolean allMonths;
	/** The orders of the 1.x files of an account that took one over, or null. */
	private final Set<String> ofFiles;
	private int unmatched;
	private boolean second;
	private int month;
	private long resume = -1;

	/**
	 * @param allMonths the site has old orders that came after that time ({@link #isLate})
	 * @param ofFiles   for an account that took over a 1.x file, the ids of its files' orders ({@link Claims#orders}), else null. Another PC
	 *                  can have sent the account's copy of that file before: what this PC had pulled of it went along as its own lines
	 */
	OldOrders(boolean allMonths, Set<String> ofFiles)
	{
		this.allMonths = allMonths;
		this.ofFiles = ofFiles;
	}

	static boolean isLate(long arrivedAt)
	{
		return Months.of(arrivedAt).isAfter(LAST);
	}

	static boolean isOld(TradeRecord t)
	{
		return t.getUpdatedAt() < NAMED_SINCE;
	}

	/**
	 * One slice; true when there is more. Ledger thread.
	 *
	 * @param sent  the site has this line of the PC
	 * @param never it doesn't go up as this account's: another one of this computer has the order too ({@link SharedTrades})
	 */
	boolean read(AccountStore store, Set<Long> dead, Predicate<JournalEntry> sent, Predicate<TradeRecord> never, long deadline) throws IOException
	{
		List<YearMonth> months = store.months().stream().filter(m -> allMonths || !m.isAfter(LAST)).collect(Collectors.toList());
		for (; month < months.size(); month++, resume = -1)
		{
			long[] stoppedAt = {-1};
			store.scanMonthFrom(months.get(month), Math.max(0, resume), en ->
			{
				if (System.nanoTime() > deadline)
				{
					stoppedAt[0] = JournalLines.offsetOf(en.getPosition());
					throw AccountStore.StopScan.INSTANCE;
				}
				if (en.getRecord() instanceof TradeRecord && isOld((TradeRecord) en.getRecord()) && !dead.contains(en.getPosition()))
				{
					note((TradeRecord) en.getRecord(), en, sent, never);
				}
			});
			if (stoppedAt[0] >= 0)
			{
				resume = stoppedAt[0];
				return true;
			}
		}
		return false;
	}

	private void note(TradeRecord t, JournalEntry en, Predicate<JournalEntry> sent, Predicate<TradeRecord> never)
	{
		long id = LongIntMap.hash(t.getId());
		boolean theirs = en.isRemote() || ofFiles != null && !ofFiles.contains(t.getId()) && sent.test(en);
		if (t.wasGivenBack())
		{
			moved.merge(t.getId(), t, (x, y) -> Edits.markedAt(x) > Edits.markedAt(y) ? x : y);
		}
		if (!second)
		{
			if (theirs)
			{
				there.put(id, KNOWN);
				idsThere.add(id);
			}
			else
			{
				here.put(id, sent.test(en) ? SENT : Math.max(KNOWN, here.get(id, 0)));
			}
			return;
		}
		if (theirs ? here.get(id, 0) == 0 : here.get(id, 0) == KNOWN && there.get(id, 0) == 0)
		{
			// (compared all the same: the site can have it as this account's under another id, and then it isn't the other account's)
			boolean goes = theirs || !never.test(t);
			if (!compared)
			{
				unmatched += goes ? 1 : 0;
				return;
			}
			if (!goes)
			{
				others.add(t.getId());
			}
			String says = t.getItemId() + "|" + t.isBuy() + "|" + t.getSlot() + "|" + t.getUpdatedAt() + "|" + t.getFilledQty() + "|" + t.getSpent();
			List<String> ids = (theirs ? this.theirs : ours).computeIfAbsent(says, k -> new ArrayList<>(1));
			if (!ids.contains(t.getId())) // an order has a line for each change of it
			{
				ids.add(t.getId());
			}
		}
	}

	/** After a round: true when another one is needed. */
	boolean readAgain()
	{
		if (second)
		{
			return false;
		}
		month = 0;
		resume = -1;
		compared = idsThere.stream().anyMatch(id -> here.get(id, 0) == 0);
		if (compared && !allMonths)
		{
			allMonths = true; // the first round once more, with the later months
			return true;
		}
		second = true;
		return true;
	}

	/** This PC's ids -> the site's, of the orders that are certainly the same. */
	Map<String, String> ids()
	{
		Map<String, String> out = new TreeMap<>();
		ours.forEach((says, all) ->
		{
			List<String> ids = its(all), to = its(theirs.getOrDefault(says, Collections.emptyList()));
			Collections.sort(ids);
			Collections.sort(to);
			int same = to.isEmpty() ? 0 : isAll(ids) || isAll(to) ? ids.size() : Math.min(ids.size(), to.size());
			for (int i = 0; i < same; i++)
			{
				out.put(ids.get(i), to.get(Math.min(i, to.size() - 1)));
			}
		});
		return out;
	}

	/** Without those the account gave back: they aren't its own, on either side. */
	private List<String> its(List<String> ids)
	{
		return ids.stream().filter(id -> !moved.containsKey(id) || !moved.get(id).isGivenBack()).collect(Collectors.toList());
	}

	/** One id made of what the order says ({@link com.flippingutilities.v2.storage.v1.V1Mapping#madeId}): every copy of it in the file has that. */
	private static boolean isAll(List<String> ids)
	{
		return ids.size() == 1 && ids.get(0).startsWith("v1-");
	}

	/** Whether this PC has orders that go up and that the site doesn't have (yet), under any id. */
	boolean unmatched()
	{
		Map<String, String> same = ids();
		return unmatched > 0 || ours.values().stream().map(this::its).flatMap(List::stream).anyMatch(id -> !same.containsKey(id) && !others.contains(id));
	}

	/** The ids an account's orders took, with those they take now: an order that goes back to an id it had before keeps that one. */
	static void take(Map<String, String> taken, Map<String, String> ids)
	{
		taken.replaceAll((id, to) -> ids.getOrDefault(to, to));
		taken.putAll(ids);
		taken.keySet().removeAll(ids.values());
	}

	/** The record with those ids for the orders it is, or is about. */
	static LedgerRecord renamed(LedgerRecord r, Map<String, String> ids)
	{
		if (ids.isEmpty())
		{
			return r;
		}
		if (r instanceof TradeRecord)
		{
			TradeRecord t = (TradeRecord) r;
			return t.toBuilder().id(ids.getOrDefault(t.getId(), t.getId())).build();
		}
		if (r instanceof FillRecord)
		{
			FillRecord f = (FillRecord) r;
			return f.toBuilder().tradeId(ids.getOrDefault(f.getTradeId(), f.getTradeId())).build();
		}
		if (r instanceof DecisionRecord)
		{
			DecisionRecord d = (DecisionRecord) r;
			return d.toBuilder().tradeId(d.getTradeId() == null ? null : ids.getOrDefault(d.getTradeId(), d.getTradeId())).ref(ref(d.getRef(), ids))
				.key(key(d.getKey(), ids))
				.clearRefs().refs(d.getRefs().stream().map(x -> ref(x, ids)).collect(Collectors.toList())).build();
		}
		if (r instanceof TransactionRecord)
		{
			TransactionRecord x = (TransactionRecord) r;
			return x.toBuilder().clearInputs().inputs(renamed(x.getInputs(), ids)).clearOutputs().outputs(renamed(x.getOutputs(), ids)).build();
		}
		return r;
	}

	private static List<Leg> renamed(List<Leg> legs, Map<String, String> ids)
	{
		return legs.stream().map(l -> Leg.of(ref(l.getRef(), ids), l.getFrom(), l.getTo())).collect(Collectors.toList());
	}

	/** {@code SuggestionRecord.key}: detector, item, then what the question is about, sorted. An answered question isn't asked again by it. */
	private static String key(String key, Map<String, String> ids)
	{
		int at = key == null ? -1 : key.indexOf(':', key.indexOf(':') + 1);
		return at < 0 ? key : key.substring(0, at + 1) + java.util.Arrays.stream(key.substring(at + 1).split("\\+"))
			.map(name -> Refs.isFill(name) ? ref(name, ids) : ids.getOrDefault(name, name)).sorted().collect(Collectors.joining("+"));
	}

	private static String ref(String ref, Map<String, String> ids)
	{
		String to = ref == null || !Refs.isFill(ref) ? null : ids.get(Refs.id(ref));
		return to == null ? ref : Refs.fill(to, Refs.seq(ref));
	}
}
