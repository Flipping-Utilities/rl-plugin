package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.migration.Migrator;
import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.HeaderRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.SuggestionRecord;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.VoidRecord;
import com.flippingutilities.v2.storage.AccountStore;
import com.flippingutilities.v2.storage.JournalEntry;
import com.flippingutilities.v2.storage.LongIntMap;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.time.YearMonth;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * An account that was made of a 1.x file for its name alone, when another account had taken that file over on another PC: the history
 * counts twice here ({@link V2Runtime#isItsOwn}). It is set aside when nothing of it would be missed: it is only what the file brought,
 * and the other account has all of that from osrs.cloud. This is that look, a month at a time. Methods: ledger thread.
 */
final class TwiceUpgraded
{
	/** {@code migration} key: the other account that has the history of this one ({@link V2Runtime#isItsOwn}). */
	static final String SAME_AS = "sameAs";
	/** {@code migration} key: {@code {"of": <the account that has the file>, "key": <the folder's name in .deleted>}}, before it is moved. */
	static final String MARK = "twice";
	/** In {@link #MARK}: the player brought it back, so it stays. */
	static final String BACK = "back";
	private static final int FOUND = -1;

	private final AccountRuntime a;
	private final AccountRuntime other;
	private final Map<YearMonth, Long> read = new HashMap<>();
	/** Its trades (by the hash of their id): the units that were filled, or {@link #FOUND}. */
	private final LongIntMap units = new LongIntMap(1 << 12);
	private int left;
	/** The ids orders had in the 1.x file, by the one the other account has them under now ({@link OldOrders}). */
	private final Map<String, String> before = new HashMap<>();

	TwiceUpgraded(AccountRuntime a, AccountRuntime other) throws IOException
	{
		this.a = a;
		this.other = other;
		if (other.v1 != null)
		{
			other.v1.takenIds().forEach((was, is) -> before.put(is, was));
		}
	}

	/**
	 * What is told without reading its history: the site doesn't have it, nobody played it here, and the player decided nothing about it.
	 *
	 * @param linked the accounts that share trades with it, itself included
	 */
	static boolean canGo(AccountRuntime a, Set<String> linked)
	{
		JsonObject m = a.store.state().section("migration");
		AccountRecord r = a.store.state().account();
		return !LedgerSync.isRegistered(a.store.state()) && linked.size() <= 1 && a.v1.fileName() != null && !a.failed()
			&& m.has(Migrator.AUTO) && m.get(Migrator.AUTO).getAsBoolean() && a.store.state().tookIn().isEmpty()
			&& (r == null || r.getGroup() == null) && a.wasNeverPlayed();
	}

	/** Reads one month of it. False: something in it isn't the file's. */
	boolean readMonth(YearMonth month) throws IOException
	{
		boolean[] only = {true};
		a.store.scanMonthFrom(month, 0, en ->
		{
			if (!ofTheFile(en))
			{
				only[0] = false;
				throw AccountStore.StopScan.INSTANCE;
			}
			if (en.getRecord() instanceof TradeRecord)
			{
				TradeRecord t = (TradeRecord) en.getRecord();
				long key = LongIntMap.hash(t.getId());
				int had = units.get(key, FOUND);
				left += had == FOUND ? 1 : 0;
				units.put(key, Math.max(had, (int) Math.min(Integer.MAX_VALUE, t.getFilledQty())));
			}
		});
		read.put(month, a.store.monthEnd(month));
		return only[0];
	}

	private boolean ofTheFile(JournalEntry en)
	{
		LedgerRecord r = en.getRecord();
		if (en.isRemote())
		{
			return false;
		}
		if (r instanceof TradeRecord)
		{
			// (1.x's own edits are marked too: those are from before the upgrade)
			Long edited = ((TradeRecord) r).getModifiedAt();
			return edited == null || edited < convertedAt();
		}
		if (r instanceof DecisionRecord)
		{
			return !CarriedChoices.isPlayers((DecisionRecord) r) && !CarriedChoices.isOldStock(r);
		}
		return r instanceof FillRecord || r instanceof TransactionRecord || r instanceof VoidRecord || r instanceof SuggestionRecord
			|| r instanceof HeaderRecord || r instanceof AccountRecord;
	}

	private long convertedAt()
	{
		JsonObject m = a.store.state().section("migration");
		return m.has("convertedAt") ? m.get("convertedAt").getAsLong() : 0;
	}

	/** Looks for its trades in one month of the other account. True: all were found, no more months are needed. */
	boolean findIn(YearMonth month) throws IOException
	{
		if (left > 0)
		{
			other.store.scanMonthFrom(month, 0, en ->
			{
				if (en.getRecord() instanceof TradeRecord && en.isRemote())
				{
					TradeRecord t = (TradeRecord) en.getRecord();
					long key = LongIntMap.hash(before.getOrDefault(t.getId(), t.getId()));
					int its = units.get(key, FOUND);
					if (its != FOUND && t.getFilledQty() >= its)
					{
						units.put(key, FOUND);
						left--;
					}
				}
			});
		}
		return left == 0;
	}

	/** Nothing was written in it since it was read. */
	boolean isAsRead() throws IOException
	{
		if (!read.keySet().containsAll(a.store.months()))
		{
			return false;
		}
		for (Map.Entry<YearMonth, Long> m : read.entrySet())
		{
			if (a.store.monthEnd(m.getKey()) != m.getValue())
			{
				return false;
			}
		}
		return true;
	}
}
