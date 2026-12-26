package com.flippingutilities.v2.sync;

import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Kinds;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.RecordCodec;
import com.flippingutilities.v2.model.Shares;
import com.flippingutilities.v2.model.SuggestionRecord;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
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
 * {@code src/server/ledger/}): one rev sequence, create-only fills and transactions (the same record again only when every key
 * is the same, {@code @a} included), a trade's fills never over what its trade line has, trades merged field by field, choices
 * and movements last writer wins under their id, sticky voids, the writer lease
 * with epoch and pull-before-match, allocation (user displaces automatic, otherwise {@code OVER_ALLOCATED}) and the
 * cost/proceeds/tax recomputation of flips. An account that only synced with 1.x ({@link #v1Account}) has results the site made
 * itself, on fills it made up. Not modelled: the site's checks of other kinds of transaction (but the lots a recipe makes, and
 * {@link #schema}), its rate limit (120 requests, then 2 a second) and request deadline. One instance is one site;
 * {@link #transport} gives a user's view.
 */
public final class FakeSyncServer
{
	/** The site's paces (its lease.ts): while the account is used, and for a client that says nothing changed for a while. */
	public static final long TTL_MS = 180_000;
	public static final long RENEW_MS = 120_000;
	public static final long IDLE_TTL_MS = 300_000;
	public static final long IDLE_RENEW_MS = 240_000;
	private static final Set<String> USER_VOIDS = new HashSet<>(Arrays.asList("decision", "revert", "delete", "cascade"));

	private final LongSupplier clock;
	private final Map<String, UserData> users = new HashMap<>();
	/** Account ids are global on the site: the user who registered each. */
	private final Map<String, String> owners = new HashMap<>();
	/** A site from before {@code seen}: no revs in its answers, a lease of 120 s renewed every 30 s. */
	public volatile boolean old;
	/** The record format it reads: 1 cuts the other products out of a recipe, and refuses the results of one. */
	public volatile int schema = 2;
	/** The format its hello says instead, 0: {@link #schema} (a deploy: the hello and a push can reach different versions). */
	public volatile int saysSchema;
	/** It refuses every plugin that doesn't speak this protocol (426), 0: none. */
	public volatile int needsProtocol;
	/** The interval its lease answers ask for instead of {@link #RENEW_MS}, 0: none. */
	public volatile long renewMs;
	/** The length of its leases instead of {@link #TTL_MS}, 0: none. */
	public volatile long ttlMs;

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
					return SyncWire.Hello.builder().protocol(2).schema(saysSchema != 0 ? saysSchema : schema).taxVersion(1).minClient("2.0.0")
						.maxPushRecords(10_000).maxPull(10_000).leaseTtlMs(old ? 120_000 : TTL_MS)
						.leaseRenewMs(old ? 30_000 : RENEW_MS).seen(!old)
						.cursor(rev).resync(since != null && since > rev).build();
				}
			}

			@Override
			public SyncWire.Lease lease(String game, String accountId, String deviceId, boolean release, boolean playing, boolean idle) throws SyncException
			{
				refuseOld();
				return FakeSyncServer.this.lease(user, accountId, deviceId, release, idle && !old);
			}

			@Override
			public SyncWire.PushResponse push(String game, String deviceId, long since, Long seen, List<SyncLedger.Outgoing> records) throws SyncException
			{
				refuseOld();
				return FakeSyncServer.this.push(user, deviceId, since, old ? null : seen, records);
			}

			@Override
			public SyncWire.PullPage pull(String game, long since, int limit) throws SyncException
			{
				refuseOld();
				return FakeSyncServer.this.pull(user, since, limit);
			}
		};
	}

	/**
	 * A trade as sync v1 stores it (a 1.x build of the 2.0 betas, the site's trade editor): a row of the trades table the
	 * v2 pull reads (prices.osrs.cloud reads.ts pullPage), with the user's next rev, under its own id, and no fill: the
	 * site makes legacy fills only for accounts no 2.0 client ever leased (its site pass, site.ts). The v1 push registers
	 * the account like an acct record does (the same player_accounts row). A trade it knows is merged as one of a v2 push is.
	 */
	public synchronized void v1Push(String user, TradeRecord t)
	{
		UserData d = data(user);
		d.accounts.add(t.getAccount());
		owners.putIfAbsent(t.getAccount(), user);
		if (d.trades.containsKey(t.getId()))
		{
			List<String> voids = new ArrayList<>();
			pushing = RecordCodec.toJson(t);
			applyTrade(d, t, voids);
			pushing = null;
			settle(d, voids);
			return;
		}
		d.trades.put(t.getId(), t);
		store(d, "t:" + t.getId(), t);
	}

	/** The account is another user's from now on (it was deleted there, and that user synced it). What this one sent stays. */
	public synchronized void give(String account, String user)
	{
		owners.put(account, user);
	}

	/** Its database went back to a backup from before the user's first push. */
	public synchronized void forget(String user)
	{
		users.remove(user);
	}

	/** The account was deleted from its database: no word of it is left, and the user's rev goes on. */
	public synchronized void delete(String user, String account)
	{
		UserData d = data(user);
		d.accounts.remove(account);
		owners.remove(account);
		d.leases.remove(account);
		d.records.values().removeIf(s -> account.equals(accountOf(s.record)));
		d.trades.values().removeIf(t -> account.equals(t.getAccount()));
		d.fills.values().removeIf(f -> account.equals(f.getAccount()));
		d.fillsOf.values().removeIf(l -> l.stream().anyMatch(f -> account.equals(f.getAccount())));
		d.txns.values().removeIf(x -> account.equals(x.getAccount()));
		d.byRef.values().removeIf(l -> l.stream().anyMatch(x -> account.equals(x.getAccount())));
	}

	/** Another of the user's games wrote: one rev sequence for all of them. */
	public synchronized void bumpRev(String user)
	{
		data(user).rev++;
	}

	/**
	 * An account as the 1.x plugin synced it: its offers, without the marks 1.x had no word for, and what the site makes of them before
	 * the next read (site.ts): one fill for each, and FIFO results on those. They name no items ({@code @i}).
	 */
	public synchronized void v1Account(String user, String account, List<TradeRecord> trades)
	{
		UserData d = data(user);
		d.accounts.add(account);
		owners.put(account, user);
		List<FillRecord> fills = new ArrayList<>();
		for (TradeRecord t : trades)
		{
			TradeRecord bare = TradeRecord.builder().id(t.getId()).account(account).itemId(t.getItemId()).buy(t.isBuy())
				.totalQty(t.getTotalQty()).filledQty(t.getFilledQty()).spent(t.getSpent()).state(t.getState()).createdAt(t.getCreatedAt())
				.updatedAt(t.getUpdatedAt()).source("plugin").build();
			d.trades.put(t.getId(), bare);
			store(d, "t:" + t.getId(), bare);
			if (t.getFilledQty() > 0)
			{
				FillRecord f = FillRecord.builder().tradeId(t.getId()).seq(0).account(account).itemId(t.getItemId()).buy(t.isBuy())
					.qty(t.getFilledQty()).spent(t.getSpent()).atMin(t.getCreatedAt()).atMax(Math.max(t.getCreatedAt(), t.getUpdatedAt()))
					.quality(com.flippingutilities.v2.model.Quality.LEGACY).build();
				fills.add(f);
				d.madeUp.add(f.ref());
				d.fillsOf.computeIfAbsent(f.getTradeId(), k -> new ArrayList<>()).add(f);
				d.fills.put(f.ref(), f);
				store(d, "f:" + f.ref(), f);
			}
		}
		fills.sort(java.util.Comparator.comparingLong(FillRecord::orderTime));
		Map<Integer, java.util.ArrayDeque<long[]>> lots = new HashMap<>();
		for (int i = 0; i < fills.size(); i++)
		{
			FillRecord f = fills.get(i);
			java.util.ArrayDeque<long[]> open = lots.computeIfAbsent(f.getItemId(), k -> new java.util.ArrayDeque<>());
			if (f.isBuy())
			{
				open.add(new long[]{i, 0});
				continue;
			}
			List<Leg> in = new ArrayList<>();
			long at = 0, cost = 0, opened = 0;
			while (at < f.getQty() && !open.isEmpty())
			{
				long[] lot = open.peek();
				FillRecord b = fills.get((int) lot[0]);
				long n = Math.min(f.getQty() - at, b.getQty() - lot[1]);
				Leg l = Leg.of(b.ref(), lot[1], lot[1] + n);
				in.add(l);
				cost += Shares.of(b.getSpent(), b.getQty(), l);
				opened = opened == 0 ? b.orderTime() : opened;
				at += n;
				lot[1] += n;
				if (lot[1] == b.getQty())
				{
					open.poll();
				}
			}
			if (at == 0)
			{
				continue;
			}
			Leg out = Leg.of(f.ref(), 0, at);
			long proceeds = Shares.of(f.getSpent(), f.getQty(), out), tax = Shares.of(f.tax(), f.getQty(), out);
			TransactionRecord x = TransactionRecord.builder().id(java.util.UUID.randomUUID().toString()).account(account)
				.type(com.flippingutilities.v2.model.TxKind.FLIP).method(Method.V2).inputs(in).output(out).cost(cost).proceeds(proceeds)
				.tax(tax).profit(proceeds - tax - cost).openedAt(opened).closedAt(f.orderTime()).provenance("site")
				.createdAt(clock.getAsLong()).build();
			pushing = RecordCodec.toJson(x);
			SyncResult made = allocate(d, x, new ArrayList<>());
			pushing = null;
			if (!made.isAccepted())
			{
				throw new AssertionError(made);
			}
		}
	}

	/** A mark of a trade as an older plugin left it: gone, as if nobody had ever set it. */
	public synchronized void unmark(String user, String tradeId)
	{
		UserData d = data(user);
		TradeRecord bare = d.trades.get(tradeId).toBuilder().excluded(false).deleted(false).note(null).pool(null).modifiedAt(null).build();
		d.trades.put(tradeId, bare);
		store(d, "t:" + tradeId, bare);
	}

	/** So many of the next results are refused, as if others held their units. */
	public volatile int refuseResults;

	/** The site voids about one in {@code n} of the account's results, as it did when it replaced the fills they were on. */
	public synchronized List<VoidRecord> voidSome(String user, String account, java.util.Random rnd, int n)
	{
		UserData d = data(user);
		List<VoidRecord> out = new ArrayList<>();
		for (TransactionRecord x : new ArrayList<>(d.txns.values()))
		{
			if (!d.voided.contains(x.getId()) && account.equals(x.getAccount()) && x.getMethod() == Method.V2 && rnd.nextInt(n) == 0)
			{
				VoidRecord v = VoidRecord.builder().transactionId(x.getId()).at(clock.getAsLong()).reason("sync").build();
				end(d, x.getId(), v, null, new ArrayList<>());
				out.add(v);
			}
		}
		return out;
	}

	private void refuseOld() throws SyncException
	{
		if (needsProtocol != 0 && !SyncWire.PROTOCOLS.contains(needsProtocol))
		{
			throw new SyncException(426, "CLIENT_TOO_OLD", "Update the plugin");
		}
	}

	private static boolean products(com.flippingutilities.v2.model.RecipeNode n)
	{
		return n != null && (!n.getCoProducts().isEmpty() || n.getChildren().stream().anyMatch(FakeSyncServer::products));
	}

	/** A recipe tree as format 1 has it. */
	private static void cut(com.google.gson.JsonObject node)
	{
		node.remove("co");
		node.remove("w");
		if (node.has("c"))
		{
			node.getAsJsonArray("c").forEach(c -> cut(c.getAsJsonObject()));
		}
	}

	private static com.google.gson.JsonObject cutCopy(com.google.gson.JsonObject d)
	{
		com.google.gson.JsonObject out = d.deepCopy();
		if (out.has("tree"))
		{
			cut(out.getAsJsonObject("tree"));
		}
		return out;
	}

	/** The lots a recipe makes, and those a result uses, are movements the plugin sent. */
	private String lotProblem(UserData d, TransactionRecord x)
	{
		if (schema < 2 && products(x.getTree()))
		{
			return "INVALID tree root qty must equal the units output or kept";
		}
		for (Leg l : x.getMakes())
		{
			if (!hasLot(d, l))
			{
				return "NOT_A_CRAFT_LOT " + l.getRef();
			}
		}
		for (List<Leg> legs : Arrays.asList(x.getInputs(), x.getOutputs()))
		{
			for (Leg l : legs)
			{
				if (l.getRef().startsWith("m:") && !hasLot(d, l))
				{
					return "UNKNOWN_REF " + l.getRef();
				}
			}
		}
		return null;
	}

	private static boolean hasLot(UserData d, Leg l)
	{
		Stored m = d.records.get(l.getRef());
		return m != null && !((MovementRecord) m.record).isDeleted();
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
		/** When it was written here: its edit counts as at most an hour later, also once the clock has passed that. */
		long at;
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
		final Map<String, List<FillRecord>> fillsOf = new HashMap<>();
		final Map<String, TransactionRecord> txns = new HashMap<>();
		/** Transactions by the refs of their legs (allocation checks only those: a large history is 70k transactions). */
		final Map<String, List<TransactionRecord>> byRef = new HashMap<>();
		final Set<String> voided = new HashSet<>();
		/** Refs of the fills the site made up. */
		final Set<String> madeUp = new HashSet<>();
		/** Craft lots that changed or lost their recipe in this push: what uses them is checked at its end. */
		final Set<String> doubtful = new HashSet<>();
		/** Craft lots of this push that were made without another PC's records: their recipes wait too. */
		final Set<String> behind = new HashSet<>();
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
		s.at = clock.getAsLong();
	}

	/** The JSON of the record being applied (push), stored with it. */
	private com.google.gson.JsonObject pushing;

	// ------------------------------------------------------------------ lease

	private synchronized SyncWire.Lease lease(String user, String account, String device, boolean release, boolean idle)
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
		long ttl = old ? 120_000 : ttlMs > 0 ? ttlMs : idle ? IDLE_TTL_MS : TTL_MS;
		SyncWire.Lease.LeaseBuilder out = SyncWire.Lease.builder().accountId(account).ttlMs(ttl);
		if (!old)
		{
			out.rev(d.rev).renewMs(renewMs > 0 ? renewMs : idle ? IDLE_RENEW_MS : RENEW_MS)
				.expiresInMs(release ? 0 : mine || free ? ttl : l.expiresAt - now);
		}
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
		l.expiresAt = now + ttl;
		return out.held(true).epoch(l.epoch).expiresAt(l.expiresAt).acquiredRev(l.acquiredRev).build();
	}

	private String leaseProblem(UserData d, String account, String device, long since)
	{
		boolean stale = pushSeen != null && pushSeen != pushBase;
		Lease l = d.leases.get(account);
		if (l == null || !device.equals(l.device))
		{
			return SyncResult.LEASE_NOT_HELD;
		}
		return stale || since < l.acquiredRev ? SyncResult.PULL_REQUIRED : null;
	}

	// ------------------------------------------------------------------ push

	private static final List<String> ORDER = Arrays.asList(
		Kinds.ACCOUNT, Kinds.GROUP, Kinds.POLICY, Kinds.TRADE, Kinds.FILL, Kinds.MOVEMENT, Kinds.VOID,
		Kinds.TRANSACTION, Kinds.DECISION, Kinds.SUGGESTION);

	/** Of the push being applied: what the client had seen, and the rev before it. */
	private Long pushSeen;
	private long pushBase;

	private synchronized SyncWire.PushResponse push(String user, String device, long since, Long seen, List<SyncLedger.Outgoing> in)
	{
		UserData d = data(user);
		pushSeen = seen;
		pushBase = d.rev;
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
		settle(d, sideVoids);
		d.behind.clear();
		for (int i = 0; i < results.length; i++)
		{
			if (results[i] == null)
			{
				results[i] = SyncResult.rejected(recs.get(i).kind(), SyncWire.idOf(recs.get(i)), "INVALID unsupported", null);
			}
		}
		for (Lease x : d.leases.values())
		{
			if (device.equals(x.device) && x.expiresAt > clock.getAsLong())
			{
				x.expiresAt = Math.max(x.expiresAt, clock.getAsLong() + (old ? 120_000 : TTL_MS));
			}
		}
		SyncWire.PushResponse.PushResponseBuilder out = SyncWire.PushResponse.builder().results(Arrays.asList(results))
			.sideVoids(sideVoids.size());
		return old ? out.build() : out.base(pushBase).cursor(d.rev).build();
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
		return r instanceof MovementRecord ? ((MovementRecord) r).getAccount()
			: r instanceof DecisionRecord ? ((DecisionRecord) r).getAccount()
			: r instanceof PolicyRecord ? ((PolicyRecord) r).getAccount() : null;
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
		String ac = accountOf(r);
		if (ac != null && !d.accounts.contains(ac))
		{
			return SyncResult.rejected(r.kind(), SyncWire.idOf(r), "ACCOUNT_NOT_REGISTERED", null);
		}
		if (r instanceof TradeRecord)
		{
			return applyTrade(d, (TradeRecord) r, sideVoids);
		}
		if (r instanceof FillRecord)
		{
			FillRecord f = (FillRecord) r;
			String id = f.getTradeId() + ":" + f.getSeq();
			if (!d.trades.containsKey(f.getTradeId()))
			{
				return SyncResult.rejected("f", id, "FILL_WITHOUT_TRADE", null);
			}
			TradeRecord t = d.trades.get(f.getTradeId());
			if (t.getItemId() != f.getItemId() || t.isBuy() != f.isBuy() || !java.util.Objects.equals(t.getAccount(), f.getAccount()))
			{
				return SyncResult.rejected("f", id, "FILL_TRADE_MISMATCH", null);
			}
			if (d.fillsOf.getOrDefault(f.getTradeId(), Collections.emptyList()).stream().anyMatch(o -> d.madeUp.contains(o.ref())))
			{
				// the real fills replace the one the site made up, and void whatever used it: the plugin's results too
				Set<String> refs = new HashSet<>();
				for (FillRecord o : d.fillsOf.remove(f.getTradeId()))
				{
					refs.add(o.ref());
					d.madeUp.remove(o.ref());
					d.fills.remove(o.ref());
					d.records.remove("f:" + o.ref());
				}
				voidUsersOf(d, refs, "sync", sideVoids);
			}
			FillRecord prev = d.fills.get(f.ref());
			if (prev != null)
			{
				com.google.gson.JsonObject was = d.records.get("f:" + f.ref()).json;
				if (pushing.equals(was))
				{
					return new SyncResult("f", id, SyncResult.UNCHANGED, null, null, Collections.emptyList());
				}
				if (corrects(pushing, was))
				{
					return new SyncResult("f", id, SyncResult.MERGED, null, null, Collections.emptyList()); // the estimate again
				}
				if (!corrects(was, pushing))
				{
					return SyncResult.rejected("f", id, "FILLS_INCONSISTENT", null);
				}
			}
			long qty = f.getQty(), spent = f.getSpent();
			for (FillRecord o : d.fillsOf.getOrDefault(f.getTradeId(), Collections.emptyList()))
			{
				qty += o == prev ? 0 : o.getQty();
				spent += o == prev ? 0 : o.getSpent();
			}
			if (qty > t.getFilledQty() || spent > t.getSpent() + t.getFilledQty())
			{
				return SyncResult.rejected("f", id, "FILLS_EXCEED_TRADE", null);
			}
			if (prev != null)
			{
				// the results it makes wrong are voided at the end of the push
				d.fillsOf.get(f.getTradeId()).remove(prev);
				d.doubtful.add(f.ref());
				corrected++;
			}
			d.fillsOf.computeIfAbsent(f.getTradeId(), k -> new ArrayList<>()).add(f);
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
			if (x.getMakes().stream().anyMatch(l -> d.behind.contains(l.getRef())))
			{
				return SyncResult.rejected("xv", x.getId(), SyncResult.PULL_REQUIRED, null); // goes with its lots
			}
			end(d, x.getId(), v, pushing, sideVoids);
			return SyncResult.ok("xv", x.getId(), d.rev);
		}
		if (r instanceof TransactionRecord)
		{
			return applyTransaction(d, device, since, (TransactionRecord) r, sideVoids);
		}
		String id = SyncWire.idOf(r);
		if (r instanceof SuggestionRecord)
		{
			return new SyncResult(r.kind(), id, SyncResult.OK, null, null, Collections.emptyList()); // kept without a rev: never pulled
		}
		// decisions, policies, movements: last writer wins on mt (else a; a movement's mt only), at most an hour ahead of the site's clock
		Stored old = d.records.get(r.kind() + ":" + id);
		if (r instanceof DecisionRecord && schema < 2 && products(((DecisionRecord) r).getTree()))
		{
			pushing = cutCopy(pushing);
			r = HttpSyncTransport.decode(pushing.deepCopy()).getRecord();
		}
		else if (r instanceof DecisionRecord && old != null && !old.json.equals(pushing) && editedAt(old.json) == editedAt(pushing))
		{
			if (cutCopy(old.json).equals(pushing))
			{
				return new SyncResult(r.kind(), id, SyncResult.MERGED, null, null, Collections.emptyList());
			}
			if (cutCopy(pushing).equals(old.json))
			{
				store(d, r.kind() + ":" + id, r, pushing); // the same edit, whole this time
				return SyncResult.ok(r.kind(), id, d.rev);
			}
		}
		if (old != null && old.json.equals(pushing))
		{
			return new SyncResult(r.kind(), id, SyncResult.UNCHANGED, null, null, Collections.emptyList());
		}
		boolean movement = r instanceof MovementRecord;
		boolean lot = movement && engineMade(old) && ((MovementRecord) r).getOrigin() == com.flippingutilities.v2.model.Origin.ENGINE;
		if (lot)
		{
			String problem = leaseProblem(d, ((MovementRecord) r).getAccount(), device, since);
			if (problem != null)
			{
				d.behind.add("m:" + id);
				return SyncResult.rejected(r.kind(), id, problem, null); // not "merged": the lot goes again when this PC writes
			}
		}
		if (old != null && !lot && editedAt(pushing, movement) <= editedAt(old.json, movement))
		{
			return new SyncResult(r.kind(), id, SyncResult.MERGED, null, null, Collections.emptyList());
		}
		com.google.gson.JsonObject was = old == null ? null : old.json;
		store(d, r.kind() + ":" + id, r, pushing);
		if (was != null && movement && MOVEMENT_FACTS.stream().anyMatch(k -> !java.util.Objects.equals(was.get(k), pushing.get(k))))
		{
			if (lot)
			{
				d.doubtful.add("m:" + id);
			}
			else
			{
				voidUsersOf(d, Collections.singleton("m:" + id), "cascade", sideVoids);
			}
		}
		return SyncResult.ok(r.kind(), id, d.rev);
	}

	/** What results were made from: another note or time of edit changes none (push.ts). */
	private static final List<String> MOVEMENT_FACTS = java.util.Arrays.asList("ac", "it", "q", "val", "ty", "a", "pl", "del");

	private long editedAt(com.google.gson.JsonObject o)
	{
		return editedAt(o, false);
	}

	/** The time of the edit as it is, whatever the site's clock says (push.ts mtOf). */
	private static long editedAt(com.google.gson.JsonObject o, boolean mtOnly)
	{
		return o.has("mt") ? o.get("mt").getAsLong() : !mtOnly && o.has("a") ? o.get("a").getAsLong() : 0;
	}

	/** Fills whose estimated price was put right. */
	int corrected;

	/** push.ts isCorrection: the same fill without the mark, and maybe another price. */
	private static boolean corrects(com.google.gson.JsonObject was, com.google.gson.JsonObject now)
	{
		return was.has("est") && !now.has("est") && facts(was).equals(facts(now));
	}

	private static com.google.gson.JsonObject facts(com.google.gson.JsonObject fill)
	{
		com.google.gson.JsonObject o = fill.deepCopy();
		o.remove("est");
		o.remove("sp");
		new ArrayList<>(o.keySet()).stream().filter(k -> k.startsWith("@")).forEach(o::remove);
		return o;
	}

	/** merge.ts mergeTradeRecord: the fuller offer's facts, the later edit's user fields, everything else kept. */
	private SyncResult applyTrade(UserData d, TradeRecord t, List<String> sideVoids)
	{
		Stored prev = d.records.get("t:" + t.getId());
		if (prev == null)
		{
			d.trades.put(t.getId(), t);
			store(d, "t:" + t.getId(), t, pushing);
			return SyncResult.ok("t", t.getId(), d.rev);
		}
		TradeRecord old = (TradeRecord) prev.record;
		if (!java.util.Objects.equals(old.getAccount(), t.getAccount()))
		{
			return SyncResult.rejected("t", t.getId(), "accountId and game of a trade cannot change", null);
		}
		if (old.getItemId() != t.getItemId() || old.isBuy() != t.isBuy())
		{
			return SyncResult.rejected("t", t.getId(), "itemId and isBuy of a game trade cannot change", null);
		}
		com.google.gson.JsonObject a = prev.json, b = pushing, out = a.deepCopy();
		b.entrySet().forEach(e -> out.add(e.getKey(), e.getValue()));
		boolean ended = t.getState() != TradeState.ACTIVE, had = old.getState() != TradeState.ACTIVE;
		boolean facts = t.getFilledQty() != old.getFilledQty() ? t.getFilledQty() > old.getFilledQty()
			: ended != had ? ended : t.getUpdatedAt() > old.getUpdatedAt();
		pick(out, facts ? b : a, facts ? a : b, true, "f", "sp", "st", "u", "q", "p", "tk", "sl");
		com.google.gson.JsonObject priced = facts ? b : a, other = facts ? a : b;
		pick(out, t.getFilledQty() == old.getFilledQty() && priced.has("est") && !other.has("est") ? other : priced, null, false, "sp", "est");
		boolean user = (b.has("mt") ? editedAt(b) : 0) > (a.has("mt") ? editedAt(a) : 0);
		pick(out, user ? b : a, null, false, "n", "x", "del", "pl", "mt");
		pick(out, a, b, true, "src");
		out.addProperty("c", Math.min(old.getCreatedAt(), t.getCreatedAt()));
		if (out.equals(a))
		{
			return new SyncResult("t", t.getId(), out.equals(b) ? SyncResult.UNCHANGED : SyncResult.MERGED, null, null, Collections.emptyList());
		}
		TradeRecord now = (TradeRecord) HttpSyncTransport.decode(out.deepCopy()).getRecord();
		d.trades.put(t.getId(), now);
		store(d, "t:" + t.getId(), now, out);
		boolean usable = !old.isExcluded() && !old.isDeleted();
		if ((usable && (now.isExcluded() || now.isDeleted())) || !java.util.Objects.equals(old.getPool(), now.getPool()))
		{
			Set<String> refs = new HashSet<>();
			d.fillsOf.getOrDefault(t.getId(), Collections.emptyList()).forEach(f -> refs.add(f.ref()));
			voidUsersOf(d, refs, "delete", sideVoids);
		}
		return new SyncResult("t", t.getId(), out.equals(b) ? SyncResult.OK : SyncResult.MERGED, d.records.get("t:" + t.getId()).rev, null,
			Collections.emptyList());
	}

	private static void pick(com.google.gson.JsonObject out, com.google.gson.JsonObject from, com.google.gson.JsonObject other,
		boolean fill, String... keys)
	{
		for (String k : keys)
		{
			com.google.gson.JsonElement v = from.has(k) ? from.get(k) : fill && other.has(k) ? other.get(k) : null;
			if (v == null)
			{
				out.remove(k);
			}
			else
			{
				out.add(k, v);
			}
		}
	}

	/** Voids a result, and leaves the users of the lots it made to the end of the push (voids.ts). */
	private void end(UserData d, String id, VoidRecord v, com.google.gson.JsonObject json, List<String> sideVoids)
	{
		if (!d.voided.add(id))
		{
			return;
		}
		if (json != null)
		{
			store(d, "xv:" + id, v, json);
		}
		else
		{
			store(d, "xv:" + id, v);
			sideVoids.add(id);
		}
		d.txns.get(id).getMakes().forEach(l -> d.doubtful.add(l.getRef()));
	}

	/** Every live result on a doubtful lot is looked at again: it goes when it no longer adds up. */
	private void settle(UserData d, List<String> sideVoids)
	{
		while (!d.doubtful.isEmpty())
		{
			Set<String> look = new HashSet<>(d.doubtful);
			d.doubtful.clear();
			for (String ref : look)
			{
				for (TransactionRecord x : new ArrayList<>(d.byRef.getOrDefault(ref, Collections.emptyList())))
				{
					if (!d.voided.contains(x.getId()) && (lotProblem(d, x) != null || numbersProblem(d, x) != null || !made(d, x)))
					{
						end(d, x.getId(), VoidRecord.builder().transactionId(x.getId()).at(clock.getAsLong()).reason("cascade").build(), null, sideVoids);
					}
				}
			}
		}
	}

	/** Every craft lot it uses has a live recipe that makes it (validate.ts: only those, not the lot a transfer gives). */
	private static boolean made(UserData d, TransactionRecord x)
	{
		return x.getInputs().stream().filter(l -> l.getRef().startsWith("m:")).filter(l -> engineMade(d.records.get(l.getRef())))
			.filter(l -> ((MovementRecord) d.records.get(l.getRef()).record).getType() == com.flippingutilities.v2.model.MovementKind.CRAFT)
			.allMatch(l -> d.txns.values().stream().anyMatch(p -> !d.voided.contains(p.getId())
				&& p.getMakes().stream().anyMatch(m -> m.getRef().equals(l.getRef()))));
	}

	private static boolean engineMade(Stored m)
	{
		return m != null && m.record instanceof MovementRecord && ((MovementRecord) m.record).getOrigin() == com.flippingutilities.v2.model.Origin.ENGINE;
	}

	/** Validate.ts: the trade's own record says that it doesn't count, whatever a choice says. */
	private static boolean unusable(UserData d, FillRecord f)
	{
		TradeRecord t = d.trades.get(f.getTradeId());
		return t != null && (t.isDeleted() || t.isExcluded());
	}

	/** The site voids the results on units that changed or became unusable (voids.ts). */
	private void voidUsersOf(UserData d, Set<String> refs, String why, List<String> sideVoids)
	{
		for (String ref : refs)
		{
			for (TransactionRecord x : new ArrayList<>(d.byRef.getOrDefault(ref, Collections.emptyList())))
			{
				end(d, x.getId(), VoidRecord.builder().transactionId(x.getId()).at(clock.getAsLong()).reason(why).build(), null, sideVoids);
			}
		}
	}

	private SyncResult applyTransaction(UserData d, String device, long since, TransactionRecord x, List<String> sideVoids)
	{
		String id = x.getId();
		TransactionRecord old = d.txns.get(id);
		if (old != null)
		{
			com.google.gson.JsonObject was = d.records.get("x:" + id).json.deepCopy(), now = pushing.deepCopy();
			was.remove("n");
			now.remove("n");
			return was.equals(now) ? new SyncResult("x", id, SyncResult.UNCHANGED, null, null, Collections.emptyList())
				: SyncResult.rejected("x", id, "IMMUTABLE", null);
		}
		if (x.getMethod() == Method.V2)
		{
			String problem = leaseProblem(d, x.getAccount(), device, since);
			if (problem != null)
			{
				return SyncResult.rejected("x", id, problem, null);
			}
			if (refuseResults > 0)
			{
				refuseResults--;
				return SyncResult.rejected("x", id, SyncResult.OVER_ALLOCATED, null);
			}
		}
		String lots = x.getMethod() == Method.LEGACY ? null : lotProblem(d, x);
		if (java.util.stream.Stream.of(x.getInputs(), x.getMakes()).flatMap(List::stream).anyMatch(l -> d.behind.contains(l.getRef())))
		{
			return SyncResult.rejected("x", id, SyncResult.PULL_REQUIRED, null);
		}
		if (lots != null)
		{
			return SyncResult.rejected("x", id, lots, null);
		}
		if (x.getMethod() != Method.V2 || x.getType() != com.flippingutilities.v2.model.TxKind.FLIP)
		{
			// legacy results are stored with flags, other kinds are checked by the real site only
			return allocate(d, x, sideVoids);
		}
		String numbers = numbersProblem(d, x);
		if (numbers != null)
		{
			return SyncResult.rejected("x", id, numbers, null);
		}
		return allocate(d, x, sideVoids);
	}

	/** The numbers of a flip: shares of the fills and lots, tax per fill (records.md §5, §9). */
	private static String numbersProblem(UserData d, TransactionRecord x)
	{
		if (x.getMethod() != Method.V2 || x.getType() != com.flippingutilities.v2.model.TxKind.FLIP)
		{
			return null;
		}
		Long cost = 0L;
		for (Leg l : x.getInputs())
		{
			if (l.getRef().startsWith("m:"))
			{
				MovementRecord m = (MovementRecord) d.records.get(l.getRef()).record;
				cost = cost == null || m.getValue() == null ? null : (Long) (cost + Shares.of(m.getValue(), m.getQty(), l));
				continue;
			}
			FillRecord f = d.fills.get(l.getRef());
			if (f == null)
			{
				return "UNKNOWN_REF " + l.getRef();
			}
			if (unusable(d, f))
			{
				return "UNUSABLE_REF " + l.getRef();
			}
			cost = cost == null ? null : (Long) (cost + Shares.of(f.getSpent(), f.getQty(), l));
		}
		long proceeds = 0, tax = 0, lastOut = 0;
		for (Leg l : x.getOutputs())
		{
			FillRecord f = d.fills.get(l.getRef());
			if (f == null)
			{
				return "UNKNOWN_REF " + l.getRef();
			}
			if (unusable(d, f))
			{
				return "UNUSABLE_REF " + l.getRef();
			}
			proceeds += Shares.of(f.getSpent(), f.getQty(), l);
			tax += Shares.of(f.tax(), f.getQty(), l);
			lastOut = Math.max(lastOut, f.orderTime());
		}
		return x.getTax() != tax ? "TAX_MISMATCH expected " + tax
			: !java.util.Objects.equals(x.getCost(), cost) ? "COST_MISMATCH expected " + cost
			: x.getProceeds() == null || x.getProceeds() != proceeds ? "PROCEEDS_MISMATCH expected " + proceeds
			: x.getClosedAt() != lastOut ? "CLOSED_AT_MISMATCH expected " + lastOut : null;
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
			if (d.voided.contains(other.getId()) || other.getId().equals(x.getSupersedes()))
			{
				continue; // (the one it replaces goes with this one)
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
		if (!conflicts.isEmpty() && conflicts.stream().allMatch(c -> d.txns.get(c).getInputs().stream().anyMatch(l -> d.doubtful.contains(l.getRef()))))
		{
			// they hold those units only because this push isn't settled yet
			conflicts.forEach(c -> end(d, c, VoidRecord.builder().transactionId(c).at(clock.getAsLong()).reason("cascade").build(), null, sideVoids));
			conflicts.clear();
		}
		if (!conflicts.isEmpty())
		{
			return SyncResult.rejected("x", id, SyncResult.OVER_ALLOCATED, conflicts);
		}
		if (x.getSupersedes() != null && d.txns.containsKey(x.getSupersedes()) && !d.voided.contains(x.getSupersedes()))
		{
			displaced.add(x.getSupersedes());
		}
		for (String v : displaced)
		{
			end(d, v, VoidRecord.builder().transactionId(v).at(clock.getAsLong()).reason("sync").by(id).build(), null, sideVoids);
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
		long cursor = !more && !old ? Math.max(since, d.rev) : slice.isEmpty() ? since : slice.get(slice.size() - 1).rev;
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
		public SyncWire.Lease lease(String game, String accountId, String deviceId, boolean release, boolean playing, boolean idle)
			throws IOException, SyncException
		{
			check();
			return inner.lease(game, accountId, deviceId, release, playing, idle);
		}

		@Override
		public SyncWire.PushResponse push(String game, String deviceId, long since, Long seen, List<SyncLedger.Outgoing> records)
			throws IOException, SyncException
		{
			check();
			return inner.push(game, deviceId, since, seen, records);
		}

		@Override
		public SyncWire.PullPage pull(String game, long since, int limit) throws IOException, SyncException
		{
			check();
			return inner.pull(game, since, limit);
		}
	}
}
