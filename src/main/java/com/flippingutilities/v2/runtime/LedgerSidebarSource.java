package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.Ledger;
import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.ledger.LedgerPosition;
import com.flippingutilities.v2.ledger.LedgerSnapshot;
import com.flippingutilities.v2.ledger.PeriodTotals;
import com.flippingutilities.v2.ledger.TimeSpan;
import com.flippingutilities.v2.ledger.Preview;
import com.flippingutilities.v2.live.LimitInfo;
import com.flippingutilities.v2.live.LiveSnapshot;
import com.flippingutilities.v2.live.LiveSnapshotProvider;
import com.flippingutilities.v2.live.SlotView;
import com.flippingutilities.v2.ui.model.LiveSource;
import com.flippingutilities.v2.ui.model.SessionStrip;
import com.flippingutilities.v2.ui.model.SlotRow;
import com.flippingutilities.v2.ui.model.SlotState;
import com.flippingutilities.v2.ui.model.TradeChoice;
import com.flippingutilities.v2.ui.model.TradeSnapshot;
import com.flippingutilities.v2.ui.model.WatchRow;
import com.flippingutilities.v2.live.LiveTax;
import com.flippingutilities.v2.live.MarketPrices;
import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.model.WriteoffMode;
import com.flippingutilities.v2.ui.UiFormat;
import com.flippingutilities.v2.ui.model.AccountRef;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.ChangePreview;
import com.flippingutilities.v2.ui.model.DayBar;
import com.flippingutilities.v2.ui.model.FirstRunState;
import com.flippingutilities.v2.ui.model.HistoryEntry;
import com.flippingutilities.v2.ui.model.HistoryKind;
import com.flippingutilities.v2.ui.model.HoldingBuy;
import com.flippingutilities.v2.ui.model.HoldingRow;
import com.flippingutilities.v2.ui.model.HoldingsSnapshot;
import com.flippingutilities.v2.ui.model.ItemPageSnapshot;
import com.flippingutilities.v2.ui.model.ItemQuery;
import com.flippingutilities.v2.ui.model.LedgerSource;
import com.flippingutilities.v2.ui.model.MigrationSource;
import com.flippingutilities.v2.ui.model.MoveTarget;
import com.flippingutilities.v2.ui.model.Period;
import com.flippingutilities.v2.ui.model.ProfitRow;
import com.flippingutilities.v2.ui.model.ProfitSnapshot;
import com.flippingutilities.v2.ui.model.SearchHit;
import com.flippingutilities.v2.ui.model.SidebarActions;
import com.flippingutilities.v2.ui.model.SwapPreview;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;

/**
 * The sidebar over 2.0: the Trade tab (slots and session from the live snapshot, today's profit and the watchlist from
 * the ledger), Profit, Holdings, the item page and the edits (Move, Mark as gone, Change pairing) as engine decisions
 * with an undo. Accounts come from the runtime ({@link AccountDirectory}); an account 2.0 doesn't record yet (its 1.x
 * file being upgraded, or waiting for its login) shows empty numbers and the setup card.
 * <p>
 * Threading: called on the sidebar worker thread; every engine read or command runs on the ledger thread and is
 * waited for here (never on the EDT). Reads use saved transactions only (period totals, item history), never re-match.
 */
@Slf4j
public final class LedgerSidebarSource implements LiveSource, LedgerSource, SidebarActions, MigrationSource
{
	private static final long DAY = 86_400_000L;
	private static final int MAX_BARS = 30;
	/** Ranges longer than this get monthly bars ({@link #monthlyBars}). */
	private static final int MONTHLY_AFTER_DAYS = 62;
	/** Watchlist: this many recently traded items, plus every starred one. */
	static final int WATCH_RECENT = 8;

	/** What this source needs from the plugin besides the runtime and the live snapshot. */
	public interface Host
	{
		/** "Hide history before…" per account id (null = show everything). */
		Long hiddenBefore(String accountId);

		default void setHiddenBefore(String accountId, Long ms)
		{
		}

		ZoneId zone();

		/** Whether the What's new card was dismissed already (shown once per profile). */
		boolean whatsNewSeen();

		/** Idle threshold for slot states (the live loop's setting). */
		default long idleMs()
		{
			return 10 * 60_000L;
		}

		/** An item's 4-hour buy limit, 0 while it isn't known. */
		default int buyLimit(int itemId)
		{
			return 0;
		}

		/** The items starred on these accounts. */
		default Set<Integer> starred(Set<String> accounts)
		{
			return Collections.emptySet();
		}

		/** Stars or unstars an item on these accounts; returns the undo. */
		default Runnable setStarred(Set<String> accounts, int itemId, String name, boolean starred)
		{
			throw new IllegalStateException("no stars");
		}

		/** What typing in the GE search lists the item, on the first of these accounts that starred it, or null. */
		default String searchCode(Set<String> accounts, int itemId)
		{
			return null;
		}

		/** Changes that code on these accounts, all of which starred the item; returns the undo. */
		default Runnable setSearchCode(Set<String> accounts, int itemId, String name, String code)
		{
			throw new IllegalStateException("no stars");
		}

		/** Changes when the stars did. */
		default long starsVersion()
		{
			return 0;
		}

		/** When the account's session started, or null when unknown (the ledger's session start is used then). */
		default Long sessionStartMs(String accountId)
		{
			return null;
		}

		/** Starts a new session for the accounts of {@code scope}; returns its undo, or null when it can't. */
		default Runnable resetSession(AccountScope scope)
		{
			return null;
		}
	}

	private final Supplier<V2Runtime> runtimes;
	private final Host host;
	private final LiveSnapshotProvider live;
	private final AccountDirectory directory;
	private final IntFunction<String> names;

	public LedgerSidebarSource(V2Runtime runtime, Host host, IntFunction<String> names)
	{
		this(() -> runtime, host, NO_LIVE, new AccountDirectory(() -> runtime), names);
	}

	/**
	 * @param runtimes the runtime of the loaded game root, or null (2.0 not started)
	 * @param live the live snapshot (slots, session, prices, limits) of the logged-in account
	 */
	public LedgerSidebarSource(Supplier<V2Runtime> runtimes, Host host, LiveSnapshotProvider live, AccountDirectory directory,
		IntFunction<String> names)
	{
		this.runtimes = runtimes;
		this.host = host;
		this.live = live == null ? NO_LIVE : live;
		this.directory = directory;
		this.edits = new TradeEdits(runtimes, host::zone);
		this.names = names;
	}

	/** No live data (tests, 2.0 without the live loop). */
	public static final LiveSnapshotProvider NO_LIVE = new LiveSnapshotProvider()
	{
		@Override
		public LiveSnapshot current()
		{
			return LiveSnapshot.EMPTY;
		}

		@Override
		public void addListener(Listener listener)
		{
		}

		@Override
		public void removeListener(Listener listener)
		{
		}
	};

	private V2Runtime runtime()
	{
		V2Runtime r = runtimes.get();
		if (r == null)
		{
			throw new IllegalStateException("2.0 isn't running");
		}
		return r;
	}

	/** The runtime when it is started and ready, else null (nothing is read from it then). */
	private V2Runtime ready()
	{
		V2Runtime runtime = runtimes.get();
		if (runtime == null || !runtime.ready().isDone() || runtime.ready().isCompletedExceptionally())
		{
			return null;
		}
		return runtime;
	}

	private boolean onLedger(AccountScope scope)
	{
		return ready() != null;
	}

	/** The accounts of {@code scope} 2.0 records (upgraded or new in 2.0): the others have no ledger numbers yet. */
	private Set<String> accounts(AccountScope scope)
	{
		V2Runtime r = ready();
		if (r == null)
		{
			return Collections.emptySet();
		}
		if (!scope.isAll())
		{
			return r.upgraded(scope.getAccountId()) ? Collections.singleton(scope.getAccountId()) : Collections.emptySet();
		}
		Set<String> out = new java.util.LinkedHashSet<>();
		for (AccountRef a : directory.accounts())
		{
			if (r.upgraded(a.getId()))
			{
				out.add(a.getId());
			}
		}
		return out;
	}

