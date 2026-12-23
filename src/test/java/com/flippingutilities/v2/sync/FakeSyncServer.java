package com.flippingutilities.v2.sync;

import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Kinds;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.RecordCodec;
import com.flippingutilities.v2.model.Shares;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.VoidRecord;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.LongSupplier;

/**
 * In-process model of the site's sync v2 rules that matter to two clients (prices.osrs.cloud
 * {@code src/server/ledger/}): one rev sequence, create-only fills and transactions, sticky voids, the writer lease
 * with epoch and pull-before-match, allocation (user displaces automatic, otherwise {@code OVER_ALLOCATED}) and the
 * cost/proceeds/tax recomputation of flips. One instance is one site; {@link #transport} gives a user's view.
 */
public final class FakeSyncServer
{
	static final long TTL_MS = 120_000;
	private static final Set<String> USER_VOIDS = new HashSet<>(Arrays.asList("decision", "revert", "delete", "cascade"));

	private final LongSupplier clock;
	private final Map<String, UserData> users = new HashMap<>();
	/** Account ids are global on the site: the user who registered each. */
	private final Map<String, String> owners = new HashMap<>();

	public FakeSyncServer(LongSupplier clock)
	{
		this.clock = clock;
	}

	public SyncTransport transport(String user)
	{
		return new SyncTransport()
		{
			@Override
			public SyncWire.Hello hello(Long since)
			{
				synchronized (FakeSyncServer.this)
				{
					long rev = data(user).rev;
					return SyncWire.Hello.builder().protocol(2).schema(1).taxVersion(1).minClient("2.0.0")
						.maxPushRecords(10_000).maxPull(10_000).leaseTtlMs(TTL_MS).leaseRenewMs(30_000)
						.cursor(rev).resync(since != null && since > rev).build();
				}
			}

			@Override
			public SyncWire.Lease lease(String game, String accountId, String deviceId, boolean release, boolean playing) throws SyncException
			{
				return FakeSyncServer.this.lease(user, accountId, deviceId, release);
			}

			@Override
			public SyncWire.PushResponse push(String game, String deviceId, long since, List<SyncLedger.Outgoing> records)
			{
				return FakeSyncServer.this.push(user, deviceId, since, records);
			}

			@Override
			public SyncWire.PullPage pull(String game, long since, int limit)
			{
				return FakeSyncServer.this.pull(user, since, limit);
			}
		};
	}

	/**
	 * A trade as sync v1 stores it (a 1.x build of the 2.0 betas, the site's trade editor): a row of the trades table the
	 * v2 pull reads (prices.osrs.cloud reads.ts pullPage), with the user's next rev, under its own id, and no fill: the
	 * site makes legacy fills only for accounts no 2.0 client ever leased (its site pass, site.ts). The v1 push registers
	 * the account like an acct record does (the same player_accounts row).
	 */
	public synchronized void v1Push(String user, TradeRecord t)
	{
		UserData d = data(user);
		d.accounts.add(t.getAccount());
		owners.putIfAbsent(t.getAccount(), user);
		d.trades.put(t.getId(), t);
		store(d, "t:" + t.getId(), t);
	}

	/** Every live (not voided) transaction of the user, by id. */
	public synchronized Map<String, TransactionRecord> activeTransactions(String user)
	{
		UserData d = data(user);
		Map<String, TransactionRecord> out = new TreeMap<>();
		d.txns.forEach((id, x) -> {
			if (!d.voided.contains(id))
			{
				out.put(id, x);
			}
		});
		return out;
	}

	// ------------------------------------------------------------------ state

	private static final class Stored
	{
		LedgerRecord record;
		/** What the site stores and returns: the pushed JSON, unknown keys (the journal's @a, @i) included. */
		com.google.gson.JsonObject json;
		long rev;
	}

	private static final class Lease
	{
		String device;
		long expiresAt;
		long acquiredRev;
		long epoch;
	}

