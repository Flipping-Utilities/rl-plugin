package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.RecordCodec;
import com.flippingutilities.v2.model.SuggestionRecord;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.VoidRecord;
import com.flippingutilities.v2.storage.JournalLines;
import com.flippingutilities.v2.sync.SyncLedger;
import com.flippingutilities.v2.sync.SyncResult;
import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import lombok.extern.slf4j.Slf4j;

/**
 * W7's {@link SyncLedger} over the runtime's journals (called on the sync thread; the work runs on the ledger thread).
 * <ul>
 * <li><b>Outbox.</b> Per account, a watermark (section {@code sync}, {@code pushedPos} of account.json): every line at
 * or after it that didn't come from the server is pending. Lines sent and not answered yet are in flight; the watermark
 * moves to the oldest line still in flight (or past the last answered one). A crash resends what was in flight, which
 * the server answers {@code unchanged}.</li>
 * <li><b>Remote records.</b> Facts and choices from other devices go through {@link com.flippingutilities.v2.ledger.LedgerEngine#appendRemote},
 * which re-derives transactions and adopts the remote ids when their content matches (the entry point for remote
 * transactions: they are id hints, see {@link #adopted}). Exact copies of lines already in the journal (our own
 * pushes coming back, or the same v1 file converted on two computers) are skipped by content hash.</li>
 * <li><b>Writer flag / dropped automatic records.</b> Kept for the status only: the W2 engine still matches on
 * every device (the follower mode that takes the holder's transactions as they are is W2's open "adopt" item, see
 * docs/v2/sync.md), so refused automatic lines are only marked answered here.</li>
 * </ul>
 * Off by default (see the plugin's sync v2 switch): nothing here runs unless the user turned sync v2 on.
 */
@Slf4j
public final class LedgerSync implements SyncLedger
{
	static final String SECTION = "sync";
	static final String PUSHED_POS = "pushedPos";

	private final V2Runtime runtime;
	/** Per account: positions sent and not answered yet (sync thread). */
	private final Map<String, TreeSet<Long>> inflight = new HashMap<>();
	/** Per account: content hashes of journal lines, for skipping remote copies of what we have (ledger thread). */
	private final Map<String, long[]> hashes = new HashMap<>();
	private final Map<String, Long> hashedUpTo = new HashMap<>();
	/** Per account: positions journaled from the server, never pushed back (ledger thread). */
	private final Map<String, java.util.Set<Long>> fromServer = new HashMap<>();
	private final Map<String, Boolean> writer = new java.util.concurrent.ConcurrentHashMap<>();
	private volatile long adopted;
	private volatile long skipped;
	private volatile long dropped;

	public LedgerSync(V2Runtime runtime)
	{
		this.runtime = runtime;
	}

	// ------------------------------------------------------------------ outbox

	@Override
	public List<Outgoing> pending(int max)
	{
		List<Outgoing> out = runtime.read(() ->
		{
			List<Outgoing> o = new ArrayList<>();
			for (String hash : runtime.upgradedAccounts())
			{
				AccountRuntime a = runtime.accountRuntime(hash);
				if (a == null || !a.store.holdsLease() || o.size() >= max)
				{
					continue;
				}
				long from = pushedPos(a);
				TreeSet<Long> flying = inflight.computeIfAbsent(hash, k -> new TreeSet<>());
				java.util.Set<Long> remote = fromServer.getOrDefault(hash, Collections.emptySet());
				List<YearMonth> months = a.store.months();
				if (months.isEmpty())
				{
					continue;
				}
				YearMonth first = from == 0 ? months.get(0) : JournalLines.monthOf(from);
				YearMonth last = months.get(months.size() - 1);
				int[] room = {max - o.size()};
				a.store.loadMonths(first.isAfter(last) ? last : first, last, e ->
				{
					if (room[0] <= 0 || e.getPosition() < from || flying.contains(e.getPosition())
						|| remote.contains(e.getPosition()) || !syncable(e.getRecord()))
					{
						return;
					}
					o.add(new Outgoing(hash, e.getRecord(), e.getPosition()));
					room[0]--;
				});
			}
			return o;
		}).join();
		for (Outgoing g : out)
		{
			inflight.computeIfAbsent(g.getAccount(), k -> new TreeSet<>()).add(g.getToken());
		}
		return out;
	}