	private String name(int itemId)
	{
		String n = names.apply(itemId);
		return n == null ? "Item " + itemId : n;
	}

	private Map<String, String> accountNames()
	{
		Map<String, String> out = new HashMap<>();
		for (AccountRef a : directory.accounts())
		{
			out.put(a.getId(), a.getDisplayName());
		}
		return out;
	}

	private Long hidden(AccountScope scope)
	{
		return scope.isAll() ? null : host.hiddenBefore(scope.getAccountId());
	}

	private static <T> T join(java.util.concurrent.CompletableFuture<T> f)
	{
		return f.join();
	}

	/** O(1): changes when the live snapshot or the runtime moved (the sidebar's poll). */
	public long version()
	{
		V2Runtime r = runtimes.get();
		return live.current().getGeneration() * 31 + (r == null ? 0 : r.version()) + host.starsVersion() * 1_000_003;
	}

	// ================================================================== LedgerSource

	@Override
	public List<AccountRef> accounts()
	{
		return directory.accounts();
	}

	/**
	 * The "Session" period's start. The logged-in account's live session (the GE tracker's, the one the HUD shows)
	 * whenever the scope covers it, All included: a reset there moves it, and another account's old saved session
	 * doesn't stretch it. Otherwise one account's saved session start; for All with nobody logged in, the latest
	 * saved start (the last session played).
	 */
	@Override
	public long sessionStartMs(AccountScope scope)
	{
		LiveSnapshot snap = live.current();
		if (snap.getAccountId() != null && scope.covers(snap.getAccountId()) && snap.getSession().getStartMs() > 0)
		{
			return snap.getSession().getStartMs();
		}
		long start = 0;
		List<String> ids = scope.isAll() ? directory.accounts().stream().map(AccountRef::getId).collect(Collectors.toList())
			: Collections.singletonList(scope.getAccountId());
		for (String id : ids)
		{
			Long s = host.sessionStartMs(id);
			if (s != null && s > 0)
			{
				start = Math.max(start, s);
			}
		}
		if (start > 0)
		{
			return start;
		}
		V2Runtime r = ready();
		long ledger = r == null ? 0 : r.snapshot().getSessionStart();
		return ledger > 0 ? ledger : System.currentTimeMillis();
	}

	// ================================================================== LiveSource (Trade tab)

	@Override
	public TradeSnapshot trade(AccountScope scope, long nowMs)
	{
		LiveSnapshot snap = live.current();
		boolean isLive = snap.getAccountId() != null && scope.covers(snap.getAccountId());
		List<SlotRow> slots = new ArrayList<>(8);
		for (int i = 0; i < 8; i++)
		{
			slots.add(isLive ? slot(snap.slot(i), nowMs) : SlotRow.empty(i));
		}
		Set<String> accts = accounts(scope);
		long today = 0;
		V2Runtime r = ready();
		if (r != null && !accts.isEmpty())
		{
			Period.Range todayRange = Period.of(Period.Kind.TODAY).resolve(nowMs, host.zone(), 0, null);
			today = join(r.engine().totals(todayRange.getFromMs(), todayRange.getToMs(), accts)).getTotal().getProfit();
		}
		SessionStrip strip = isLive
			? new SessionStrip(snap.getSession().getProfit(), snap.getSession().gpPerHour(), today, snap.getSession().getStartMs(),
				snap.getSession().getFlips(), notCounted(r, snap), snap.getSession().getLoggedInMs())
			: new SessionStrip(0, null, today, sessionStartMs(scope));
		return new TradeSnapshot(strip, slots, watchlist(r, accts, snap, nowMs), isLive);
	}

	/** The session's sales its profit leaves out: those without a buy, and those with one at an unknown price. */
	private static int notCounted(V2Runtime r, LiveSnapshot snap)
	{
		int unknown = snap.getSession().getMissingBuys();
		if (r == null || snap.getSession().getStartMs() <= 0)
		{
			return unknown;
		}
		int missing = join(r.engine().salesMissingBuys(snap.getAccountId(), snap.getSession().getStartMs()));
		return missing < 0 ? missing : missing + unknown;
	}

	private SlotRow slot(SlotView v, long nowMs)
	{
		if (v.getPhase() == SlotView.Phase.EMPTY)
		{
			return SlotRow.empty(v.getIndex());
		}
		SlotState state;
		switch (v.state(nowMs, host.idleMs()))
		{
			case OUTBID:
				state = SlotState.OUTBID;
				break;
			case IDLE:
				state = SlotState.IDLE;
				break;
			case DONE:
				state = SlotState.DONE;
				break;
			case COMPETITIVE:
				state = SlotState.COMPETITIVE;
				break;
			default:
				state = SlotState.UNKNOWN;
				break;
		}
		return SlotRow.builder().index(v.getIndex()).state(state).buy(v.isBuy()).itemId(v.getItemId()).itemName(v.getItemName())
			.filledQty(v.getFilledQty()).totalQty(v.getTotalQty()).listedPrice(v.getListedPrice()).outbidBy(v.getOutbidBy())
			.marketPrice(v.getMarketPrice() > 0 ? Long.valueOf(v.getMarketPrice()) : null)
			.marketPriceAt(v.getMarketPrice() > 0 && v.getMarketPriceTime() > 0 ? Long.valueOf(v.getMarketPriceTime() * 1000) : null)
			.profitIfFilled(v.getProfitIfFilled()).profitUnknownReason(v.getProfitUnknownReason()).lastActivityAt(v.getLastActivityAt()).build();
	}

	/**
	 * Items of the accounts by when they were last traded, newest first: the exact time for the ledger's hot window (two
	 * months) and for held items, the month for older ones (enough to pick which to look up).
	 */
	private static List<Integer> byLastTrade(LedgerSnapshot ledger, Set<String> accts)
	{
		Map<Integer, Long> at = new HashMap<>();
		for (String a : accts)
		{
			ledger.getLastPrices().getOrDefault(a, Collections.emptyMap()).forEach((item, p) -> at.merge(item, p.lastAt(), Math::max));
			for (LedgerPosition p : ledger.getPositions().getOrDefault(a, Collections.emptyMap()).values())
			{
				for (Ledger.OpenUnits u : p.getOpenLots())
				{
					at.merge(p.getItemId(), u.orderTime, Math::max);
				}
			}
			ledger.getActivity().getOrDefault(a, Collections.emptyMap()).forEach((item, v) ->
				at.merge(item, LedgerSnapshot.monthStart(v[LedgerSnapshot.ACT_LAST_MONTH]), Math::max));
		}
		return at.entrySet().stream().sorted(Map.Entry.<Integer, Long>comparingByValue().reversed()).limit(WATCH_RECENT)
			.map(Map.Entry::getKey).collect(Collectors.toList());
	}