	private static final class UserData
	{
		long rev;
		final Set<String> accounts = new HashSet<>();
		/** key (kind:id) → latest record and its rev. */
		final Map<String, Stored> records = new LinkedHashMap<>();
		final Map<String, TradeRecord> trades = new HashMap<>();
		final Map<String, FillRecord> fills = new HashMap<>();
		final Map<String, TransactionRecord> txns = new HashMap<>();
		/** Transactions by the refs of their legs (allocation checks only those: a large history is 70k transactions). */
		final Map<String, List<TransactionRecord>> byRef = new HashMap<>();
		final Set<String> voided = new HashSet<>();
		final Map<String, Lease> leases = new HashMap<>();
	}

	private UserData data(String user)
	{
		return users.computeIfAbsent(user, u -> new UserData());
	}

	private void store(UserData d, String key, LedgerRecord r)
	{
		store(d, key, r, RecordCodec.toJson(r));
	}

	private void store(UserData d, String key, LedgerRecord r, com.google.gson.JsonObject json)
	{
		Stored s = d.records.computeIfAbsent(key, k -> new Stored());
		s.record = r;
		s.json = json;
		s.rev = ++d.rev;
	}

	/** The JSON of the record being applied (push), stored with it. */
	private com.google.gson.JsonObject pushing;

	// ------------------------------------------------------------------ lease

	private synchronized SyncWire.Lease lease(String user, String account, String device, boolean release)
		throws SyncException
	{
		UserData d = data(user);
		if (owners.containsKey(account) && !user.equals(owners.get(account)))
		{
			throw new SyncException(409, "ACCOUNT_OWNED_BY_OTHER_USER", "Another user synced this account");
		}
		if (!d.accounts.contains(account))
		{
			throw new SyncException(404, "ACCOUNT_NOT_REGISTERED", "Push the account's acct record first");
		}
		long now = clock.getAsLong();
		Lease l = d.leases.computeIfAbsent(account, a -> new Lease());
		boolean mine = device.equals(l.device);
		boolean free = l.device == null || l.expiresAt <= now;
		SyncWire.Lease.LeaseBuilder out = SyncWire.Lease.builder().accountId(account);
		if (release)
		{
			if (mine)
			{
				l.expiresAt = 0;
			}
			return out.held(false).epoch(l.epoch).acquiredRev(l.acquiredRev).build();
		}
		if (!mine && !free)
		{
			return out.held(false).heldByOther(true).epoch(l.epoch).expiresAt(l.expiresAt).acquiredRev(l.acquiredRev).build();
		}
		if (!mine)
		{
			l.device = device;
			l.epoch++;
			l.acquiredRev = d.rev;
		}
		l.expiresAt = now + TTL_MS;
		return out.held(true).epoch(l.epoch).expiresAt(l.expiresAt).acquiredRev(l.acquiredRev).build();
	}

	private String leaseProblem(UserData d, String account, String device, long since)
	{
		Lease l = d.leases.get(account);
		if (l == null || !device.equals(l.device))
		{
			return SyncResult.LEASE_NOT_HELD;
		}
		return since < l.acquiredRev ? SyncResult.PULL_REQUIRED : null;
	}

	// ------------------------------------------------------------------ push

	private static final List<String> ORDER = Arrays.asList(
		Kinds.ACCOUNT, Kinds.GROUP, Kinds.POLICY, Kinds.TRADE, Kinds.FILL, Kinds.MOVEMENT, Kinds.VOID,
		Kinds.TRANSACTION, Kinds.DECISION, Kinds.SUGGESTION);

	private synchronized SyncWire.PushResponse push(String user, String device, long since, List<SyncLedger.Outgoing> in)
	{
		UserData d = data(user);
		SyncResult[] results = new SyncResult[in.size()];
		List<String> sideVoids = new ArrayList<>();
		// the wire round trip: what the site would decode
		List<LedgerRecord> recs = new ArrayList<>();
		List<com.google.gson.JsonObject> jsons = new ArrayList<>();
		for (SyncLedger.Outgoing o : in)
		{
			com.google.gson.JsonObject j = HttpSyncTransport.encode(o);
			jsons.add(j);
			recs.add(HttpSyncTransport.decode(j).getRecord());
		}
		for (String kind : ORDER)
		{
			for (int i = 0; i < recs.size(); i++)
			{
				LedgerRecord r = recs.get(i);
				if (r.kind().equals(kind))
				{
					pushing = jsons.get(i);
					String ac = accountOf(r);
					if (ac != null && owners.containsKey(ac) && !user.equals(owners.get(ac)))
					{
						results[i] = SyncResult.rejected(r.kind(), SyncWire.idOf(r), "ACCOUNT_OWNED_BY_OTHER_USER", null);
					}
					else
					{
						if (r instanceof AccountRecord)
						{
							owners.put(ac, user);
						}
						results[i] = apply(d, device, since, r, sideVoids);
					}
					pushing = null;
				}
			}
		}
		for (int i = 0; i < results.length; i++)
		{
			if (results[i] == null)
			{
				results[i] = SyncResult.rejected(recs.get(i).kind(), SyncWire.idOf(recs.get(i)), "INVALID unsupported", null);
			}
		}
		for (Lease x : d.leases.values())
		{
			if (device.equals(x.device))
			{
				x.expiresAt = Math.max(x.expiresAt, clock.getAsLong() + TTL_MS);
			}
		}
		return SyncWire.PushResponse.builder().results(Arrays.asList(results)).build();
	}