	private static boolean syncable(LedgerRecord r)
	{
		return r instanceof TradeRecord || r instanceof FillRecord || r instanceof TransactionRecord || r instanceof VoidRecord
			|| r instanceof DecisionRecord || r instanceof PolicyRecord || r instanceof MovementRecord
			|| r instanceof AccountRecord || r instanceof SuggestionRecord;
	}

	private static long pushedPos(AccountRuntime a)
	{
		JsonObject s = a.store.state().section(SECTION);
		return s.has(PUSHED_POS) ? s.get(PUSHED_POS).getAsLong() : 0;
	}

	@Override
	public void acknowledged(List<Outgoing> sent, List<SyncResult> results)
	{
		answered(sent);
	}

	/** The server answered these lines (accepted, rejected, or refused as stale automatic results). */
	private void answered(List<Outgoing> sent)
	{
		Map<String, Long> newest = new LinkedHashMap<>();
		for (Outgoing g : sent)
		{
			TreeSet<Long> flying = inflight.get(g.getAccount());
			if (flying != null)
			{
				flying.remove(g.getToken());
			}
			newest.merge(g.getAccount(), g.getToken(), Math::max);
		}
		runtime.read(() ->
		{
			for (Map.Entry<String, Long> e : newest.entrySet())
			{
				AccountRuntime a = runtime.accountRuntime(e.getKey());
				if (a == null || !a.store.holdsLease())
				{
					continue;
				}
				TreeSet<Long> flying = inflight.get(e.getKey());
				long mark = flying == null || flying.isEmpty() ? e.getValue() + 1 : flying.first();
				if (mark > pushedPos(a))
				{
					a.store.state().section(SECTION).addProperty(PUSHED_POS, mark);
					a.store.saveState();
				}
			}
			return null;
		}).join();
	}

	@Override
	public void resendAll()
	{
		inflight.clear();
		runtime.read(() ->
		{
			for (String hash : runtime.upgradedAccounts())
			{
				AccountRuntime a = runtime.accountRuntime(hash);
				if (a != null && a.store.holdsLease())
				{
					a.store.state().section(SECTION).addProperty(PUSHED_POS, 0L);
					a.store.saveState();
				}
			}
			return null;
		}).join();
	}

	// ------------------------------------------------------------------ remote

	@Override
	public void applyRemote(List<LedgerRecord> records)
	{
		Map<String, List<LedgerRecord>> byAccount = new LinkedHashMap<>();
		for (LedgerRecord r : records)
		{
			String account = accountOf(r);
			if (account != null)
			{
				byAccount.computeIfAbsent(account, k -> new ArrayList<>()).add(r);
			}
		}
		for (Map.Entry<String, List<LedgerRecord>> e : byAccount.entrySet())
		{
			String account = e.getKey();
			List<StoredRecord> fresh = runtime.read(() ->
			{
				AccountRuntime a = runtime.accountRuntime(account);
				if (a == null || !a.store.holdsLease())
				{
					return null;
				}
				long[] known = hashesOf(account, a);
				List<StoredRecord> lines = new ArrayList<>();
				for (LedgerRecord r : e.getValue())
				{
					if (Arrays.binarySearch(known, hash(r)) >= 0)
					{
						skipped++;
						continue;
					}
					lines.add(StoredRecord.of(timeOf(r), new int[0], r));
				}
				return lines;
			}).join();
			if (fresh == null || fresh.isEmpty())
			{
				continue;
			}
			for (StoredRecord s : fresh)
			{
				if (s.getRecord() instanceof TransactionRecord)
				{
					adopted++;
				}
			}
			List<StoredRecord> journaled = runtime.engine().appendRemote(account, fresh).join();
			runtime.read(() ->
			{
				java.util.Set<Long> remote = fromServer.computeIfAbsent(account, k -> new java.util.HashSet<>());
				for (StoredRecord s : journaled)
				{
					remote.add(s.getPosition());
				}
				return null;
			}).join();
		}
	}