	/**
	 * The items traded last plus every starred one, last trade first. Items not traded for two months are read from
	 * their history the first time they show.
	 */
	private List<WatchRow> watchlist(V2Runtime r, Set<String> accts, LiveSnapshot snap, long nowMs)
	{
		LedgerSnapshot ledger = r == null ? LedgerSnapshot.EMPTY : r.snapshot();
		Set<Integer> starred = new java.util.LinkedHashSet<>(host.starred(accts));
		Set<Integer> show = new java.util.LinkedHashSet<>(byLastTrade(ledger, accts));
		show.addAll(starred);
		List<WatchRow> out = new ArrayList<>();
		for (int id : show)
		{
			com.flippingutilities.v2.live.Position p = livePosition(accts, snap, id);
			long ledgerQty = 0;
			long ledgerCost = 0;
			long lastAt = 0;
			TransactionRecord last = null;
			for (String a : accts)
			{
				LedgerPosition lp = ledger.position(a, id);
				if (lp != null)
				{
					ledgerQty += flipQty(lp);
					ledgerCost += flipCost(lp);
				}
				com.flippingutilities.v2.ledger.LastPrices t = join(r.lastPrices(a, id));
				lastAt = Math.max(lastAt, t.lastAt());
				TransactionRecord flip = t.getLastFlip();
				last = flip == null || (last != null && last.getClosedAt() > flip.getClosedAt()) ? last : flip;
			}
			MarketPrices m = snap.market(id);
			LimitInfo limit = snap.limit(id);
			Long breakEven = p != null ? p.getBreakEven()
				: ledgerQty > 0 ? LiveTax.breakEvenSell(id, ledgerCost, ledgerQty, nowMs) : null;
			Long ifSold = p != null ? p.getProfitIfSoldNow() : null;
			if (p == null && ledgerQty > 0)
			{
				Long worth = worth(snap, id, ledgerQty, nowMs);
				ifSold = worth == null ? null : worth - ledgerCost;
			}
			out.add(WatchRow.builder().itemId(id).itemName(name(id)).starred(starred.contains(id))
				.margin(m == null ? null : m.marginAfterTax(nowMs))
				.held(p != null ? p.getHeldQty() : ledgerQty)
				.limitUsed(limitUsed(limit, nowMs))
				.limit(limitSize(limit, id))
				.limitResetAt(limit == null ? null : limit.getResetAt())
				.wikiBuy(m == null || !m.hasLow() ? null : m.getLow())
				.wikiSell(m == null || !m.hasHigh() ? null : m.getHigh())
				.pricesAt(m == null || !m.hasLow() || !m.hasHigh() || Math.min(m.getLowTime(), m.getHighTime()) <= 0 ? null
					: Long.valueOf(Math.min(m.getLowTime(), m.getHighTime()) * 1000))
				.avgCost(p != null ? p.avgCost() : ledgerQty > 0 ? Long.valueOf(ledgerCost / ledgerQty) : null)
				.breakEven(breakEven)
				.ifSoldNow(ifSold)
				.lastFlipProfit(last == null ? null : last.getProfit())
				.lastFlipAt(last == null ? null : last.getClosedAt())
				.volume24h(m == null ? null : m.volume24h())
				.lastActivityAt(lastAt).build());
		}
		out.sort(Comparator.comparingLong(WatchRow::getLastActivityAt).reversed());
		return out;
	}

	/** The item's buy limit, also when nothing of it was bought in the running window; null while it isn't known. */
	private Integer limitSize(LimitInfo limit, int itemId)
	{
		int size = limit != null && limit.getLimit() > 0 ? limit.getLimit() : host.buyLimit(itemId);
		return size > 0 ? size : null;
	}

	private static Integer limitUsed(LimitInfo limit, long nowMs)
	{
		Integer remaining = limit == null ? null : limit.remaining(nowMs);
		return remaining == null ? null : limit.getLimit() - remaining;
	}

	private static com.flippingutilities.v2.live.Position livePosition(Set<String> accts, LiveSnapshot snap, int itemId)
	{
		com.flippingutilities.v2.live.Position best = null;
		for (String a : accts)
		{
			com.flippingutilities.v2.live.Position p = snap.position(a, itemId);
			if (p != null && p.holds() && (best == null || p.getHeldQty() > best.getHeldQty()))
			{
				best = p;
			}
		}
		return best;
	}

	@Override
	public ProfitSnapshot profit(AccountScope scope, Period period, long nowMs)
	{
		if (!onLedger(scope))
		{
			return ProfitSnapshot.builder().period(period).build();
		}
		LedgerEngine engine = runtime().engine();
		Set<String> accts = accounts(scope);
		Long hidden = hidden(scope);
		Period.Range range = indexAligned(period.resolve(nowMs, host.zone(), sessionStartMs(scope), hidden), nowMs);
		// the range and every bar of its chart in one call: old months are read from disk once
		List<Bar> bars = bars(range, nowMs);
		List<TimeSpan> spans = new ArrayList<>(bars.size() + 1);
		spans.add(new TimeSpan(range.getFromMs(), range.getToMs()));
		bars.forEach(b -> spans.add(b.span));
		List<PeriodTotals> totals = join(engine.totals(spans, accts));
		PeriodTotals t = totals.get(0);
		PeriodTotals.Row total = t.getTotal();
		Map<String, String> accountNames = accountNames();
		List<ProfitRow> items = new ArrayList<>();
		for (Map.Entry<Integer, PeriodTotals.Row> e : t.getByItem().entrySet())
		{
			PeriodTotals.Row r = e.getValue();
			if (r.getCount() == 0 && r.getProfit() == 0)
			{
				continue;
			}
			items.add(ProfitRow.builder().key(String.valueOf(e.getKey())).itemId(e.getKey()).name(name(e.getKey()))
				.profit(r.getProfit()).flips((int) r.getCount()).roi(r.getCost() > 0 ? (double) r.getProfit() / r.getCost() : null)
				.lastAt(range.getToMs() - 1).accountName(scope.isAll() && accts.size() == 1 ? accountNames.get(accts.iterator().next()) : null)
				.build());
		}
		PeriodTotals.Row flips = t.getByKind().get(TxKind.FLIP);
		LedgerSnapshot snap = runtime().snapshot();
		long atCost = 0;
		Long ifSold = 0L;
		LiveSnapshot live = this.live.current();
		long unresolvedUnits = 0;
		long unresolvedValue = 0;
		for (String a : accts)
		{
			for (LedgerPosition p : snap.getPositions().getOrDefault(a, Collections.emptyMap()).values())
			{
				long cost = flipCost(p);
				long qty = flipQty(p);
				if (qty <= 0)
				{
					continue;
				}
				atCost += cost;
				Long worth = worth(live, p.getItemId(), qty, nowMs);
				ifSold = ifSold == null || worth == null ? null : ifSold + worth - cost;
			}
			long[] u = snap.getUnresolved().get(a);
			if (u != null)
			{
				unresolvedUnits += u[0];
				unresolvedValue += u[1];
			}
		}
		Long gpPerHour = null;
		if (period.getKind() == Period.Kind.SESSION && live.getAccountId() != null && scope.covers(live.getAccountId()))
		{
			gpPerHour = live.getSession().gpPerHour();
		}
		boolean any = total.getCount() > 0 || !snap.getPositions().isEmpty()
			|| join(engine.totals(0, Long.MAX_VALUE, accts)).getTotal().getCount() > 0;
		return ProfitSnapshot.builder().period(period).profit(total.getProfit())
			.flips((int) (flips == null ? 0 : flips.getCount()))
			.roi(total.getCost() > 0 ? (double) total.getProfit() / total.getCost() : null).gpPerHour(gpPerHour)
			.bars(dayBars(bars, totals.subList(1, totals.size()))).items(items)
			.showHolding(atCost > 0).holdingAtCost(atCost).holdingIfSold(ifSold)
			.showUnresolved(unresolvedUnits > 0).unresolvedCount((int) Math.min(Integer.MAX_VALUE, unresolvedUnits))
			.unresolvedNotCounted(unresolvedValue)
			.hiddenBeforeMs(hidden).hasHistory(any).build();
	}

	/** How far a local calendar boundary can sit from the UTC one (UTC-12 to UTC+14). */
	private static final long ZONE_SLACK_MS = 14 * 3_600_000L;

	/**
	 * A range starting within a time zone's offset of a UTC month start, in a month older than the engine's hot
	 * window ("This year" from 1 January local time), starts at that UTC month start instead: totals of whole months
	 * come from the engine's index, while a cut month that old is summed from the journal, from that month to today
	 * (seconds on a converted account, whose whole past is journaled in its upgrade month). The approximation counts
	 * (or skips) the few hours between local and UTC midnight of that first day.
	 */
	static Period.Range indexAligned(Period.Range range, long nowMs)
	{
		long from = range.getFromMs();
		if (from <= 0)
		{
			return range;
		}
		java.time.ZonedDateTime at = Instant.ofEpochMilli(from + ZONE_SLACK_MS).atZone(java.time.ZoneOffset.UTC);
		java.time.YearMonth m = java.time.YearMonth.from(at);
		long start = m.atDay(1).atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli();
		java.time.YearMonth hot = java.time.YearMonth.from(Instant.ofEpochMilli(nowMs).atZone(java.time.ZoneOffset.UTC)).minusMonths(1);
		if (start == from || Math.abs(from - start) > ZONE_SLACK_MS || !m.isBefore(hot) || start >= range.getToMs())
		{
			return range;
		}
		return new Period.Range(start, range.getToMs());
	}