	private static String accountOf(LedgerRecord r)
	{
		if (r instanceof AccountRecord)
		{
			return ((AccountRecord) r).getId();
		}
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
		return null;
	}

	private SyncResult apply(UserData d, String device, long since, LedgerRecord r, List<String> sideVoids)
	{
		if (r instanceof AccountRecord)
		{
			// newest (mt) wins, but a freeze cutover is sticky (the site's push.ts upsertBodies)
			AccountRecord a = (AccountRecord) r;
			d.accounts.add(a.getId());
			Stored prev = d.records.get("acct:" + a.getId());
			if (prev != null)
			{
				AccountRecord old = (AccountRecord) prev.record;
				if (old.equals(a))
				{
					return new SyncResult("acct", a.getId(), SyncResult.UNCHANGED, null, null, Collections.emptyList());
				}
				long mtNew = a.getModifiedAt() == null ? 0 : a.getModifiedAt(), mtOld = old.getModifiedAt() == null ? 0 : old.getModifiedAt();
				if (mtNew <= mtOld)
				{
					if (old.getFrozenBefore() != null || a.getFrozenBefore() == null)
					{
						return new SyncResult("acct", a.getId(), SyncResult.MERGED, null, null, Collections.emptyList());
					}
					AccountRecord kept = old.toBuilder().frozenBefore(a.getFrozenBefore()).build();
					com.google.gson.JsonObject j = prev.json.deepCopy();
					j.addProperty("fz", a.getFrozenBefore());
					store(d, "acct:" + a.getId(), kept, j);
					return new SyncResult("acct", a.getId(), SyncResult.MERGED, d.rev, null, Collections.emptyList());
				}
				if (a.getFrozenBefore() == null && old.getFrozenBefore() != null)
				{
					com.google.gson.JsonObject j = pushing.deepCopy();
					j.addProperty("fz", old.getFrozenBefore());
					store(d, "acct:" + a.getId(), a.toBuilder().frozenBefore(old.getFrozenBefore()).build(), j);
					return new SyncResult("acct", a.getId(), SyncResult.MERGED, d.rev, null, Collections.emptyList());
				}
			}
			store(d, "acct:" + a.getId(), a, pushing);
			return SyncResult.ok(r.kind(), a.getId(), d.rev);
		}
		if (r instanceof TradeRecord)
		{
			TradeRecord t = (TradeRecord) r;
			if (!d.accounts.contains(t.getAccount()))
			{
				return SyncResult.rejected("t", t.getId(), "ACCOUNT_NOT_REGISTERED", null);
			}
			TradeRecord old = d.trades.get(t.getId());
			if (old != null && (old.getFilledQty() > t.getFilledQty() || old.equals(t)))
			{
				return new SyncResult("t", t.getId(), old.equals(t) ? SyncResult.UNCHANGED : SyncResult.MERGED, null, null,
					Collections.emptyList());
			}
			d.trades.put(t.getId(), t);
			store(d, "t:" + t.getId(), t, pushing);
			return SyncResult.ok("t", t.getId(), d.rev);
		}
		if (r instanceof FillRecord)
		{
			FillRecord f = (FillRecord) r;
			String id = f.getTradeId() + ":" + f.getSeq();
			if (!d.trades.containsKey(f.getTradeId()))
			{
				return SyncResult.rejected("f", id, "FILL_WITHOUT_TRADE", null);
			}
			FillRecord old = d.fills.get(f.ref());
			if (old != null)
			{
				return old.equals(f) ? new SyncResult("f", id, SyncResult.UNCHANGED, null, null, Collections.emptyList())
					: SyncResult.rejected("f", id, "FILLS_INCONSISTENT", null);
			}
			d.fills.put(f.ref(), f);
			store(d, "f:" + f.ref(), f, pushing);
			return SyncResult.ok("f", id, d.rev);
		}
		if (r instanceof VoidRecord)
		{
			VoidRecord v = (VoidRecord) r;
			TransactionRecord x = d.txns.get(v.getTransactionId());
			if (x == null)
			{
				return SyncResult.rejected("xv", v.getTransactionId(), "UNKNOWN_TRANSACTION", null);
			}
			if (d.voided.contains(x.getId()))
			{
				return new SyncResult("xv", x.getId(), SyncResult.UNCHANGED, null, null, Collections.emptyList());
			}
			if (x.getMethod() == Method.V2 && !USER_VOIDS.contains(v.getReason()))
			{
				String problem = leaseProblem(d, x.getAccount(), device, since);
				if (problem != null)
				{
					return SyncResult.rejected("xv", x.getId(), problem, null);
				}
			}
			d.voided.add(x.getId());
			store(d, "xv:" + x.getId(), v, pushing);
			return SyncResult.ok("xv", x.getId(), d.rev);
		}
		if (r instanceof TransactionRecord)
		{
			return applyTransaction(d, device, since, (TransactionRecord) r, sideVoids);
		}
		store(d, r.kind() + ":" + RecordCodec.encode(r), r, pushing);
		return SyncResult.ok(r.kind(), SyncWire.idOf(r), d.rev);
	}