	/** Content hashes of the account's journal, brought up to date with what was appended since (ledger thread). */
	private long[] hashesOf(String account, AccountRuntime a) throws java.io.IOException
	{
		long from = hashedUpTo.getOrDefault(account, 0L);
		List<YearMonth> months = a.store.months();
		long[] known = hashes.getOrDefault(account, new long[0]);
		if (months.isEmpty())
		{
			return known;
		}
		List<Long> added = new ArrayList<>();
		long[] end = {from};
		YearMonth first = from == 0 ? months.get(0) : JournalLines.monthOf(from);
		YearMonth last = months.get(months.size() - 1);
		a.store.loadMonths(first.isAfter(last) ? last : first, last, en ->
		{
			if (en.getPosition() < from)
			{
				return;
			}
			end[0] = Math.max(end[0], en.getPosition() + 1);
			added.add(hash(en.getRecord()));
		});
		if (!added.isEmpty())
		{
			long[] merged = Arrays.copyOf(known, known.length + added.size());
			for (int i = 0; i < added.size(); i++)
			{
				merged[known.length + i] = added.get(i);
			}
			Arrays.sort(merged);
			known = merged;
			hashes.put(account, known);
		}
		hashedUpTo.put(account, end[0]);
		return known;
	}

	/**
	 * 64-bit FNV-1a of what makes a line the same: a fill's trade id and sequence (a second copy would count its units
	 * twice, whatever the server added to it), otherwise the record's canonical line (a repeated trade line or choice
	 * is harmless).
	 */
	static long hash(LedgerRecord r)
	{
		String key;
		if (r instanceof FillRecord)
		{
			key = "f|" + ((FillRecord) r).getTradeId() + "|" + ((FillRecord) r).getSeq();
		}
		else
		{
			// a journal implies its account, the wire carries it: the same line either way
			JsonObject o = RecordCodec.toJson(r);
			o.remove("ac");
			key = o.toString();
		}
		long h = 0xcbf29ce484222325L;
		for (byte b : key.getBytes(StandardCharsets.UTF_8))
		{
			h ^= b & 0xff;
			h *= 0x100000001b3L;
		}
		return h;
	}

	static String accountOf(LedgerRecord r)
	{
		if (r instanceof TradeRecord)
		{
			return ((TradeRecord) r).getAccount();
		}
		if (r instanceof FillRecord)
		{
			return ((FillRecord) r).getAccount();
		}
		if (r instanceof TransactionRecord)
		{
			return ((TransactionRecord) r).getAccount();
		}
		if (r instanceof DecisionRecord)
		{
			return ((DecisionRecord) r).getAccount();
		}
		if (r instanceof MovementRecord)
		{
			return ((MovementRecord) r).getAccount();
		}
		if (r instanceof AccountRecord)
		{
			return ((AccountRecord) r).getId();
		}
		if (r instanceof SuggestionRecord)
		{
			return ((SuggestionRecord) r).getAccount();
		}
		if (r instanceof PolicyRecord)
		{
			return ((PolicyRecord) r).getAccount();
		}
		return null;
	}

	private long timeOf(LedgerRecord r)
	{
		if (r instanceof TradeRecord)
		{
			return ((TradeRecord) r).getUpdatedAt();
		}
		if (r instanceof FillRecord)
		{
			return ((FillRecord) r).getAtMax();
		}
		if (r instanceof DecisionRecord)
		{
			return ((DecisionRecord) r).getMadeAt();
		}
		return runtime.options().now();
	}

	// ------------------------------------------------------------------ writer flag

	@Override
	public void setWriter(String account, boolean writer)
	{
		this.writer.put(account, writer);
	}

	public boolean isWriter(String account)
	{
		return Boolean.TRUE.equals(writer.get(account));
	}

	@Override
	public void dropAutomatic(String account, List<Outgoing> refused)
	{
		dropped += refused.size();
		answered(refused);
	}

	/** Remote transactions handed to the engine as id hints (adopted when the local match has the same content). */
	public long adopted()
	{
		return adopted;
	}

	/** Remote lines skipped because the journal already holds them. */
	public long skipped()
	{
		return skipped;
	}

	public long dropped()
	{
		return dropped;
	}
}