	/** A bar of the chart before its totals are known. */
	private static final class Bar
	{
		final LocalDate day;
		final int days;
		/** What the bar counts (empty when the range holds none of its days). */
		final TimeSpan span;

		Bar(LocalDate day, int days, long fromMs, long toMs)
		{
			this.day = day;
			this.days = days;
			this.span = new TimeSpan(fromMs, Math.max(fromMs, toMs));
		}
	}

	/** The bars with their totals; none when no transaction falls in any. */
	private static List<DayBar> dayBars(List<Bar> bars, List<PeriodTotals> totals)
	{
		List<DayBar> out = new ArrayList<>(bars.size());
		boolean any = false;
		for (int i = 0; i < bars.size(); i++)
		{
			PeriodTotals t = totals.get(i);
			PeriodTotals.Row recipes = t.getByKind().get(TxKind.RECIPE);
			PeriodTotals.Row merch = t.getByPool().get(Pool.MERCH);
			long r = recipes == null ? 0 : recipes.getProfit();
			long m = merch == null ? 0 : merch.getProfit();
			any |= t.getTotal().getCount() > 0;
			out.add(new DayBar(bars.get(i).day, bars.get(i).days, t.getTotal().getProfit() - r - m, r, m));
		}
		return any ? out : Collections.emptyList();
	}

	private List<Bar> bars(Period.Range range, long nowMs)
	{
		ZoneId zone = host.zone();
		long fromMs = range.getFromMs();
		if (fromMs <= 0)
		{
			// "All": the last year
			fromMs = Math.max(0, nowMs - 365 * DAY);
		}
		LocalDate from = Instant.ofEpochMilli(fromMs).atZone(zone).toLocalDate();
		LocalDate to = Instant.ofEpochMilli(Math.min(range.getToMs(), nowMs)).atZone(zone).toLocalDate();
		long days = Math.max(1, to.toEpochDay() - from.toEpochDay() + 1);
		if (days > MONTHLY_AFTER_DAYS)
		{
			return monthlyBars(range, fromMs, nowMs);
		}
		int per = (int) Math.max(1, (days + MAX_BARS - 1) / MAX_BARS);
		int n = (int) ((days + per - 1) / per);
		List<Bar> out = new ArrayList<>(n);
		for (int i = 0; i < n; i++)
		{
			LocalDate d = from.plusDays((long) i * per);
			out.add(new Bar(d, per, Math.max(range.getFromMs(), d.atStartOfDay(zone).toInstant().toEpochMilli()),
				Math.min(range.getToMs(), d.plusDays(per).atStartOfDay(zone).toInstant().toEpochMilli())));
		}
		return out;
	}

	/** Long ranges get one bar per calendar month (UTC, the engine's index months). */
	private static List<Bar> monthlyBars(Period.Range range, long fromMs, long nowMs)
	{
		java.time.YearMonth first = java.time.YearMonth.from(Instant.ofEpochMilli(fromMs).atZone(java.time.ZoneOffset.UTC));
		java.time.YearMonth last = java.time.YearMonth.from(Instant.ofEpochMilli(Math.min(range.getToMs(), nowMs) - 1)
			.atZone(java.time.ZoneOffset.UTC));
		if (range.getFromMs() <= 0)
		{
			fromMs = first.atDay(1).atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli();
		}
		List<Bar> out = new ArrayList<>();
		for (java.time.YearMonth m = first; !m.isAfter(last); m = m.plusMonths(1))
		{
			long start = m.atDay(1).atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli();
			long end = m.plusMonths(1).atDay(1).atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli();
			out.add(new Bar(m.atDay(1), m.lengthOfMonth(), Math.max(fromMs, start), Math.min(range.getToMs(), end)));
		}
		return out;
	}

	private static long flipQty(LedgerPosition p)
	{
		return p.getOpenLots().stream().filter(u -> u.pool == null || u.pool == Pool.FLIP).mapToLong(Ledger.OpenUnits::qty).sum();
	}

	private static long flipCost(LedgerPosition p)
	{
		return p.getOpenLots().stream().filter(u -> u.pool == null || u.pool == Pool.FLIP)
			.mapToLong(u -> u.value() == null ? 0 : u.value()).sum();
	}

	/** Worth of {@code qty} units at the wiki sell price after tax, or null without a price. */
	private static Long worth(LiveSnapshot live, int itemId, long qty, long nowMs)
	{
		MarketPrices m = live == null ? null : live.market(itemId);
		MarketPrices.Valuation v = m == null ? null : m.sellValuation(1);
		return v == null ? null : LiveTax.profitIfSold(itemId, v.getPrice(), qty, 0, nowMs);
	}

	private static MoveTarget typeOf(Pool pool)
	{
		if (pool == Pool.MERCH)
		{
			return MoveTarget.INVEST;
		}
		return pool == Pool.PERSONAL ? MoveTarget.KEPT : MoveTarget.FLIP;
	}

	private static Pool poolOf(MoveTarget t)
	{
		switch (t)
		{
			case INVEST:
				return Pool.MERCH;
			case KEPT:
				return Pool.PERSONAL;
			default:
				return Pool.FLIP;
		}
	}

	@Override
	public HoldingsSnapshot holdings(AccountScope scope, long nowMs)
	{
		if (!onLedger(scope))
		{
			return new HoldingsSnapshot(Collections.emptyList());
		}
		LedgerSnapshot snap = runtime().snapshot();
		LiveSnapshot live = this.live.current();
		Map<String, String> accountNames = accountNames();
		List<HoldingRow> rows = new ArrayList<>();
		for (String a : accounts(scope))
		{
			for (LedgerPosition p : snap.getPositions().getOrDefault(a, Collections.emptyMap()).values())
			{
				Map<Pool, List<Ledger.OpenUnits>> byPool = new EnumMap<>(Pool.class);
				for (Ledger.OpenUnits u : p.getOpenLots())
				{
					byPool.computeIfAbsent(u.pool == null ? Pool.FLIP : u.pool, k -> new ArrayList<>()).add(u);
				}
				for (Map.Entry<Pool, List<Ledger.OpenUnits>> e : byPool.entrySet())
				{
					long qty = 0;
					long cost = 0;
					long since = Long.MAX_VALUE;
					List<HoldingBuy> buys = new ArrayList<>();
					for (Ledger.OpenUnits u : e.getValue())
					{
						long c = u.value() == null ? 0 : u.value();
						qty += u.qty();
						cost += c;
						since = Math.min(since, u.orderTime);
						buys.add(new HoldingBuy(HistoryKind.FLIP, u.qty(), u.orderTime, u.qty() > 0 ? c / u.qty() : 0));
					}
					if (qty <= 0)
					{
						continue;
					}
					Long worth = worth(live, p.getItemId(), qty, nowMs);
					MarketPrices m = live == null ? null : live.market(p.getItemId());
					MarketPrices.Valuation v = m == null ? null : m.sellValuation(1);
					rows.add(HoldingRow.builder().key(a + ":" + p.getItemId() + ":" + e.getKey().wire()).accountId(a)
						.accountName(accountNames.get(a)).itemId(p.getItemId()).itemName(name(p.getItemId()))
						.type(typeOf(e.getKey())).qty(qty).costTotal(cost).worthNow(worth)
						.heldSinceMs(since == Long.MAX_VALUE ? nowMs : since).longHeld(nowMs - since > 30 * DAY)
						.buys(buys).breakEven(LiveTax.breakEvenSell(p.getItemId(), cost, qty, nowMs))
						.wikiSell(v == null ? null : v.getPrice()).build());
				}
			}
		}
		return new HoldingsSnapshot(rows);
	}