	private SyncResult applyTransaction(UserData d, String device, long since, TransactionRecord x, List<String> sideVoids)
	{
		String id = x.getId();
		TransactionRecord old = d.txns.get(id);
		if (old != null)
		{
			return old.equals(x) ? new SyncResult("x", id, SyncResult.UNCHANGED, null, null, Collections.emptyList())
				: SyncResult.rejected("x", id, "IMMUTABLE", null);
		}
		if (x.getMethod() == Method.V2)
		{
			String problem = leaseProblem(d, x.getAccount(), device, since);
			if (problem != null)
			{
				return SyncResult.rejected("x", id, problem, null);
			}
		}
		if (x.getMethod() != Method.V2 || x.getType() != com.flippingutilities.v2.model.TxKind.FLIP)
		{
			// legacy results are stored with flags, other kinds are checked by the real site only
			return allocate(d, x, sideVoids);
		}
		// numbers of a flip: shares of the fills, tax per fill (records.md §5, §9)
		long cost = 0;
		long proceeds = 0;
		long tax = 0;
		for (Leg l : x.getInputs())
		{
			FillRecord f = d.fills.get(l.getRef());
			if (f == null)
			{
				return SyncResult.rejected("x", id, "UNKNOWN_REF " + l.getRef(), null);
			}
			cost += Shares.of(f.getSpent(), f.getQty(), l);
		}
		long lastOut = 0;
		for (Leg l : x.getOutputs())
		{
			FillRecord f = d.fills.get(l.getRef());
			if (f == null)
			{
				return SyncResult.rejected("x", id, "UNKNOWN_REF " + l.getRef(), null);
			}
			proceeds += Shares.of(f.getSpent(), f.getQty(), l);
			tax += Shares.of(f.tax(), f.getQty(), l);
			lastOut = Math.max(lastOut, f.orderTime());
		}
		if (x.getTax() != tax)
		{
			return SyncResult.rejected("x", id, "TAX_MISMATCH expected " + tax, null);
		}
		if (x.getCost() == null || x.getCost() != cost)
		{
			return SyncResult.rejected("x", id, "COST_MISMATCH expected " + cost, null);
		}
		if (x.getProceeds() == null || x.getProceeds() != proceeds)
		{
			return SyncResult.rejected("x", id, "PROCEEDS_MISMATCH expected " + proceeds, null);
		}
		if (x.getMethod() == Method.V2 && x.getClosedAt() != lastOut)
		{
			return SyncResult.rejected("x", id, "CLOSED_AT_MISMATCH expected " + lastOut, null);
		}
		return allocate(d, x, sideVoids);
	}

