package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.Edits;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.VoidRecord;
import com.flippingutilities.v2.storage.AccountState;
import com.flippingutilities.v2.storage.AccountStore;
import com.flippingutilities.v2.storage.JournalLines;
import com.flippingutilities.v2.storage.LongIntMap;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Trades that two accounts of this computer both have, as one's 1.x file was made by copying the other's. A 1.x order has the same id in
 * both, and osrs.cloud keeps it as the account's that sends it first, for good. So it goes as one account's only, whether that one is on
 * the site, waits to go up, is still being upgraded or is switched off: the one the site has it of, else the one whose id its file named,
 * else the one with more trades from 1.x. An order that took the id the site has it under counts under its old one too. When they are
 * equal in all of that, neither sends it until the player deletes one of them or switches it off. A trade that an account gave back
 * ({@link V2Runtime#unclaim}) isn't its own any more, whatever the site had. Ledger thread.
 */
final class SharedTrades
{
	/**
	 * Sync section key: the accounts that have trades of this one, which it doesn't send, by hash: {@link #THEIRS}, {@link #THERE},
	 * {@link #DOUBT}, or {@link #MINE} once that one is gone or off and the trades went.
	 */
	static final String WITH = "sharedWith";
	/** The other account is on the site: the trades stay its own when it is deleted on this computer. */
	static final String THERE = "there";
	static final String THEIRS = "true";
	static final String MINE = "false";
	/** Nothing tells whose they are: neither sends them. */
	static final String DOUBT = "doubt";

	/** What became of an account's lines, by position. */
	interface Lines
	{
		/** It never goes. */
		boolean isRefused(long position);

		/** The site took it. */
		boolean isSent(long position);

		/** The site took it, a result. */
		boolean isResultSent(long position);

		/** This result never goes, nor what is made of it. */
		void refusedResult(TransactionRecord r);
	}

	enum Whose
	{
		/** It goes. */
		ITS,
		/** It never goes from this account, or not while the other one is here. */
		OTHERS,
		/** It isn't known yet: the other one is being upgraded. */
		WAITS
	}

	private static final int NONE = -1;
	/** The site has the trade as this account's. */
	private static final int REMOTE = 1;
	/** It isn't sent as this account's: the site refused it, or it was found to be another one's. */
	private static final int REFUSED = 2;
	/** From before 2.0. */
	private static final int OLD = 4;
	private static final long VOIDED = LedgerSync.LongLongMap.MISSING + 1;

	/** An account, or a 1.x file that is still to be upgraded for one. */
	private static final class Has
	{
		final String account;
		final AccountStore store;
		final Map<YearMonth, Long> upTo = new HashMap<>();
		LongIntMap ids = new LongIntMap(256);
		int old;
		/** The ids that orders had in its file, by the one osrs.cloud has them under ({@link OldOrders}): another account's copy has those. */
		final Map<String, List<String>> before = new HashMap<>();
		/** Its file named the account. */
		boolean named;
		/** How many trades it gets isn't known yet: the file is to be upgraded. */
		boolean waits;
		/**
		 * Trades it gave back with their 1.x file ({@link V2Runtime#unclaim}), here or on another PC, and when: whatever its journal and the
		 * site had of them before, they aren't its own. Null: none.
		 */
		LedgerSync.LongLongMap gaveBack;
		/** Of those, what {@link SharedTrades#freedBy} wasn't asked about yet. */
		final List<Long> freed = new ArrayList<>();
		/** 1.x's results that name no trades: what stands for each in {@link #ids}, or {@link #VOIDED}. By the hash of its id. Null: none. */
		LedgerSync.LongLongMap numbers;

		Has(String account, AccountStore store)
		{
			this.account = account;
			this.store = store;
		}

		/** Returns what the result had. */
		long number(long result, long is)
		{
			numbers = numbers == null ? new LedgerSync.LongLongMap() : numbers;
			long was = numbers.get(result);
			numbers.put(result, is);
			return was;
		}

		/** Whether the trade was given back later than this line of it was marked. */
		boolean gave(long id, TradeRecord t)
		{
			long at = gaveBack == null ? LedgerSync.LongLongMap.MISSING : gaveBack.get(id);
			return at != LedgerSync.LongLongMap.MISSING && Edits.markedAt(t) <= at;
		}

		/** Under the ids it had before too. */
		void gives(TradeRecord t)
		{
			List<String> earlier = before.getOrDefault(t.getId(), Collections.emptyList());
			int was = ids.get(LongIntMap.hash(t.getId()), NONE);
			old -= was != NONE && (was & OLD) != 0 ? Math.max(1, earlier.size()) : 0;
			gives(LongIntMap.hash(t.getId()), t);
			earlier.forEach(id -> gives(LongIntMap.hash(id), t));
		}

		private void gives(long id, TradeRecord t)
		{
			if (ids.get(id, NONE) != NONE)
			{
				ids.put(id, NONE);
			}
			gaveBack = gaveBack == null ? new LedgerSync.LongLongMap() : gaveBack;
			gaveBack.put(id, Edits.markedAt(t));
			freed.add(id);
		}
	}

	private final V2Runtime runtime;
	/** Whether an account's orders are getting the ids osrs.cloud has them under. */
	private final Predicate<String> renaming;
	private final Map<String, Has> accounts = new HashMap<>();
	private final Map<String, Has> files = new HashMap<>();

	SharedTrades(V2Runtime runtime, Predicate<String> renaming)
	{
		this.runtime = runtime;
		this.renaming = renaming;
	}

	/** The trades of a file that is to be upgraded. */
	void file(V2Runtime.Coming file, boolean named, Collection<String> trades)
	{
		Has h = new Has(file.getAccount(), null);
		h.named = named;
		h.waits = !file.isFailed();
		trades.forEach(t -> h.ids.put(t, OLD));
		h.old = h.ids.size();
		files.put(file.getFile(), h);
	}

	/** Forgets the files that were upgraded meanwhile, or are gone. */
	void onlyFiles(Set<String> coming)
	{
		files.entrySet().removeIf(e -> !coming.contains(e.getKey())
			&& (runtime.accountRuntime(e.getValue().account) != null || !runtime.isHere(e.getValue().account)));
	}

	boolean isHere(String account)
	{
		return runtime.isHere(account) || files.values().stream().anyMatch(f -> f.account.equals(account));
	}

	/**
	 * Reads what the accounts got since the last time, until the deadline; one line at least.
	 *
	 * @return whether all of it was read
	 */
	boolean read(Function<AccountRuntime, Lines> linesOf, long deadline) throws IOException
	{
		accounts.keySet().removeIf(h -> !runtime.isHere(h));
		Set<String> open = runtime.upgradedAccounts();
		if (open.size() + files.size() < 2 && open.stream().map(runtime::accountRuntime).noneMatch(a -> a != null && shares(a)))
		{
			return true;
		}
		boolean[] some = {false};
		for (String hash : open)
		{
			AccountRuntime a = runtime.accountRuntime(hash);
			if (a == null)
			{
				continue;
			}
			Has h = accounts.get(hash);
			if (h == null || h.store != a.store)
			{
				h = new Has(hash, a.store);
				for (Map.Entry<String, String> e : a.v1 == null ? Collections.<Map.Entry<String, String>>emptySet() : a.v1.takenIds().entrySet())
				{
					h.before.computeIfAbsent(e.getValue(), k -> new ArrayList<>(1)).add(e.getKey());
				}
				accounts.put(hash, h);
			}
			JsonObject m = a.store.state().section("migration");
			h.named = m.has(AccountState.NAMED);
			long converted = m.has("convertedAt") ? m.get("convertedAt").getAsLong() : 0;
			Set<Long> dead = runtime.ledgerStore().dead(hash);
			Lines lines = linesOf.apply(a);
			for (YearMonth month : a.store.months())
			{
				long from = h.upTo.getOrDefault(month, 0L), end = a.store.monthEnd(month);
				if (end <= from)
				{
					continue;
				}
				Has has = h;
				long[] stopped = {-1};
				a.store.scanMonthFrom(month, from, en ->
				{
					long p = en.getPosition();
					if (some[0] && System.nanoTime() > deadline)
					{
						stopped[0] = JournalLines.offsetOf(p);
						throw AccountStore.StopScan.INSTANCE;
					}
					some[0] = true;
					if (en.getRecord() instanceof TransactionRecord && ((TransactionRecord) en.getRecord()).getMakes() != null && lines.isRefused(p))
					{
						lines.refusedResult((TransactionRecord) en.getRecord());
					}
					if (dead.contains(p))
					{
						return;
					}
					if (en.getRecord() instanceof TransactionRecord && LedgerSync.legacy(en.getRecord()))
					{
						// (both have it with other ids)
						TransactionRecord x = (TransactionRecord) en.getRecord();
						long numbers = LongIntMap.hash(numbersOf(x)), of = LongIntMap.hash(x.getId());
						if (x.getInputs().isEmpty() && x.getOutputs().isEmpty() && has.number(of, numbers) == VOIDED)
						{
							has.number(of, VOIDED);
							return;
						}
						put(has, numbers, OLD | (en.isRemote() || lines.isResultSent(p) ? REMOTE : 0)
							| (lines.isRefused(p) ? REFUSED : 0));
						return;
					}
					if (en.getRecord() instanceof VoidRecord && ((VoidRecord) en.getRecord()).getTransactionId().startsWith("l"))
					{
						// (those of a file that was given back, above all: the account that has it now sends its own)
						long numbers = has.number(LongIntMap.hash(((VoidRecord) en.getRecord()).getTransactionId()), VOIDED);
						if (numbers != VOIDED && numbers != LedgerSync.LongLongMap.MISSING)
						{
							has.ids.put(numbers, NONE);
						}
						return;
					}
					if (!(en.getRecord() instanceof TradeRecord))
					{
						return;
					}
					TradeRecord t = (TradeRecord) en.getRecord();
					long id = LongIntMap.hash(t.getId());
					if (t.isGivenBack())
					{
						has.gives(t);
						return;
					}
					if (has.gave(id, t))
					{
						return; // the site's line from before, pulled since
					}
					int was = has.ids.get(id, NONE);
					boolean old = !en.isRemote() && t.getCreatedAt() < converted;
					List<String> before = has.before.getOrDefault(t.getId(), Collections.emptyList());
					has.old += old && (was == NONE || (was & OLD) == 0) ? Math.max(1, before.size()) : 0;
					for (String b : before)
					{
						put(has, LongIntMap.hash(b), REMOTE | OLD); // (that is where the other id is from)
					}
					put(has, id, (en.isRemote() || lines.isSent(p) ? REMOTE : 0) | (lines.isRefused(p) ? REFUSED : 0) | (old ? OLD : 0));
				});
				h.upTo.put(month, stopped[0] >= 0 ? stopped[0] : end);
				if (stopped[0] >= 0)
				{
					return false;
				}
			}
		}
		return true;
	}

	/** The accounts that gave trades back since {@link #allFreed} which this one has too, and which the site doesn't have as this one's yet. */
	Set<String> freedBy(String account)
	{
		Has a = accounts.get(account);
		Set<String> out = new HashSet<>();
		for (Has b : a == null ? Collections.<Has>emptySet() : accounts.values())
		{
			if (b != a && b.freed.stream().filter(id -> b.ids.get(id, NONE) == NONE).map(id -> a.ids.get(id, NONE))
				.anyMatch(is -> is != NONE && (is & REMOTE) == 0))
			{
				out.add(b.account);
			}
		}
		return out;
	}

	/** Every account was asked about. Returns whether any trade was given back. */
	boolean allFreed()
	{
		boolean any = false;
		for (Has h : accounts.values())
		{
			any |= !h.freed.isEmpty();
			h.freed.clear();
		}
		return any;
	}

	/** The account's lines go again from the start: what was refused isn't any more. */
	void forget(String account)
	{
		accounts.remove(account);
	}

	/** Whether the account has trades that it doesn't send, as they are another one's. */
	static boolean shares(AccountRuntime a)
	{
		return AccountState.KEPT_ON.equals(a.store.state().own()) || a.store.state().section(LedgerSync.SECTION).has(WITH);
	}

	/** The site refused the trade as this account's: it has it as another one's. */
	void refused(String account, String trade)
	{
		mark(account, trade, REFUSED);
	}

	/** The site took the trade as this account's. */
	void sent(String account, String trade)
	{
		mark(account, trade, REMOTE);
	}

	private void mark(String account, String trade, int as)
	{
		Has h = accounts.get(account);
		long id = LongIntMap.hash(trade);
		// (a rebuild sends the lines of a trade that was given back once more: that doesn't make it the account's again)
		if (h != null && (h.gaveBack == null || h.gaveBack.get(id) == LedgerSync.LongLongMap.MISSING || h.ids.get(id, NONE) != NONE))
		{
			put(h, id, as);
		}
	}

	private static void put(Has h, long id, int flags)
	{
		h.ids.put(id, Math.max(0, h.ids.get(id, NONE)) | flags);
	}

	/** Whether an account of this computer gave the trade back: when the site has it still, it hasn't heard so yet. */
	boolean isGivenBack(String trade)
	{
		long id = LongIntMap.hash(trade);
		return accounts.values().stream().anyMatch(b -> b.gaveBack != null && b.gaveBack.get(id) != LedgerSync.LongLongMap.MISSING
			&& b.ids.get(id, NONE) == NONE);
	}

	/** Stands for a result of 1.x that names no trades, in place of a trade's id. */
	static String numbersOf(TransactionRecord x)
	{
		return "1.x " + x.getType() + " " + x.getOpenedAt() + " " + x.getClosedAt() + " " + x.getCost() + " " + x.getProceeds() + " " + x.getProfit();
	}

	/** An account that this one shares trades with is still being upgraded: its results of 1.x aren't known. */
	boolean isComing(Set<String> with)
	{
		return files.values().stream().anyMatch(f -> f.waits && with.contains(f.account));
	}

	/** Whether another account of this computer has the trade. */
	boolean isShared(String account, String trade)
	{
		long id = LongIntMap.hash(trade);
		return accounts.values().stream().anyMatch(b -> !b.account.equals(account) && b.ids.get(id, NONE) != NONE)
			|| files.values().stream().anyMatch(b -> !b.account.equals(account) && b.ids.get(id, NONE) != NONE);
	}

	/**
	 * Whose the trade is on the site.
	 *
	 * @param with what is known of the account before: the others in {@link #WITH}
	 * @param note gets what is known now of the others, as in {@link #WITH}
	 */
	Whose whose(String account, String trade, Set<String> with, Map<String, String> note)
	{
		if (accounts.size() + files.size() < 2)
		{
			return with.isEmpty() ? Whose.ITS : whenTheOtherIsClosed(account, trade, with);
		}
		long id = LongIntMap.hash(trade);
		Has a = accounts.get(account);
		int mine = a == null ? NONE : a.ids.get(id, NONE);
		if (mine == NONE)
		{
			// of an account that is linked with this one: it goes as that one's or not at all
			Whose of = null;
			for (Has b : accounts.values())
			{
				if (b.ids.get(id, NONE) != NONE)
				{
					Map<String, String> its = new HashMap<>();
					Whose w = whose(b.account, trade, Collections.emptySet(), its);
					if (w == Whose.ITS)
					{
						return w;
					}
					note.putAll(its);
					of = of == Whose.WAITS ? of : w;
				}
			}
			return of == null ? Whose.ITS : of;
		}
		Whose out = Whose.ITS;
		for (Map<String, Has> all : java.util.Arrays.asList(accounts, files))
		{
			for (Has b : all.values())
			{
				int its = b.account.equals(account) ? NONE : b.ids.get(id, NONE);
				if (its == NONE)
				{
					continue;
				}
				Whose w = between(a, mine, b, its);
				if (w == Whose.OTHERS)
				{
					// (what the site has isn't in doubt)
					note.put(b.account, ((mine | its) & REMOTE) == 0 && compare(a, b) == 0 ? DOUBT : THEIRS);
					return w;
				}
				if (w == Whose.ITS && b.store != null && ((mine | its) & (REMOTE | REFUSED)) == 0 && equal(a, b))
				{
					note.put(b.account, MINE); // stays so when the other one is switched on again
				}
				out = w == Whose.WAITS ? w : out;
			}
		}
		return out == Whose.ITS && !with.isEmpty() ? whenTheOtherIsClosed(account, trade, with) : out;
	}

	private Whose between(Has a, int mine, Has b, int its)
	{
		if ((mine & REMOTE) != (its & REMOTE))
		{
			return (mine & REMOTE) != 0 ? Whose.ITS : Whose.OTHERS;
		}
		if ((mine & REFUSED) != 0)
		{
			return Whose.OTHERS;
		}
		if ((mine & REMOTE) != 0 || (its & REFUSED) != 0)
		{
			return Whose.ITS;
		}
		if (b.store != null && isMadeAgain(b))
		{
			return Whose.WAITS; // whether the site has it as that one's, under another id, is known then
		}
		if (a.named == b.named && b.waits)
		{
			return Whose.WAITS;
		}
		int is = compare(a, b);
		return is > 0 || is == 0 && b.store == null ? Whose.ITS : Whose.OTHERS; // (a file that can't be upgraded is no account's yet)
	}

	private boolean isMadeAgain(Has b)
	{
		AccountRuntime r = runtime.accountRuntime(b.account);
		return renaming.test(b.account) || r != null && r.store != b.store;
	}

	private static boolean equal(Has a, Has b)
	{
		return a.named == b.named && a.old == b.old;
	}

	/** Above 0: a trade both have is the first one's. 0: nothing tells. */
	private int compare(Has a, Has b)
	{
		if (!equal(a, b))
		{
			return a.named != b.named ? Boolean.compare(a.named, b.named) : Integer.compare(a.old, b.old);
		}
		// the player's switch does, and that stays so
		boolean mine = won(a, b), its = won(b, a);
		return mine != its ? Boolean.compare(mine, its)
			: Boolean.compare(runtime.leftOut().contains(b.account), runtime.leftOut().contains(a.account));
	}

	private boolean won(Has a, Has b)
	{
		AccountRuntime r = runtime.accountRuntime(a.account);
		JsonObject s = r == null ? null : r.store.state().section(LedgerSync.SECTION);
		return s != null && s.has(WITH) && s.getAsJsonObject(WITH).has(b.account)
			&& s.getAsJsonObject(WITH).get(b.account).getAsString().equals(MINE);
	}

	/** An account it shares trades with is on this computer, but can't be read now: which ones isn't known. */
	private Whose whenTheOtherIsClosed(String account, String trade, Set<String> with)
	{
		Has a = accounts.get(account);
		boolean old = a == null || (Math.max(0, a.ids.get(LongIntMap.hash(trade), NONE)) & (OLD | REMOTE)) == OLD;
		return old && with.stream().anyMatch(b -> !accounts.containsKey(b) && isHere(b)) ? Whose.WAITS : Whose.ITS;
	}

	/** Whose the trades are that both have, by what is known now: above 0 the first one's, 0 nothing tells. */
	int clear(String account, String other)
	{
		Has a = accounts.get(account), b = accounts.get(other);
		return a != null && b != null ? compare(a, b) : 0;
	}
}