	@Override
	public ItemPageSnapshot item(AccountScope scope, int itemId, ItemQuery query, long nowMs)
	{
		if (!onLedger(scope))
		{
			return ItemPageSnapshot.builder().itemId(itemId).itemName(name(itemId)).build();
		}
		LedgerEngine engine = runtime().engine();
		Long hidden = hidden(scope);
		Period period = query.getPeriod();
		Period.Range range = period.resolve(nowMs, host.zone(), sessionStartMs(scope), hidden);
		Map<String, String> accountNames = accountNames();
		List<HistoryEntry> all = new ArrayList<>();
		List<ItemPageSnapshot.ChartFill> fills = new ArrayList<>();
		long periodProfit = 0;
		LedgerSnapshot snap = runtime().snapshot();
		long held = 0;
		long cost = 0;
		Map<MoveTarget, Long> byType = new EnumMap<>(MoveTarget.class);
		for (String a : accounts(scope))
		{
			LedgerEngine.ItemHistory h = join(engine.itemHistory(a, itemId));
			TradeEdits.Item edit = edits.item(a, h);
			for (TransactionRecord x : h.getTransactions())
			{
				if (!a.equals(x.getAccount()) || (hidden != null && x.getClosedAt() < hidden))
				{
					continue;
				}
				if (range.contains(x.getClosedAt()) && x.getProfit() != null)
				{
					periodProfit += x.getProfit();
				}
				all.add(edit.mark(entry(x, accountNames.get(a)), x).build());
			}
			for (com.flippingutilities.v2.ledger.StoredRecord s : h.getFacts())
			{
				if (s.getRecord() instanceof FillRecord)
				{
					FillRecord f = (FillRecord) s.getRecord();
					if (f.getItemId() == itemId && f.getQty() > 0)
					{
						fills.add(new ItemPageSnapshot.ChartFill(f.getAtMax(), f.getSpent() / f.getQty(), f.isBuy()));
					}
				}
			}
			LedgerPosition p = snap.position(a, itemId);
			if (p != null)
			{
				for (Ledger.OpenUnits u : p.getOpenLots())
				{
					long c = u.value() == null ? 0 : u.value();
					MoveTarget type = typeOf(u.pool);
					byType.merge(type, u.qty(), Long::sum);
					held += u.qty();
					cost += c;
					all.add(edit.mark(HistoryEntry.builder().key(a + ":h:" + u.ref + ":" + u.from).kind(type == MoveTarget.INVEST
							? HistoryKind.INVEST : type == MoveTarget.KEPT ? HistoryKind.KEPT : HistoryKind.HOLDING)
						.atMs(u.orderTime).qtyText(UiFormat.qty(u.qty()) + " bought")
						.detail(UiFormat.price(u.qty() > 0 ? c / u.qty() : 0) + " ea" + UiFormat.DOT + "in " + type.label)
						.sideText(UiFormat.approxDuration(nowMs - u.orderTime)).accountName(accountNames.get(a)),
						u.ref).build());
				}
			}
			for (HistoryEntry e : edit.rows(accountNames.get(a)))
			{
				if (hidden == null || e.getAtMs() >= hidden)
				{
					all.add(e);
				}
			}
		}
		all.sort(Comparator.comparingLong(HistoryEntry::getAtMs).reversed());
		Map<HistoryKind, Integer> counts = new EnumMap<>(HistoryKind.class);
		all.forEach(e -> counts.merge(e.getKind(), 1, Integer::sum));
		List<HistoryEntry> filtered = query.getFilter() == null ? all
			: all.stream().filter(e -> e.getKind() == query.getFilter()).collect(Collectors.toList());
		int pages = Math.max(1, (filtered.size() + ItemQuery.PAGE_SIZE - 1) / ItemQuery.PAGE_SIZE);
		int page = Math.max(1, Math.min(query.getPage(), pages));
		List<HistoryEntry> pageRows = new ArrayList<>(filtered.subList((page - 1) * ItemQuery.PAGE_SIZE,
			Math.min(filtered.size(), page * ItemQuery.PAGE_SIZE)));
		fills.sort(Comparator.comparingLong(ItemPageSnapshot.ChartFill::getAtMs));
		LiveSnapshot live = this.live.current();
		LimitInfo limit = live == null ? null : live.limit(itemId);
		Long ifSold = null;
		Long worth = held > 0 ? worth(live, itemId, held, nowMs) : null;
		if (worth != null)
		{
			ifSold = worth - cost;
		}
		return ItemPageSnapshot.builder().itemId(itemId).itemName(name(itemId))
			.limit(limitSize(limit, itemId))
			.limitUsed(limit != null && limit.getLimit() > 0 ? Integer.valueOf(limit.getResetAt() == null || nowMs >= limit.getResetAt() ? 0 : limit.getUsed()) : null)
			.limitResetAt(limit == null ? null : limit.getResetAt())
			.held(held).avgCost(held > 0 ? cost / held : null).breakEven(held > 0 ? LiveTax.breakEvenSell(itemId, cost, held, nowMs) : null)
			.ifSoldNow(ifSold).profitPeriod(period).periodProfit(periodProfit).history(pageRows).historyTotal(filtered.size())
			.kindCounts(counts).page(page).pages(pages).heldByType(byType).fills(fills).build();
	}

	private static HistoryEntry.HistoryEntryBuilder entry(TransactionRecord x, String accountName)
	{
		HistoryKind kind;
		switch (x.getType())
		{
			case REVERSE:
				kind = HistoryKind.REVERSE;
				break;
			case RECIPE:
				kind = HistoryKind.RECIPE;
				break;
			case ALCH:
				kind = HistoryKind.ALCH;
				break;
			case WRITEOFF:
				kind = HistoryKind.GONE;
				break;
			default:
				kind = HistoryKind.FLIP;
		}
		long qty = 0;
		for (com.flippingutilities.v2.model.Leg l : x.getOutputs())
		{
			qty += l.qty();
		}
		if (qty == 0)
		{
			for (com.flippingutilities.v2.model.Leg l : x.getInputs())
			{
				qty += l.qty();
			}
		}
		long q = Math.max(1, qty);
		String detail;
		if (x.getType() == TxKind.WRITEOFF)
		{
			detail = (x.getWriteoffMode() == WriteoffMode.LOSS ? "counted as a loss" : "closed, no profit change")
				+ (x.getReason() != null && x.getReason().startsWith("older") ? UiFormat.DOT + "before 2.0" : "");
		}
		else if (x.getProceeds() != null && x.getCost() != null && qty > 0)
		{
			detail = UiFormat.price(x.getCost() / q) + " -> " + UiFormat.price(x.getProceeds() / q) + " ea";
		}
		else
		{
			detail = x.getMethod() == com.flippingutilities.v2.model.Method.LEGACY ? "from 1.x" : "";
		}
		boolean legacy = x.getMethod() == com.flippingutilities.v2.model.Method.LEGACY;
		return HistoryEntry.builder().key(x.getId()).kind(kind).atMs(x.getClosedAt())
			.qtyText(qty > 0 ? UiFormat.qty(qty) : "")
			.detail(detail + (legacy && x.getType() != TxKind.WRITEOFF ? UiFormat.DOT + "from 1.x" : ""))
			.profit(x.getProfit()).accountName(accountName)
			.swappable(!legacy && (x.getType() == TxKind.FLIP || x.getType() == TxKind.REVERSE));
	}

	/** All-time profit per item of a set of accounts, at a ledger generation (the search runs per keystroke). */
	private volatile Object[] allTime;

	private Map<Integer, Long> allTimeProfit(V2Runtime r, Set<String> accts)
	{
		long gen = r.snapshot().getGeneration();
		Object[] c = allTime;
		if (c != null && c[0].equals(accts) && (long) c[1] == gen)
		{
			@SuppressWarnings("unchecked")
			Map<Integer, Long> m = (Map<Integer, Long>) c[2];
			return m;
		}
		Map<Integer, Long> out = new HashMap<>();
		for (Map.Entry<Integer, PeriodTotals.Row> e : join(r.engine().totals(0, Long.MAX_VALUE, accts)).getByItem().entrySet())
		{
			out.put(e.getKey(), e.getValue().getProfit());
		}
		allTime = new Object[]{new java.util.HashSet<>(accts), gen, out};
		return out;
	}

