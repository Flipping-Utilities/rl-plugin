package com.flippingutilities.v2.unresolved;

import com.flippingutilities.v2.ledger.LedgerStore;
import com.flippingutilities.v2.ledger.PriceSource;
import com.flippingutilities.v2.model.Confidence;
import com.flippingutilities.v2.model.Kinds;
import com.flippingutilities.v2.model.RecordCodec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Phase 1's results kept between starts, so a start only rescans the items that changed (W4 first pass: 22-54 s of
 * background CPU and disk reads on the largest history, every login, before this).
 * <p>
 * <b>What is kept.</b> Per account and item, the lean rows phase 1 found ({@link Suggestion#lean}), the claims they
 * make, the pre-2.0 cut-off the item's fills give ({@link Detectors#legacyUntil}) and which names and prices the scan
 * read. Only results made of pre-2.0 rows (and items with no row at all) are kept: 2.0-era rows are engine-checked
 * during the scan and broken-order rows are previewed, so their items are always scanned. The previews of the
 * broken-order removals and the engine checks of sure guesses are kept too ({@link Removal}, {@link Check}): the
 * rescan of such an item is cheap, its engine previews may not be.
 * <p>
 * <b>When a kept result is used</b> (otherwise the item is scanned):
 * <ul>
 *   <li>the same format, detector version ({@link Det#VERSION}), recipe catalog, accounts, account groups (profile
 *   records) and time zone ({@link #global});</li>
 *   <li>no journal line concerning the item, or an input of a recipe making it, arrived since the result was made, on
 *   any account. Journals are append-only, so this reads only the lines after the position recorded with the cache
 *   ({@link Tail}); a choice line without items (a standing rule) there rescans everything;</li>
 *   <li>the item's per-account signature in the ledger snapshot (index rows and open lots, of the item and of its
 *   recipe inputs, on every account) is the one it was made with;</li>
 *   <li>the names, account names and prices the scan read are still the same.</li>
 * </ul>
 * Any unreadable file, mismatch or exception means a scan: the cache is disposable, deleting it is always safe.
 * <p>
 * <b>Several clients.</b> The file lives in each account's folder ({@link #FILE}), next to its derived state, and only
 * the profile's writer writes it ({@link Store#writer}); followers read it, and recompute what doesn't match. A folder
 * rewritten by an upgrade loses it with the old folder.
 */
public final class PassCache
{
	public static final String FILE = "unresolved-cache.bin";
	static final int MAGIC = 0x46555734; // "FUW4"
	static final int FORMAT = 4;

	/** Where the cache files are and how the journals are read. */
	public interface Store
	{
		/** The account's cache file, or null. */
		byte[] read(String account) throws IOException;

		/** Replaces the account's cache file (only the profile's writer calls it). */
		void write(String account, byte[] data) throws IOException;

		/** True when this client is the profile's writer (followers never write the cache). */
		boolean writer();

		/** The journals, read only: {@link LedgerStore#loadMonths} for the tail, {@link LedgerStore#loadProfile} for groups. */
		LedgerStore journal();
	}

	/** Reads and writes account files through two functions. */
	public interface Files
	{
		byte[] read(String account) throws IOException;

		void write(String account, byte[] data) throws IOException;
	}

	public static Store store(LedgerStore journal, Files files, BooleanSupplier writer)
	{
		return new Store()
		{
			@Override
			public byte[] read(String account) throws IOException
			{
				return files.read(account);
			}

			@Override
			public void write(String account, byte[] data) throws IOException
			{
				files.write(account, data);
			}

			@Override
			public boolean writer()
			{
				return writer.getAsBoolean();
			}

			@Override
			public LedgerStore journal()
			{
				return journal;
			}
		};
	}

	/** Files in memory (tests, measurements). */
	public static Files memoryFiles(Map<String, byte[]> into)
	{
		return new Files()
		{
			@Override
			public byte[] read(String account)
			{
				return into.get(account);
			}

			@Override
			public void write(String account, byte[] data)
			{
				into.put(account, data);
			}
		};
	}

	/** Files in memory, writer, over a journal (tests). */
	public static Store memory(LedgerStore journal)
	{
		return store(journal, memoryFiles(new ConcurrentHashMap<>()), () -> true);
	}

	// ================================================================== the journal tail

	/**
	 * How far an account's journal was read: per arrival month (as {@link LedgerStore#loadMonths} files lines), the last
	 * position seen. Months are tracked separately because the previous month stays open for appends (a late inbox line
	 * lands there after this month's lines), and within one month positions only grow.
	 */
	static final class Tail
	{
		final TreeMap<YearMonth, Long> ends;

		Tail(TreeMap<YearMonth, Long> ends)
		{
			this.ends = ends;
		}
	}

	/** What arrived since the tails: the items concerned, and whether a line without items (a rule) did. */
	static final class Changes
	{
		final Set<Integer> items = new TreeSet<>();
		boolean everything;
		/** Where the next start reads from, per account. */
		final Map<String, Tail> tails = new TreeMap<>();
	}

	/** Two days: covers time zones and clocks at a month's turn. */
	private static final long MARGIN_MS = 2 * 24 * 3_600_000L;

	private static YearMonth monthOf(long ms)
	{
		return YearMonth.from(Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC));
	}

	/**
	 * Reads every account's journal after its tail ({@code since}; absent: the account's first start with a cache, which
	 * reads the open months) and returns what arrived and the new tails. Each month from the tail's oldest (at least the
	 * previous month, which is still open for appends) to this one is read on its own; a line counts as new when it is
	 * past that month's end in the tail. Call it before the snapshot the pass reads, so every line it counts as seen is in
	 * that snapshot.
	 */
	static Changes changes(LedgerStore journal, List<String> accounts, Map<String, Tail> since, long now) throws IOException
	{
		Changes out = new Changes();
		YearMonth last = monthOf(now + MARGIN_MS);
		YearMonth open = monthOf(now - MARGIN_MS).minusMonths(1);
		for (String a : accounts)
		{
			Tail t = since.get(a);
			YearMonth first = t == null || t.ends.isEmpty() || t.ends.firstKey().isAfter(open) ? open : t.ends.firstKey();
			TreeMap<YearMonth, Long> ends = new TreeMap<>();
			for (YearMonth m = first; !m.isAfter(last); m = m.plusMonths(1))
			{
				Long end = t == null ? null : t.ends.get(m);
				long after = end == null ? Long.MIN_VALUE : end;
				long[] max = {after};
				journal.loadMonths(a, m, m, r -> {
					if (r.getPosition() <= after)
					{
						return;
					}
					max[0] = Math.max(max[0], r.getPosition());
					if (r.getItems() == null || r.getItems().length == 0)
					{
						String k = r.getRecord().kind();
						if (Kinds.DECISION.equals(k) || Kinds.POLICY.equals(k) || Kinds.ACCOUNT.equals(k))
						{
							out.everything = true;
						}
						return;
					}
					for (int i : r.getItems())
					{
						out.items.add(i);
					}
				});
				if (!m.isBefore(open))
				{
					ends.put(m, max[0]);
				}
			}
			out.tails.put(a, new Tail(ends));
		}
		return out;
	}

	/** Digest of the profile records (account groups): a group change changes which lots an item's sales share. */
	static long profileDigest(LedgerStore journal) throws IOException
	{
		long[] h = {17};
		journal.loadProfile(r -> h[0] = mix(h[0], RecordCodec.encode(r.getRecord()).hashCode()));
		return h[0];
	}

	static long mix(long h, long v)
	{
		h ^= v + 0x9E3779B97F4A7C15L + (h << 6) + (h >>> 2);
		return h * 0xff51afd7ed558ccdL;
	}

	static long mix(long h, String s)
	{
		return mix(h, s == null ? 0x5bd1e995L : s.hashCode());
	}

	// ================================================================== what a scan read

	/** Names, account names and prices one item's scan read: a kept result is used only while they are the same. */
	static final class Lookups
	{
		final Set<Integer> names = new TreeSet<>();
		final Set<String> accounts = new TreeSet<>();
		final Set<Integer> prices = new TreeSet<>();

		void clear()
		{
			names.clear();
			accounts.clear();
			prices.clear();
		}

		Lookups copy()
		{
			Lookups l = new Lookups();
			l.names.addAll(names);
			l.accounts.addAll(accounts);
			l.prices.addAll(prices);
			return l;
		}

		long digest(IntFunction<String> itemNames, Function<String, String> accountNames, PriceSource prices, long now)
		{
			long h = 31;
			for (int i : names)
			{
				h = mix(mix(h, i), itemNames.apply(i));
			}
			for (String a : accounts)
			{
				h = mix(mix(h, a), accountNames.apply(a));
			}
			for (int i : this.prices)
			{
				Long v = prices.unitValue(i, now);
				h = mix(mix(h, i), v == null ? 0x7f4a7c15L : v);
			}
			return h;
		}
	}

	// ================================================================== entries

	/** One account+item's kept result. */
	static final class Entry
	{
		final int item;
		final long signature;
		final Lookups lookups;
		final long lookupDigest;
		/** Pre-2.0 cut-off per account the item's fills gave. */
		final Map<String, Long> legacy;
		final List<Suggestion> rows;

		Entry(int item, long signature, Lookups lookups, long lookupDigest, Map<String, Long> legacy, List<Suggestion> rows)
		{
			this.item = item;
			this.signature = signature;
			this.lookups = lookups;
			this.lookupDigest = lookupDigest;
			this.legacy = legacy;
			this.rows = rows;
		}
	}

	/**
	 * The engine preview of a broken-order removal ("remove the extra order"): one preview can take seconds on a large
	 * component, so it is kept, in memory and in the file, while every account+item of the removal's engine components
	 * ({@code deps}) has the ledger signature it had ({@code fingerprint}).
	 */
	static final class Removal
	{
		final AccountItem[] deps;
		final long fingerprint;
		final long profitDelta;
		final long unresolvedQtyDelta;

		Removal(AccountItem[] deps, long fingerprint, long profitDelta, long unresolvedQtyDelta)
		{
			this.deps = deps;
			this.fingerprint = fingerprint;
			this.profitDelta = profitDelta;
			this.unresolvedQtyDelta = unresolvedQtyDelta;
		}
	}

	/**
	 * An engine check of a sure guess (the service's cached check: see {@code UnresolvedService.Checked}), kept so a start
	 * doesn't preview the live guesses again: valid while its guess has the same estimate and unpaired units and every
	 * account+item of {@code deps} has the ledger signature it had.
	 */
	static final class Check
	{
		final AccountItem[] deps;
		final long fingerprint;
		final Long estimate;
		final long uncovered;
		final Long previewDelta;
		final long unresolvedQtyDelta;
		final String problem;

		Check(AccountItem[] deps, long fingerprint, Long estimate, long uncovered, Long previewDelta, long unresolvedQtyDelta, String problem)
		{
			this.deps = deps;
			this.fingerprint = fingerprint;
			this.estimate = estimate;
			this.uncovered = uncovered;
			this.previewDelta = previewDelta;
			this.unresolvedQtyDelta = unresolvedQtyDelta;
			this.problem = problem;
		}
	}

	/** One account's file, decoded. */
	static final class Loaded
	{
		final long global;
		final Tail tail;
		final Map<Integer, Entry> entries;
		/** Broken-order removal previews by check id (by {@code UnresolvedService.removalId}, in the file of their account). */
		final Map<String, Removal> removals;
		/** Engine checks of sure guesses by check id (in the file of their suggestion's account). */
		final Map<String, Check> checks;

		Loaded(long global, Tail tail, Map<Integer, Entry> entries, Map<String, Removal> removals, Map<String, Check> checks)
		{
			this.checks = checks;
			this.global = global;
			this.tail = tail;
			this.entries = entries;
			this.removals = removals;
		}
	}

	static byte[] encode(long global, Tail tail, List<Entry> entries, Map<String, Removal> removals, Map<String, Check> checks)
		throws IOException
	{
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (DataOutputStream out = new DataOutputStream(new GZIPOutputStream(bytes, 1 << 16)))
		{
			out.writeInt(MAGIC);
			out.writeInt(FORMAT);
			out.writeLong(global);
			out.writeInt(tail.ends.size());
			for (Map.Entry<YearMonth, Long> m : tail.ends.entrySet())
			{
				out.writeInt(m.getKey().getYear() * 12 + m.getKey().getMonthValue() - 1);
				out.writeLong(m.getValue());
			}
			out.writeInt(entries.size());
			for (Entry e : entries)
			{
				out.writeInt(e.item);
				out.writeLong(e.signature);
				out.writeLong(e.lookupDigest);
				ints(out, e.lookups.names);
				out.writeInt(e.lookups.accounts.size());
				for (String a : e.lookups.accounts)
				{
					out.writeUTF(a);
				}
				ints(out, e.lookups.prices);
				out.writeInt(e.legacy.size());
				for (Map.Entry<String, Long> l : e.legacy.entrySet())
				{
					out.writeUTF(l.getKey());
					out.writeLong(l.getValue());
				}
				out.writeInt(e.rows.size());
				for (Suggestion s : e.rows)
				{
					row(out, s);
				}
			}
			out.writeInt(removals.size());
			for (Map.Entry<String, Removal> r : removals.entrySet())
			{
				out.writeUTF(r.getKey());
				Removal v = r.getValue();
				out.writeInt(v.deps.length);
				for (AccountItem dep : v.deps)
				{
					out.writeUTF(dep.getAccount());
					out.writeInt(dep.getItem());
				}
				out.writeLong(v.fingerprint);
				out.writeLong(v.profitDelta);
				out.writeLong(v.unresolvedQtyDelta);
			}
			out.writeInt(checks.size());
			for (Map.Entry<String, Check> c : checks.entrySet())
			{
				out.writeUTF(c.getKey());
				Check v = c.getValue();
				out.writeInt(v.deps.length);
				for (AccountItem dep : v.deps)
				{
					out.writeUTF(dep.getAccount());
					out.writeInt(dep.getItem());
				}
				out.writeLong(v.fingerprint);
				nullableLong(out, v.estimate);
				out.writeLong(v.uncovered);
				nullableLong(out, v.previewDelta);
				out.writeLong(v.unresolvedQtyDelta);
				str(out, v.problem);
			}
		}
		return bytes.toByteArray();
	}

	/** One lean row, as {@link #decodeRow} reads it back. */
	static void row(DataOutputStream out, Suggestion s) throws IOException
	{
		out.writeUTF(s.getKey());
		out.writeUTF(s.getDetector());
		out.writeUTF(s.getAccount());
		out.writeInt(s.getItemId());
		str(out, s.getItemName());
		str(out, s.getGuessText());
		str(out, s.getGuessResult());
		str(out, s.getGroup());
		str(out, s.getGuessChoice());
		out.writeLong(s.getQty());
		out.writeLong(s.getUncovered());
		out.writeLong(s.getAtMs());
		out.writeLong(s.getStake());
		out.writeByte(s.recordConfidence() == null ? -1 : s.recordConfidence().ordinal());
		out.writeBoolean(s.isLive());
		out.writeLong(s.rawValueNow());
		out.writeLong(s.rawEstimate());
		Suggestion.ChoiceSpec spec = s.spec();
		out.writeInt(spec.ids.length);
		for (int i = 0; i < spec.ids.length; i++)
		{
			out.writeUTF(spec.ids[i]);
			out.writeByte(spec.inputs[i].ordinal());
			out.writeBoolean(spec.deferred[i]);
			out.writeLong(s.deltas()[i]);
		}
		List<Suggestion.Claim> claims = s.getClaims();
		out.writeInt(claims.size());
		for (Suggestion.Claim c : claims)
		{
			out.writeUTF(c.getAccount());
			out.writeInt(c.getItemId());
			out.writeLong(c.getUnits());
			str(out, c.getRef());
		}
	}

	static Loaded decode(byte[] data, Suggestion.Interner in) throws IOException
	{
		try (DataInputStream d = new DataInputStream(new GZIPInputStream(new ByteArrayInputStream(data), 1 << 16)))
		{
			if (d.readInt() != MAGIC || d.readInt() != FORMAT)
			{
				return null;
			}
			long global = d.readLong();
			int months = d.readInt();
			TreeMap<YearMonth, Long> ends = new TreeMap<>();
			for (int i = 0; i < months; i++)
			{
				int ord = d.readInt();
				ends.put(YearMonth.of(ord / 12, ord % 12 + 1), d.readLong());
			}
			Tail tail = new Tail(ends);
			int n = d.readInt();
			Map<Integer, Entry> entries = new HashMap<>(n * 2);
			for (int k = 0; k < n; k++)
			{
				int item = d.readInt();
				long sig = d.readLong();
				long digest = d.readLong();
				Lookups l = new Lookups();
				readInts(d, l.names);
				int na = d.readInt();
				for (int i = 0; i < na; i++)
				{
					l.accounts.add(d.readUTF());
				}
				readInts(d, l.prices);
				int nl = d.readInt();
				Map<String, Long> legacy = nl == 0 ? Collections.emptyMap() : new TreeMap<>();
				for (int i = 0; i < nl; i++)
				{
					legacy.put(d.readUTF(), d.readLong());
				}
				int nr = d.readInt();
				List<Suggestion> rows = nr == 0 ? Collections.emptyList() : new ArrayList<>(nr);
				for (int i = 0; i < nr; i++)
				{
					rows.add(decodeRow(d, in));
				}
				entries.put(item, new Entry(item, sig, l, digest, legacy, rows));
			}
			int nrm = d.readInt();
			Map<String, Removal> removals = new HashMap<>();
			for (int k = 0; k < nrm; k++)
			{
				String id = d.readUTF();
				AccountItem[] deps = new AccountItem[d.readInt()];
				for (int i = 0; i < deps.length; i++)
				{
					deps[i] = AccountItem.of(in.of(d.readUTF()), d.readInt());
				}
				removals.put(id, new Removal(deps, d.readLong(), d.readLong(), d.readLong()));
			}
			int nck = d.readInt();
			Map<String, Check> checks = new HashMap<>();
			for (int k = 0; k < nck; k++)
			{
				String id = d.readUTF();
				AccountItem[] deps = new AccountItem[d.readInt()];
				for (int i = 0; i < deps.length; i++)
				{
					deps[i] = AccountItem.of(in.of(d.readUTF()), d.readInt());
				}
				long fp = d.readLong();
				Long estimate = readNullableLong(d);
				long uncovered = d.readLong();
				Long preview = readNullableLong(d);
				long unresolved = d.readLong();
				checks.put(id, new Check(deps, fp, estimate, uncovered, preview, unresolved, readStr(d)));
			}
			return new Loaded(global, tail, entries, removals, checks);
		}
	}

	static Suggestion decodeRow(DataInputStream d, Suggestion.Interner in) throws IOException
	{
		String key = d.readUTF();
		String det = d.readUTF();
		String account = d.readUTF();
		int item = d.readInt();
		String name = readStr(d), guessText = readStr(d), guessResult = readStr(d), group = readStr(d), guessChoice = readStr(d);
		long qty = d.readLong(), uncovered = d.readLong(), at = d.readLong(), stake = d.readLong();
		int conf = d.readByte();
		boolean live = d.readBoolean();
		long valueNow = d.readLong(), estimate = d.readLong();
		int nc = d.readInt();
		String[] ids = new String[nc];
		Choice.Input[] inputs = new Choice.Input[nc];
		boolean[] deferred = new boolean[nc];
		long[] deltas = new long[nc];
		for (int i = 0; i < nc; i++)
		{
			ids[i] = d.readUTF();
			inputs[i] = Choice.Input.values()[d.readByte()];
			deferred[i] = d.readBoolean();
			deltas[i] = d.readLong();
		}
		int ncl = d.readInt();
		List<Suggestion.Claim> claims = ncl == 0 ? Collections.emptyList() : new ArrayList<>(ncl);
		for (int i = 0; i < ncl; i++)
		{
			claims.add(new Suggestion.Claim(d.readUTF(), d.readInt(), d.readLong(), readStr(d)));
		}
		return Suggestion.lean(key, det, account, item, name, guessText, guessResult, group, guessChoice, qty, uncovered, at, stake,
			conf < 0 ? null : Confidence.values()[conf], live, valueNow, estimate, Suggestion.ChoiceSpec.of(ids, inputs, deferred),
			deltas, claims, in);
	}

	private static void ints(DataOutputStream out, Set<Integer> v) throws IOException
	{
		out.writeInt(v.size());
		for (int i : v)
		{
			out.writeInt(i);
		}
	}

	private static void readInts(DataInputStream d, Set<Integer> into) throws IOException
	{
		int n = d.readInt();
		for (int i = 0; i < n; i++)
		{
			into.add(d.readInt());
		}
	}

	private static void str(DataOutputStream out, String s) throws IOException
	{
		out.writeBoolean(s != null);
		if (s != null)
		{
			out.writeUTF(s);
		}
	}

	private static String readStr(DataInputStream d) throws IOException
	{
		return d.readBoolean() ? d.readUTF() : null;
	}

	private static void nullableLong(DataOutputStream out, Long v) throws IOException
	{
		out.writeBoolean(v != null);
		if (v != null)
		{
			out.writeLong(v);
		}
	}

	private static Long readNullableLong(DataInputStream d) throws IOException
	{
		return d.readBoolean() ? d.readLong() : null;
	}

	/** Bytes of a row (the cached == fresh comparison in tests). */
	static byte[] rowBytes(Suggestion s)
	{
		ByteArrayOutputStream b = new ByteArrayOutputStream();
		try (DataOutputStream out = new DataOutputStream(b))
		{
			row(out, s);
		}
		catch (IOException e)
		{
			throw new IllegalStateException(e);
		}
		return b.toByteArray();
	}

	private PassCache()
	{
	}
}