	private SyncResult allocate(UserData d, TransactionRecord x, List<String> sideVoids)
	{
		String id = x.getId();
		List<String> conflicts = new ArrayList<>();
		List<String> displaced = new ArrayList<>();
		List<Leg> legs = new ArrayList<>(x.getInputs());
		legs.addAll(x.getOutputs());
		Map<String, TransactionRecord> candidates = new java.util.LinkedHashMap<>();
		for (Leg l : legs)
		{
			for (TransactionRecord t : d.byRef.getOrDefault(l.getRef(), java.util.Collections.emptyList()))
			{
				candidates.putIfAbsent(t.getId(), t);
			}
		}
		for (TransactionRecord other : candidates.values())
		{
			if (d.voided.contains(other.getId()))
			{
				continue;
			}
			List<Leg> theirs = new ArrayList<>(other.getInputs());
			theirs.addAll(other.getOutputs());
			boolean overlap = false;
			for (Leg a : legs)
			{
				for (Leg b : theirs)
				{
					overlap |= a.overlaps(b);
				}
			}
			if (overlap)
			{
				if (x.getMethod() == Method.USER && other.getMethod() != Method.USER)
				{
					displaced.add(other.getId());
				}
				else
				{
					conflicts.add(other.getId());
				}
			}
		}
		if (!conflicts.isEmpty())
		{
			return SyncResult.rejected("x", id, SyncResult.OVER_ALLOCATED, conflicts);
		}
		for (String v : displaced)
		{
			d.voided.add(v);
			store(d, "xv:" + v, VoidRecord.builder().transactionId(v).at(clock.getAsLong()).reason("sync").by(id).build());
			sideVoids.add(v);
		}
		d.txns.put(id, x);
		for (List<Leg> side : java.util.Arrays.asList(x.getInputs(), x.getOutputs()))
		{
			for (Leg l : side)
			{
				d.byRef.computeIfAbsent(l.getRef(), k -> new ArrayList<>()).add(x);
			}
		}
		store(d, "x:" + id, x, pushing);
		return SyncResult.ok("x", id, d.rev);
	}

	// ------------------------------------------------------------------ pull

	private synchronized SyncWire.PullPage pull(String user, long since, int limit)
	{
		UserData d = data(user);
		List<Stored> page = new ArrayList<>();
		for (Stored s : d.records.values())
		{
			if (s.rev > since)
			{
				page.add(s);
			}
		}
		page.sort((a, b) -> Long.compare(a.rev, b.rev));
		boolean more = page.size() > limit;
		List<Stored> slice = more ? page.subList(0, limit) : page;
		List<SyncWire.Remote> out = new ArrayList<>();
		for (Stored s : slice)
		{
			out.add(HttpSyncTransport.decode(s.json.deepCopy()));
		}
		long cursor = slice.isEmpty() ? since : slice.get(slice.size() - 1).rev;
		return SyncWire.PullPage.builder().records(out).cursor(cursor).hasMore(more).build();
	}

	/** Wraps a transport so tests can cut the network. */
	static final class Switchable implements SyncTransport
	{
		private final SyncTransport inner;
		volatile boolean offline;

		Switchable(SyncTransport inner)
		{
			this.inner = inner;
		}

		private void check() throws IOException
		{
			if (offline)
			{
				throw new IOException("network down (test)");
			}
		}

		@Override
		public SyncWire.Hello hello(Long since) throws IOException, SyncException
		{
			check();
			return inner.hello(since);
		}

		@Override
		public SyncWire.Lease lease(String game, String accountId, String deviceId, boolean release, boolean playing)
			throws IOException, SyncException
		{
			check();
			return inner.lease(game, accountId, deviceId, release, playing);
		}

		@Override
		public SyncWire.PushResponse push(String game, String deviceId, long since, List<SyncLedger.Outgoing> records)
			throws IOException, SyncException
		{
			check();
			return inner.push(game, deviceId, since, records);
		}

		@Override
		public SyncWire.PullPage pull(String game, long since, int limit) throws IOException, SyncException
		{
			check();
			return inner.pull(game, since, limit);
		}
	}
}