	/** Items the accounts of {@code scope} traded (whole history, from the index) whose name matches. */
	@Override
	public List<SearchHit> searchMine(AccountScope scope, String query, int max)
	{
		String q = query == null ? "" : query.trim().toLowerCase(java.util.Locale.ROOT);
		V2Runtime r = ready();
		if (q.isEmpty() || r == null)
		{
			return Collections.emptyList();
		}
		Set<String> accts = accounts(scope);
		if (accts.isEmpty())
		{
			return Collections.emptyList();
		}
		LedgerSnapshot snap = r.snapshot();
		Set<Integer> items = new java.util.LinkedHashSet<>();
		for (String a : accts)
		{
			snap.getActivity().getOrDefault(a, Collections.emptyMap()).forEach((item, act) ->
			{
				if (act[LedgerSnapshot.ACT_COUNT] > 0)
				{
					items.add(item);
				}
			});
			items.addAll(snap.getPositions().getOrDefault(a, Collections.emptyMap()).keySet());
		}
		Map<Integer, Long> profit = null;
		List<SearchHit> hits = new ArrayList<>();
		for (int item : items)
		{
			String n = names.apply(item);
			if (n == null || !n.toLowerCase(java.util.Locale.ROOT).contains(q))
			{
				continue;
			}
			if (profit == null)
			{
				profit = allTimeProfit(r, accts);
			}
			long held = 0;
			for (String a : accts)
			{
				LedgerPosition p = snap.position(a, item);
				if (p != null)
				{
					held += p.getOpenLots().stream().mapToLong(Ledger.OpenUnits::qty).sum();
				}
			}
			hits.add(new SearchHit(item, n, true, held, profit.get(item)));
		}
		return hits.stream()
			.sorted(Comparator.comparing((SearchHit h) -> !h.getName().toLowerCase(java.util.Locale.ROOT).startsWith(q))
				.thenComparing(h -> h.getHeld() == 0)
				.thenComparing(h -> h.getName().length()))
			.limit(max).collect(Collectors.toList());
	}

	// ================================================================== SidebarActions

	@Override
	public boolean supports(Kind kind)
	{
		switch (kind)
		{
			case RESOLVE:
				return false; // W4 (Unresolved) owns suggestions and their answers
			case MOVE:
			case MARK_GONE:
			case SWAP:
			case EDIT_TRADES:
				return true;
			case RESET_SESSION:
			case HIDE_HISTORY:
			case STAR:
				return true;
			default:
				return false;
		}
	}

	@Override
	public ActionResult resetSession(AccountScope scope)
	{
		Runnable undo = host.resetSession(scope);
		return undo == null ? ActionResult.failed("No session to reset") : ActionResult.done("New session started. Nothing was deleted", undo);
	}

	@Override
	public ActionResult hideHistoryBefore(AccountScope scope, LocalDate day)
	{
		List<String> ids = scope.isAll() ? directory.accounts().stream().map(AccountRef::getId).collect(Collectors.toList())
			: Collections.singletonList(scope.getAccountId());
		Map<String, Long> before = new HashMap<>();
		Long ms = day == null ? null : day.atStartOfDay(host.zone()).toInstant().toEpochMilli();
		for (String id : ids)
		{
			before.put(id, host.hiddenBefore(id));
			host.setHiddenBefore(id, ms);
		}
		return ActionResult.done(day == null ? "Showing all history" : "Hiding history before " + UiFormat.day(day)
			+ ". Nothing was deleted", () -> before.forEach(host::setHiddenBefore));
	}

	/** Stars are for every account (the scope doesn't matter): kept in the sidebar's state, not in the ledger. */
	@Override
	public boolean starred(AccountScope scope, int itemId)
	{
		return host.starred(accounts(scope)).contains(itemId);
	}

	@Override
	public ActionResult setStarred(AccountScope scope, int itemId, String itemName, boolean starred)
	{
		Set<String> accts = accounts(scope);
		if (accts.isEmpty())
		{
			return ActionResult.failed("This account isn't recorded by 2.0 yet");
		}
		Set<String> change = new java.util.LinkedHashSet<>();
		for (String a : accts)
		{
			if (host.starred(Collections.singleton(a)).contains(itemId) != starred)
			{
				change.add(a);
			}
		}
		if (change.isEmpty())
		{
			return ActionResult.done(starred ? "Already starred" : "Not starred", null);
		}
		String n = itemName == null ? name(itemId) : itemName;
		return ActionResult.done((starred ? "Starred " : "Unstarred ") + n, host.setStarred(change, itemId, n, starred));
	}

	/** Longer than anybody types in the GE search to list an item. */
	private static final int MAX_CODE = 20;

	@Override
	public String searchCode(AccountScope scope, int itemId)
	{
		return host.searchCode(accounts(scope), itemId);
	}

	@Override
	public ActionResult setSearchCode(AccountScope scope, int itemId, String itemName, String code)
	{
		String c = code == null ? "" : code.trim();
		if (c.isEmpty() || c.length() > MAX_CODE)
		{
			return ActionResult.failed(c.isEmpty() ? "Type what should list it" : "At most " + MAX_CODE + " characters");
		}
		Set<String> starredOn = accounts(scope).stream().filter(a -> host.starred(Collections.singleton(a)).contains(itemId))
			.collect(Collectors.toCollection(java.util.LinkedHashSet::new));
		if (starredOn.isEmpty())
		{
			return ActionResult.failed("Star the item first");
		}
		String n = itemName == null ? name(itemId) : itemName;
		return ActionResult.done("Typing \"" + c + "\" in the GE search lists " + n, host.setSearchCode(starredOn, itemId, n, c));
	}

	private final TradeEdits edits;

	@Override
	public List<TradeChoice> tradesOf(AccountScope scope, int itemId, String historyKey)
	{
		return historyKey == null || !onLedger(scope) ? Collections.emptyList() : edits.choices(accounts(scope), itemId, historyKey);
	}

	@Override
	public ChangePreview previewTakeBack(int itemId, String choiceKey)
	{
		return edits.preview(itemId, choiceKey);
	}

	@Override
	public ActionResult takeBack(int itemId, String choiceKey)
	{
		return edits.apply(itemId, choiceKey);
	}

	@Override
	public ActionResult bringBack(int itemId, String historyKey)
	{
		return edits.bringBack(itemId, historyKey);
	}

	/** {@code account:item:pool} → the open units, FIFO. */
	private List<Ledger.OpenUnits> lots(String holdingKey)
	{
		String[] k = holdingKey.split(":");
		if (k.length < 2)
		{
			return Collections.emptyList();
		}
		LedgerPosition p = runtime().snapshot().position(k[0], Integer.parseInt(k[1]));
		if (p == null)
		{
			return Collections.emptyList();
		}
		Pool pool = k.length > 2 ? Pool.fromWire(k[2]) : Pool.FLIP;
		return p.getOpenLots().stream().filter(u -> (u.pool == null ? Pool.FLIP : u.pool) == pool).collect(Collectors.toList());
	}

	/** One decision per lot, oldest units first, until {@code qty} units are covered. */
	private List<DecisionRecord> perLot(String holdingKey, long qty, java.util.function.Function<DecisionRecord.DecisionRecordBuilder,
		DecisionRecord.DecisionRecordBuilder> op)
	{
		String account = holdingKey.split(":")[0];
		List<DecisionRecord> out = new ArrayList<>();
		long left = qty;
		for (Ledger.OpenUnits u : lots(holdingKey))
		{
			if (left <= 0)
			{
				break;
			}
			long n = Math.min(left, u.qty());
			out.add(op.apply(DecisionRecord.builder().id(UUID.randomUUID().toString()).account(account)
				.type(DecisionType.EDIT).ref(u.ref).from(u.from).to(u.from + n).madeAt(runtime().options().now())
				.origin(Origin.USER)).build());
			left -= n;
		}
		return out;
	}

