package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.Edits;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.VoidRecord;
import com.flippingutilities.v2.storage.AccountState;
import com.flippingutilities.v2.storage.AccountStore;
import com.flippingutilities.v2.storage.JournalLines;
import com.flippingutilities.v2.storage.LongIntMap;
import com.flippingutilities.v2.sync.SyncV2Status;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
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
 * else the one that has trades from 1.x of its own besides, when the other one has none: that one is the copy. When both have some, or
 * neither, or the names 1.x wrote into the files say the opposite ({@link AccountState#RECORDED_AS}), neither sends it until the player
 * deletes one of them or switches it off. A file that waits for a login, or couldn't be upgraded, can't send anything: while it isn't
 * clearly the copy, the player is asked too. An order that took the id the site has it under counts under its old one. A trade that an
 * account gave back ({@link V2Runtime#unclaim}) isn't its own any more, whatever the site had. Ledger thread.
 */
final class SharedTrades
{
	/**
	 * Sync section key: the accounts that have trades of this one, which it doesn't send, by hash: {@link #THEIRS}, {@link #THERE},
	 * {@link #DOUBT}, {@link #TOLD}, or {@link #MINE} once that one is gone or off and the trades went.
	 */
	static final String WITH = "sharedWith";
	/** The other account is on the site: the trades stay its own when it is deleted on this computer. */
	static final String THERE = "there";
	static final String THEIRS = "true";
	static final String MINE = "false";
	/** Nothing tells whose they are: neither sends them. */
	static final String DOUBT = "doubt";
	/** Nothing told, until the site had one of them as this account's: the player said so on another PC. They still have to go from here. */
	static final String TOLD = "told";
	/** Sync section key: the site has a trade as this account's that isn't sent from here, so its lines are looked at again. */
	static final String AGAIN = "sharedAgain";

	/** What became of an account's lines, by position. */
	interface Lines
	{
		/** It never goes. */
		boolean isRefused(long position);

		/** The site took it, or had it. */
		boolean isSent(long position, TradeRecord t);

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
		WAITS,
		/** It isn't known until a 1.x file is upgraded, which can take long: the rest goes meanwhile. */
		LATER
	}

	private static final int NONE = -1;
	/** The site has the trade as this account's. */
	private static final int REMOTE = 1;
	/** It isn't sent as this account's: the site refused it, or it was found to be another one's. */
	private static final int REFUSED = 2;
	/** Of the 1.x file. (Not by its time: 2.0 records what is seen while the file is read, and what was already in a slot.) */
	private static final int OLD = 4;
	/** No trade, but a result of 1.x. */
	private static final int RESULT = 8;
	private static final long VOIDED = LedgerSync.LongLongMap.MISSING + 1;

	/** An account, or a 1.x file that is still to be upgraded, for one or for nobody known. */
	private static final class Has
	{
		/** Of a file nobody knows the account of: its name. */
		final String account;
		final AccountStore store;
		final Map<YearMonth, Long> upTo = new HashMap<>();
		LongIntMap ids = new LongIntMap(256);
		/** Trades with a fill of the 1.x file. */
		final LongIntMap old = new LongIntMap(256);
		/** Changes with the trades it has. */
		int changes;
		/** The ids that orders had in its file, by the one osrs.cloud has them under ({@link OldOrders}): another account's copy has those. */
		final Map<String, List<String>> before = new HashMap<>();
		/** Its file named the account. */
		boolean named;
		/** The file, when it isn't upgraded yet. */
		V2Runtime.Coming file;
		/** The name its 1.x file had, and the names 1.x wrote to the items in it: under which one it first saw each. Null, none: not known. */
		String of;
		/** All of it was read. */
		boolean whole = true;
		Set<String> names = Collections.emptySet();
		/** Its name now. */
		String called;
		/** Of a file: its size and time. */
		String stamp;
		/** The 1.x files it took over, by name, and by their size and time: one that was renamed meanwhile is the same. */
		Set<String> took = Collections.emptySet();
		final Map<Has, Pair> pairs = new HashMap<>();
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
			gives(LongIntMap.hash(t.getId()), t);
			earlier.forEach(id -> gives(LongIntMap.hash(id), t));
		}

		private void gives(long id, TradeRecord t)
		{
			if (ids.get(id, NONE) != NONE)
			{
				ids.put(id, NONE);
				changes++;
			}
			gaveBack = gaveBack == null ? new LedgerSync.LongLongMap() : gaveBack;
			gaveBack.put(id, Edits.markedAt(t));
			freed.add(id);
		}

		boolean is(V2Runtime.Coming.Is is)
		{
			return file != null && file.getIs() == is;
		}
	}

	/** Of the trades from 1.x of two: how many both have, and how many only the first or the second. */
	private static final class Pair
	{
		int ofFirst;
		int ofSecond;
		int shared;
		int first;
		int second;
	}

	private final V2Runtime runtime;
	/** Whether an account's orders are getting the ids osrs.cloud has them under. */
	private final Predicate<String> renaming;
	private final Map<String, Has> accounts = new HashMap<>();
	private final Map<String, Has> files = new HashMap<>();
	/** Files that wait for a login and couldn't be read. */
	private Set<String> unread = Collections.emptySet();
	private boolean filesChanged;

	SharedTrades(V2Runtime runtime, Predicate<String> renaming)
	{
		this.runtime = runtime;
		this.renaming = renaming;
	}

	/**
	 * The trades of a file that is to be upgraded, and the names in it.
	 *
	 * @param whole false: it has more than could be read
	 */
	void file(V2Runtime.Coming file, boolean named, Collection<String> trades, Set<String> names, boolean whole)
	{
		String stamp = runtime.stampOf(file.getFile());
		Has h = new Has(file.getAccount() == null ? file.getFile() : file.getAccount(), null);
		h.file = file;
		h.named = named;
		// (of a name RuneLite doesn't know, it can be what an account here was called before)
		h.of = file.getAccount() != null || file.getCharacter() != null ? nameOf(file.getFile()) : null;
		h.names = names;
		h.whole = whole;
		h.stamp = stamp;
		trades.forEach(t -> h.ids.put(t, OLD));
		files.put(file.getFile(), h);
		filesChanged = true;
		forgetPairs();
	}

	/** The name of a 1.x file, as {@link AccountState#RECORDED_AS} has it. */
	static String nameOf(String file)
	{
		return V2Runtime.nameKey(file.replaceFirst("\\.json$", ""));
	}

	/** Forgets the files that were upgraded meanwhile, or are gone. */
	void onlyFiles(Set<String> coming, Set<String> unread)
	{
		this.unread = unread;
		if (files.entrySet().removeIf(e -> !coming.contains(e.getKey()) && (e.getValue().file.getAccount() == null
			|| runtime.accountRuntime(e.getValue().account) != null || !runtime.isHere(e.getValue().account))))
		{
			filesChanged = true;
			forgetPairs();
		}
	}

	/** Whether a file came, changed or was upgraded since this was asked last: what was {@link Whose#LATER} can be known then. */
	boolean filesChanged()
	{
		boolean is = filesChanged;
		filesChanged = false;
		return is;
	}

	private void forgetPairs()
	{
		accounts.values().forEach(h -> h.pairs.clear());
	}

	boolean isHere(String account)
	{
		return runtime.isHere(account) || unread.contains(account) || files.values().stream().anyMatch(f -> f.account.equals(account));
	}

	/**
	 * Reads what the accounts got since the last time, for so long from the first line on: with years of history, looking which months have
	 * something new alone can take that long, and each time then read one line.
	 *
	 * @return whether all of it was read
	 */
	boolean read(Function<AccountRuntime, Lines> linesOf, long forNanos) throws IOException
	{
		if (accounts.keySet().removeIf(h -> !runtime.isHere(h)))
		{
			forgetPairs();
		}
		Set<String> open = runtime.upgradedAccounts();
		if (open.size() + files.size() < 2 && open.stream().map(runtime::accountRuntime).noneMatch(a -> a != null && shares(a)))
		{
			return true;
		}
		boolean[] some = {false};
		long[] first = {0};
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
				h.whole = false;
				for (Map.Entry<String, String> e : a.v1 == null ? Collections.<Map.Entry<String, String>>emptySet() : a.v1.takenIds().entrySet())
				{
					h.before.computeIfAbsent(e.getValue(), k -> new ArrayList<>(1)).add(e.getKey());
				}
				accounts.put(hash, h);
			}
			JsonObject m = a.store.state().section("migration");
			h.named = m.has(AccountState.NAMED);
			h.took = new HashSet<>();
			for (Map.Entry<String, JsonObject> e : a.store.state().tookIn().entrySet())
			{
				h.took.add(e.getKey());
				if (e.getValue().has("size") && e.getValue().has("mtime"))
				{
					h.took.add(e.getValue().get("size").getAsLong() + " " + e.getValue().get("mtime").getAsLong());
				}
			}
			h.called = a.displayName() == null ? null : V2Runtime.nameKey(a.displayName());
			if (h.of == null && m.has(AccountState.RECORDED_AS))
			{
				JsonObject as = m.getAsJsonObject(AccountState.RECORDED_AS);
				h.of = as.get("file").getAsString();
				Set<String> names = new HashSet<>();
				as.getAsJsonArray("names").forEach(n -> names.add(n.getAsString()));
				h.names = names;
			}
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
					if (!some[0])
					{
						first[0] = System.nanoTime();
					}
					else if (System.nanoTime() - first[0] > forNanos)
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
						put(has, numbers, OLD | RESULT | (en.isRemote() || lines.isResultSent(p) ? REMOTE : 0)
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
					if (en.getRecord() instanceof FillRecord && !en.isRemote() && ((FillRecord) en.getRecord()).getQuality() == Quality.LEGACY)
					{
						long of = LongIntMap.hash(((FillRecord) en.getRecord()).getTradeId());
						has.old.put(of, 1);
						int is = has.ids.get(of, NONE);
						if (is != NONE && (is & OLD) == 0 && !has.before.containsKey(((FillRecord) en.getRecord()).getTradeId()))
						{
							has.ids.put(of, is | OLD);
							has.changes++;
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
					List<String> before = has.before.getOrDefault(t.getId(), Collections.emptyList());
					has.changes += has.ids.get(id, NONE) == NONE ? 1 : 0;
					for (String b : before)
					{
						put(has, LongIntMap.hash(b), REMOTE | OLD); // (that is where the other id is from)
					}
					boolean old = has.old.get(id, 0) != 0 && before.isEmpty(); // (else it counts under the one of the file)
					put(has, id, (en.isRemote() || lines.isSent(p, t) ? REMOTE : 0) | (lines.isRefused(p) ? REFUSED : 0) | (old ? OLD : 0));
				});
				h.upTo.put(month, stopped[0] >= 0 ? stopped[0] : end);
				if (stopped[0] >= 0)
				{
					return false;
				}
			}
			h.whole = true;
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
		forgetPairs();
	}

	/** The same, but what the site has as this account's stays known: it can have the rest as the other one's. */
	void again(String account)
	{
		Has h = accounts.get(account);
		if (h != null)
		{
			LongIntMap ids = new LongIntMap(256);
			h.ids.forEach((id, is) -> ids.put(id, is == NONE ? NONE : is & ~REFUSED));
			h.ids = ids;
		}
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

	/** The site took the trade as this account's, or had it. */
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

	/**
	 * Whose a result of 1.x is that names no trades, as far as the 1.x files go that aren't upgraded: which results those hold isn't known, so
	 * when the account has trades of one, this can be a result of that one.
	 */
	Whose numbers(String account)
	{
		Has a = accounts.get(account);
		Whose out = Whose.ITS;
		for (Has f : a == null ? Collections.<Has>emptySet() : files.values())
		{
			if (f.account.equals(account) || pair(a, f).shared == 0 || a.named && !f.named)
			{
				continue;
			}
			if (f.is(V2Runtime.Coming.Is.QUEUED))
			{
				return Whose.WAITS;
			}
			out = compare(a, f) > 0 ? out : Whose.LATER;
		}
		return out;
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
		boolean waits = false;
		Has ask = null;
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
				if (w == Whose.OTHERS && isAsked(a, mine, b, its))
				{
					ask = b; // (it can still be a third one's for sure)
				}
				else if (w == Whose.OTHERS)
				{
					if ((its & REMOTE) == 0 || !MINE.equals(noted(a, b)))
					{
						note.put(b.account, THEIRS); // (the site can have this one as the other's, and what the player said is still true of the rest)
					}
					return w;
				}
				if (w == Whose.ITS && b.store != null && ((mine | its) & (REMOTE | REFUSED)) == 0 && rule(a, b) == 0)
				{
					note.put(b.account, MINE); // stays so when the other one is switched on again
				}
				waits |= w == Whose.WAITS;
			}
		}
		if (ask != null)
		{
			note.put(ask.account, DOUBT);
			return Whose.OTHERS;
		}
		return waits ? Whose.WAITS : with.isEmpty() ? Whose.ITS : whenTheOtherIsClosed(account, trade, with);
	}

	private Whose between(Has a, int mine, Has b, int its)
	{
		if ((mine & REMOTE) != (its & REMOTE))
		{
			return (mine & REMOTE) != 0 ? Whose.ITS : Whose.OTHERS;
		}
		// (what isn't sent while the player is asked wasn't refused)
		if ((mine & REFUSED) != 0 && !wasAsked(a, b))
		{
			return Whose.OTHERS;
		}
		if ((mine & REMOTE) != 0 || (its & REFUSED) != 0 && !wasAsked(b, a))
		{
			return Whose.ITS;
		}
		if (b.store != null && isMadeAgain(b))
		{
			return Whose.WAITS; // whether the site has it as that one's, under another id, is known then
		}
		if (a.named == b.named && b.is(V2Runtime.Coming.Is.QUEUED))
		{
			return Whose.WAITS;
		}
		return compare(a, b) > 0 ? Whose.ITS : Whose.OTHERS;
	}

	private boolean isMadeAgain(Has b)
	{
		AccountRuntime r = runtime.accountRuntime(b.account);
		return renaming.test(b.account) || r != null && r.store != b.store;
	}

	/** Of a trade that isn't sent: only the player knows whose it is. (What the site has isn't in doubt.) */
	private boolean isAsked(Has a, int mine, Has b, int its)
	{
		return ((mine | its) & REMOTE) == 0 && compare(a, b) == 0;
	}

	/** What the files say. Above 0: a trade both have is the first one's. 0: nothing tells. */
	private static int rule(Has a, Has b)
	{
		if (a.named != b.named)
		{
			return Boolean.compare(a.named, b.named);
		}
		if (b.file != null && b.file.getAccount() == null && (a.took.contains(b.account) || a.took.contains(b.stamp) || a.account.equals(b.file.getCharacter())
			|| nameOf(b.account).equals(a.called)))
		{
			return 1; // the file is the account's own: it took it over, or it has that name now, and gets the file at its next login
		}
		Pair p = pair(a, b);
		int is = Boolean.compare(p.first > 0, p.second > 0 || !b.whole);
		return is > 0 && isCopyOf(a, b) || is < 0 && isCopyOf(b, a) ? 0 : is;
	}

	/** 1.x first saw items of the first one's file under the other one's name, and none the other way around. */
	private static boolean isCopyOf(Has a, Has b)
	{
		return b.of != null && a.names.contains(b.of) && !b.names.contains(a.of);
	}

	private static Pair pair(Has a, Has b)
	{
		Pair was = a.pairs.get(b);
		if (was != null && was.ofFirst == a.changes && was.ofSecond == b.changes)
		{
			return was;
		}
		Pair p = new Pair();
		p.ofFirst = a.changes;
		p.ofSecond = b.changes;
		a.ids.forEach((id, is) ->
		{
			if (is != NONE && (is & (OLD | RESULT)) == OLD)
			{
				boolean both = b.ids.get(id, NONE) != NONE;
				p.shared += both ? 1 : 0;
				p.first += both ? 0 : 1;
			}
		});
		b.ids.forEach((id, is) -> p.second += is != NONE && (is & (OLD | RESULT)) == OLD && a.ids.get(id, NONE) == NONE ? 1 : 0);
		a.pairs.put(b, p);
		return p;
	}

	/** Above 0: a trade both have is the first one's. 0: nothing tells, and the player didn't say. The first one is an account. */
	private int compare(Has a, Has b)
	{
		int is = rule(a, b);
		if (is > 0 || is < 0 && (b.file == null || b.named || b.is(V2Runtime.Coming.Is.QUEUED)))
		{
			return is;
		}
		// the player's switch does, and that stays so
		boolean mine = isSaid(a, b), its = isSaid(b, a);
		return mine != its ? Boolean.compare(mine, its) : Boolean.compare(isOff(b), isOff(a));
	}

	/** Whether the player switched it off. (One that went off by itself, as another one has its trades, says nothing about whose they are.) */
	private boolean isOff(Has h)
	{
		return h.file != null && h.file.isOff()
			|| runtime.leftOut().contains(h.account) && !(h.store != null && AccountState.OTHERS_TOO.equals(h.store.state().own()));
	}

	private boolean wasAsked(Has a, Has b)
	{
		String is = noted(a, b);
		return DOUBT.equals(is) || TOLD.equals(is);
	}

	private boolean isSaid(Has a, Has b)
	{
		String is = noted(a, b);
		return MINE.equals(is) || TOLD.equals(is);
	}

	/**
	 * The site has a trade as this account's. When it isn't sent from here, as nothing told whose it is or the player said something else,
	 * another PC knows, and the site keeps it.
	 *
	 * @param section of the account: its {@link #WITH} gets {@link #TOLD}, if nothing told whose the trades are. What was known of the rest
	 *                stays, as the site can have a part as each one's: the section gets {@link #AGAIN} then
	 * @return whether it is new
	 */
	boolean told(String account, String trade, JsonObject section)
	{
		JsonObject with = section.getAsJsonObject(WITH);
		long id = LongIntMap.hash(trade);
		Has a = accounts.get(account);
		if (a == null || (Math.max(0, a.ids.get(id, NONE)) & REMOTE) != 0)
		{
			return false;
		}
		boolean some = false;
		for (Map<String, Has> all : java.util.Arrays.asList(accounts, files))
		{
			for (Has b : all.values())
			{
				String is = b == a || b.ids.get(id, NONE) == NONE || !with.has(b.account) ? MINE : with.get(b.account).getAsString();
				if (is.equals(MINE) || is.equals(TOLD) || !is.equals(DOUBT) && section.has(AGAIN))
				{
					continue;
				}
				if (is.equals(DOUBT))
				{
					with.addProperty(b.account, TOLD);
				}
				else
				{
					section.addProperty(AGAIN, true);
				}
				some = true;
			}
		}
		return some;
	}

	/** What {@link #WITH} of the first one says of the other. */
	private String noted(Has a, Has b)
	{
		AccountRuntime r = runtime.accountRuntime(a.account);
		JsonObject s = r == null ? null : r.store.state().section(LedgerSync.SECTION);
		return s != null && s.has(WITH) && s.getAsJsonObject(WITH).has(b.account) ? s.getAsJsonObject(WITH).get(b.account).getAsString() : null;
	}

	/** An account it shares trades with is on this computer, but can't be read now: which ones isn't known. */
	private Whose whenTheOtherIsClosed(String account, String trade, Set<String> with)
	{
		Has a = accounts.get(account);
		boolean old = a == null || (Math.max(0, a.ids.get(LongIntMap.hash(trade), NONE)) & (OLD | REMOTE)) == OLD;
		return old && with.stream().anyMatch(this::isClosed) ? Whose.WAITS : Whose.ITS;
	}

	private boolean isClosed(String account)
	{
		return !accounts.containsKey(account) && files.values().stream().noneMatch(f -> f.account.equals(account)) && isHere(account);
	}

	/** Whose the trades are that both have, by what is known now: above 0 the first one's, 0 nothing tells. */
	int clear(String account, String other)
	{
		// (an account whose file couldn't be upgraded is open without its trades from 1.x)
		Has a = accounts.get(account), b = files.values().stream().filter(f -> f.account.equals(other)).findAny().orElse(accounts.get(other));
		return isRead(a) && isRead(b) ? compare(a, b) : 0;
	}

	/** What it has is known: it isn't being upgraded, nor was it opened anew since it was read (a recalculation, or its upgrade at last). */
	private boolean isRead(Has h)
	{
		if (h == null || h.store == null)
		{
			return h != null && !h.is(V2Runtime.Coming.Is.QUEUED);
		}
		return h.whole && runtime.accountRuntime(h.account) != null && !isMadeAgain(h);
	}

	/** Why trades that another one has too don't go as the account's, for the player. Null: they do, or it goes on by itself. */
	SyncV2Status.Shared why(String account, Set<String> with, boolean shares)
	{
		Has a = accounts.get(account);
		if (a == null || !shares || runtime.leftOut().contains(account))
		{
			return null;
		}
		Map<SyncV2Status.Shared.Why, String> all = new EnumMap<>(SyncV2Status.Shared.Why.class);
		a.ids.forEach((id, mine) ->
		{
			if ((mine & (REMOTE | RESULT)) == 0)
			{
				why(a, id, mine, all);
			}
		});
		with.stream().filter(b -> isClosed(b) && runtime.cantOpen(b)).findFirst().ifPresent(b -> all.put(SyncV2Status.Shared.Why.CLOSED, b));
		// (in the order of Why)
		return all.entrySet().stream().findFirst().map(e -> new SyncV2Status.Shared(e.getValue(), e.getKey())).orElse(null);
	}

	private void why(Has a, long id, int mine, Map<SyncV2Status.Shared.Why, String> all)
	{
		Has ask = null;
		for (Map<String, Has> some : java.util.Arrays.asList(accounts, files))
		{
			for (Has b : some.values())
			{
				int its = b.account.equals(a.account) ? NONE : b.ids.get(id, NONE);
				if (its == NONE || between(a, mine, b, its) != Whose.OTHERS)
				{
					continue;
				}
				if (isAsked(a, mine, b, its))
				{
					ask = b;
					continue;
				}
				if ((its & REMOTE) != 0)
				{
					all.putIfAbsent(SyncV2Status.Shared.Why.SYNCED, b.account);
				}
				else if (b.is(V2Runtime.Coming.Is.FAILED))
				{
					all.putIfAbsent(runtime.cantOpen(b.account) ? SyncV2Status.Shared.Why.CLOSED : SyncV2Status.Shared.Why.FAILED, b.account);
				}
				return;
			}
		}
		if (ask != null)
		{
			all.putIfAbsent(ask.is(V2Runtime.Coming.Is.FAILED) ? runtime.cantOpen(ask.account) ? SyncV2Status.Shared.Why.CLOSED : SyncV2Status.Shared.Why.FAILED_ASK : ask.file != null ? SyncV2Status.Shared.Why.FILE
				: runtime.leftOut().contains(ask.account) ? SyncV2Status.Shared.Why.ASK_OFF : SyncV2Status.Shared.Why.ASK, ask.account);
		}
	}
}