	@Override
	public ChangePreview previewMove(AccountScope scope, String holdingKey, MoveTarget target, long qty)
	{
		List<Ledger.OpenUnits> lots = lots(holdingKey);
		long have = lots.stream().mapToLong(Ledger.OpenUnits::qty).sum();
		long n = Math.min(qty, have);
		String[] k = holdingKey.split(":");
		MoveTarget from = typeOf(k.length > 2 ? Pool.fromWire(k[2]) : Pool.FLIP);
		List<ChangePreview.Line> lines = new ArrayList<>();
		lines.add(new ChangePreview.Line(from.label, UiFormat.qty(have), UiFormat.qty(have - n), 0));
		if (target == MoveTarget.USED)
		{
			long cost = costOfFirst(lots, n);
			lines.add(new ChangePreview.Line("Profit", null, "-" + UiFormat.gp(cost), -1));
		}
		else
		{
			lines.add(new ChangePreview.Line(target.label, null, "+" + UiFormat.qty(n), 0));
		}
		return new ChangePreview(lines);
	}

	private static long costOfFirst(List<Ledger.OpenUnits> lots, long n)
	{
		long left = n;
		long cost = 0;
		for (Ledger.OpenUnits u : lots)
		{
			if (left <= 0)
			{
				break;
			}
			long q = Math.min(left, u.qty());
			if (u.value() != null && u.qty() > 0)
			{
				cost += u.value() * q / u.qty();
			}
			left -= q;
		}
		return cost;
	}

	@Override
	public ActionResult move(AccountScope scope, String holdingKey, MoveTarget target, long qty, boolean future)
	{
		if (target == MoveTarget.USED)
		{
			return markGone(scope, holdingKey, qty, WriteoffMode.LOSS);
		}
		List<DecisionRecord> ds = perLot(holdingKey, qty, b -> b.op(DecisionOp.MOVE).pool(poolOf(target)));
		return applyAll(holdingKey, ds, "Moved " + UiFormat.qty(qty) + " to " + target.label);
	}

	@Override
	public ActionResult markGone(AccountScope scope, String holdingKey, long qty, WriteoffMode mode)
	{
		List<DecisionRecord> ds = perLot(holdingKey, qty, b -> b.op(DecisionOp.WRITEOFF).writeoffMode(mode));
		return applyAll(holdingKey, ds, "Marked " + UiFormat.qty(qty) + " as gone"
			+ (mode == WriteoffMode.LOSS ? " (counted as a loss)" : ""));
	}

	/** Applies the decisions in order; any failure reverts those already applied. Undo reverts them all. */
	private ActionResult applyAll(String holdingKey, List<DecisionRecord> ds, String message)
	{
		if (ds.isEmpty())
		{
			return ActionResult.failed("Nothing left to change");
		}
		String account = holdingKey.split(":")[0];
		int item = Integer.parseInt(holdingKey.split(":")[1]);
		List<DecisionRecord> applied = new ArrayList<>();
		long delta = 0;
		try
		{
			for (DecisionRecord d : ds)
			{
				Preview p = runtime().engine().apply(account, d, item).join();
				delta += p.getProfitDelta();
				applied.add(d);
			}
		}
		catch (RuntimeException e)
		{
			revert(account, item, applied);
			log.warn("edit failed", e);
			return ActionResult.failed("Couldn't apply that: " + rootMessage(e));
		}
		String m = message + (delta != 0 ? UiFormat.DOT + (delta > 0 ? "+" : "") + UiFormat.gp(delta) : "");
		return ActionResult.done(m, () -> revert(account, item, applied));
	}

	private void revert(String account, int item, List<DecisionRecord> applied)
	{
		for (int i = applied.size() - 1; i >= 0; i--)
		{
			DecisionRecord d = applied.get(i);
			try
			{
				runtime().engine().apply(account, d.toBuilder().revertedAt(runtime().options().now())
					.modifiedAt(runtime().options().now()).build(), item).join();
			}
			catch (RuntimeException e)
			{
				log.warn("undo of {} failed", d.getId(), e);
			}
		}
	}

	private static String rootMessage(Throwable e)
	{
		while (e.getCause() != null)
		{
			e = e.getCause();
		}
		return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
	}

	@Override
	public ActionResult acceptGuess(AccountScope scope, String suggestionKey)
	{
		return ActionResult.failed("Not available yet");
	}

	@Override
	public ActionResult dismiss(AccountScope scope, String suggestionKey)
	{
		return ActionResult.failed("Not available yet");
	}

	@Override
	public ActionResult acceptAllSure(AccountScope scope)
	{
		return ActionResult.failed("Not available yet");
	}

	@Override
	public ActionResult applyChoice(AccountScope scope, String suggestionKey, String choiceId, String input, boolean always)
	{
		return ActionResult.failed("Not available yet");
	}

	/** The transaction a history key names (its id), among the item's saved transactions of the account. */
	private TransactionRecord tx(String account, int itemId, String id)
	{
		for (TransactionRecord x : join(runtime().engine().itemHistory(account, itemId)).getTransactions())
		{
			if (x.getId().equals(id))
			{
				return x;
			}
		}
		return null;
	}

	@Override
	public SwapPreview previewSwap(AccountScope scope, int itemId, String historyKey)
	{
		if (scope.isAll() || !onLedger(scope))
		{
			return null;
		}
		String account = scope.getAccountId();
		TransactionRecord x = tx(account, itemId, historyKey);
		if (x == null || x.getOutputs().isEmpty() || (x.getType() != TxKind.FLIP && x.getType() != TxKind.REVERSE)
			|| x.getMethod() == com.flippingutilities.v2.model.Method.LEGACY)
		{
			return null;
		}
		boolean reverse = x.getType() == TxKind.REVERSE;
		DecisionRecord d = swapDecision(account, x, reverse);
		Preview p;
		try
		{
			p = runtime().engine().preview(account, d, itemId).join();
		}
		catch (RuntimeException e)
		{
			return null;
		}
		com.flippingutilities.v2.model.Leg out = x.getOutputs().get(0);
		long q = Math.max(1, out.qty());
		String sale = UiFormat.qty(out.qty()) + " sold @ " + UiFormat.price(x.getProceeds() == null ? 0 : x.getProceeds() / q);
		String buy = x.getCost() == null ? "" : UiFormat.price(x.getCost() / q);
		List<ChangePreview.Line> lines = new ArrayList<>();
		long profitNow = x.getProfit() == null ? 0 : x.getProfit();
		lines.add(new ChangePreview.Line("Profit of this sale", UiFormat.gp(profitNow), UiFormat.gp(profitNow + p.getProfitDelta()),
			Long.signum(p.getProfitDelta())));
		return new SwapPreview(historyKey, sale, reverse, buy, Collections.emptyList(), MoveTarget.KEPT, new ChangePreview(lines));
	}

	private DecisionRecord swapDecision(String account, TransactionRecord x, boolean reverseNow)
	{
		com.flippingutilities.v2.model.Leg out = x.getOutputs().get(0);
		return DecisionRecord.builder().id(UUID.randomUUID().toString()).account(account).type(DecisionType.EDIT)
			.op(reverseNow ? DecisionOp.SWAP_REGULAR : DecisionOp.SWAP_REVERSE).ref(out.getRef()).from(out.getFrom())
			.to(out.getTo()).madeAt(runtime().options().now()).origin(Origin.USER).build();
	}

	@Override
	public ActionResult applySwap(AccountScope scope, int itemId, String historyKey, int laterBuyIndex)
	{
		if (scope.isAll())
		{
			return ActionResult.failed("Pick one account first");
		}
		String account = scope.getAccountId();
		TransactionRecord x = tx(account, itemId, historyKey);
		if (x == null || x.getOutputs().isEmpty())
		{
			return ActionResult.failed("That sale changed meanwhile");
		}
		DecisionRecord d = swapDecision(account, x, x.getType() == TxKind.REVERSE);
		return applyAll(account + ":" + itemId, Collections.singletonList(d), "Pairing changed");
	}

	// ================================================================== MigrationSource

	@Override
	public FirstRunState firstRun(AccountScope scope)
	{
		if (runtimes.get() == null)
		{
			return FirstRunState.NONE;
		}
		FirstRunState s = firstRunNoNotices(scope);
		List<FirstRunState.Notice> notices = new ArrayList<>();
		for (V2Runtime.Notice n : runtime().notices())
		{
			if (!scope.isAll() && !n.getAccountHash().equals(scope.getAccountId()))
			{
				continue;
			}
			FirstRunState.Notice.Kind kind;
			switch (n.getKind())
			{
				case FOLLOWER:
					kind = FirstRunState.Notice.Kind.OTHER_CLIENT;
					break;
				case WRITE_FAILING:
					kind = FirstRunState.Notice.Kind.SAVE_FAILING;
					break;
				case NEWER_VERSION:
					kind = FirstRunState.Notice.Kind.NEWER_VERSION;
					break;
				case ONE_X_SAVED:
					kind = FirstRunState.Notice.Kind.ONE_X_SAVED;
					break;
				case ONE_X_FILE_SHRANK:
					kind = FirstRunState.Notice.Kind.ONE_X_FILE_SHRANK;
					break;
				default:
					kind = FirstRunState.Notice.Kind.DELETIONS_PENDING;
					break;
			}
			notices.add(new FirstRunState.Notice(kind, n.getAccountHash(), n.getDisplayName(), n.getCount(), n.getDetail()));
		}
		return notices.isEmpty() ? s : s.withNotices(notices);
	}

	@Override
	public ActionResult resolveDeletions(String accountId, boolean apply)
	{
		if (runtimes.get() == null || accountId == null)
		{
			return ActionResult.failed("Nothing to decide");
		}
		int n = runtime().resolvePendingDeletions(accountId, apply).join();
		if (n == 0)
		{
			return ActionResult.failed("Nothing to decide");
		}
		return ActionResult.done(apply ? "Deleted " + n + " trade" + (n == 1 ? "" : "s") + " (a backup was saved first)"
			: "Kept " + n + " trade" + (n == 1 ? "" : "s") + " in 2.0", null);
	}

	@Override
	public ActionResult writeV1Copy(String accountId)
	{
		if (runtimes.get() == null || accountId == null)
		{
			return ActionResult.failed("Not available");
		}
		V2Runtime.V1CopyResult r = runtime().writeV1Copy(accountId).join();
		if (r.getWritten() == 0)
		{
			return ActionResult.failed(r.getSkipped().isEmpty() ? "Nothing was written" : r.getSkipped().get(0));
		}
		return ActionResult.done("Your 2.0 trades are in the 1.x file", null);
	}

	@Override
	public ActionResult restoreV1File(String accountId)
	{
		if (runtimes.get() == null || accountId == null)
		{
			return ActionResult.failed("Not available");
		}
		try
		{
			runtime().putV1Back(accountId).join();
		}
		catch (java.util.concurrent.CompletionException e)
		{
			return ActionResult.failed(e.getCause() == null || e.getCause().getMessage() == null ? "Couldn't restore it"
				: e.getCause().getMessage());
		}
		return ActionResult.done("The 1.x file is back", null);
	}

	@Override
	public ActionResult dismissV1Notice(String accountId)
	{
		if (runtimes.get() == null || accountId == null)
		{
			return ActionResult.failed("Not available");
		}
		runtime().dismissV1Notice(accountId).join();
		return ActionResult.done("OK. Settings › Data can still write them later", null);
	}

	@Override
	public com.flippingutilities.v2.ui.model.DeletionReview reviewDeletions(String accountId)
	{
		if (runtimes.get() == null || accountId == null)
		{
			return null;
		}
		V2Runtime.PendingDeletions p = runtime().pendingDeletions(accountId).join();
		if (p.getTrades().isEmpty())
		{
			return null;
		}
		List<com.flippingutilities.v2.ui.model.DeletionReview.Row> rows = new ArrayList<>();
		for (com.flippingutilities.v2.model.TradeRecord t : p.getTrades())
		{
			rows.add(new com.flippingutilities.v2.ui.model.DeletionReview.Row(t.getId(), name(t.getItemId()), t.isBuy(),
				t.getFilledQty(), t.getSpent(), t.getUpdatedAt(),
				p.getUses().getOrDefault(t.getId(), java.util.Collections.emptyList())));
		}
		String name = accountId;
		for (V2Runtime.Notice n : runtime().notices())
		{
			if (accountId.equals(n.getAccountHash()) && n.getDisplayName() != null)
			{
				name = n.getDisplayName();
			}
		}
		return new com.flippingutilities.v2.ui.model.DeletionReview(accountId, name, rows, p.getProfit());
	}

	@Override
	public ActionResult resolveDeletions(String accountId, Set<String> delete)
	{
		if (runtimes.get() == null || accountId == null)
		{
			return ActionResult.failed("Nothing to decide");
		}
		int[] n = runtime().resolvePendingDeletions(accountId, delete).join();
		if (n[0] + n[1] == 0)
		{
			return ActionResult.failed("Nothing to decide");
		}
		String del = n[0] == 0 ? "" : "Deleted " + n[0] + " trade" + (n[0] == 1 ? "" : "s") + " (a backup was saved first)";
		String kept = n[1] == 0 ? "" : (n[0] == 0 ? "Kept " : "; kept ") + n[1] + " in 2.0";
		return ActionResult.done(del + kept, null);
	}

	private FirstRunState firstRunNoNotices(AccountScope scope)
	{
		boolean whatsNew = !host.whatsNewSeen();
		MigrationStatus s = scope.isAll() ? null : statusFor(scope.getAccountId());
		if (scope.isAll())
		{
			// the banner of "All accounts" sums the upgraded, unconfirmed accounts
			long v1 = 0;
			long v2 = 0;
			boolean anyUnconfirmed = false;
			boolean large = false;
			for (MigrationStatus m : runtime().statuses().values())
			{
				if (m.getState() == MigrationStatus.State.MIGRATED)
				{
					anyUnconfirmed = true;
					v1 += m.getV1AllTime();
					v2 += m.getV2AllTime();
					large |= m.isLarge();
				}
			}
			return new FirstRunState(whatsNew, anyUnconfirmed ? new FirstRunState.Banner(v1, v2, large) : null);
		}
		if (s != null && ((s.getState() == MigrationStatus.State.WIZARD && s.getPreview() != null)
			|| s.getState() == MigrationStatus.State.FAILED))
		{
			boolean failed = s.getState() == MigrationStatus.State.FAILED;
			int orders = s.getPreview() == null ? 0 : s.getPreview().getOrders();
			return new FirstRunState(false, null, new FirstRunState.Setup(s.getDisplayName(), orders, 0, failed, s.getError(),
				s.getDetails()));
		}
		if (s == null || s.getState() != MigrationStatus.State.MIGRATED)
		{
			return new FirstRunState(whatsNew && s != null && s.isUpgraded(), null);
		}
		return new FirstRunState(whatsNew, new FirstRunState.Banner(s.getV1AllTime(), s.getV2AllTime(), s.isLarge()));
	}

	/**
	 * The upgrade status of an account in view: by hash, else by its display name (a v1 file whose account id 2.0
	 * couldn't read waits under its name while 1.x already knows the hash).
	 */
	private MigrationStatus statusFor(String accountId)
	{
		MigrationStatus s = runtime().statusOf(accountId);
		if (s != null)
		{
			return s;
		}
		for (AccountRef a : directory.accounts())
		{
			if (a.getId().equals(accountId))
			{
				return runtime().statusOf(a.getDisplayName());
			}
		}
		return null;
	}

	@Override
	public ActionResult retry(AccountScope scope)
	{
		MigrationStatus s = scope.isAll() || runtimes.get() == null ? null : statusFor(scope.getAccountId());
		if (s == null || s.getState() != MigrationStatus.State.FAILED)
		{
			return ActionResult.failed("Nothing to retry");
		}
		runtime().retry(s.getV1File());
		return ActionResult.done("Building the ledger again", null);
	}

	@Override
	public ActionResult confirm(AccountScope scope)
	{
		if (runtimes.get() == null)
		{
			return ActionResult.failed("Nothing to confirm");
		}
		int n = runtime().confirm(scope.isAll() ? null : scope.getAccountId()).join();
		if (n == 0)
		{
			return ActionResult.failed("Nothing to confirm");
		}
		return ActionResult.done(n == 1 ? "Thanks" : "Thanks: " + n + " accounts confirmed", null);
	}
}
