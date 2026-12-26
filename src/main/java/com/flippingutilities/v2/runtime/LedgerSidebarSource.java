package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.Ledger;
import com.flippingutilities.v2.ledger.LedgerPosition;
import com.flippingutilities.v2.ledger.LedgerSnapshot;
import com.flippingutilities.v2.ledger.PeriodTotals;
import com.flippingutilities.v2.ledger.TimeSpan;
import com.flippingutilities.v2.live.LimitInfo;
import com.flippingutilities.v2.live.LiveSnapshot;
import com.flippingutilities.v2.live.LiveSnapshotProvider;
import com.flippingutilities.v2.recipes.CatalogRecipe;
import com.flippingutilities.v2.ui.model.LiveSource;
import com.flippingutilities.v2.ui.model.SessionStrip;
import com.flippingutilities.v2.ui.model.SlotRow;
import com.flippingutilities.v2.ui.model.TradeChoice;
import com.flippingutilities.v2.ui.model.TradeSnapshot;
import com.flippingutilities.v2.ui.model.WatchRow;
import com.flippingutilities.v2.live.MarketPrices;
import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.migration.MigrationPolicy;
import com.flippingutilities.v2.live.Stock;
import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.WriteoffMode;
import com.flippingutilities.v2.ui.UiFormat;
import com.flippingutilities.v2.ui.model.AccountRef;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.ChangePreview;
import com.flippingutilities.v2.ui.model.FirstRunState;
import com.flippingutilities.v2.ui.model.HoldingsSnapshot;
import com.flippingutilities.v2.ui.model.ItemPageSnapshot;
import com.flippingutilities.v2.ui.model.ItemQuery;
import com.flippingutilities.v2.ui.model.LedgerSource;
import com.flippingutilities.v2.ui.model.MigrationSource;
import com.flippingutilities.v2.ui.model.MoveTarget;
import com.flippingutilities.v2.ui.model.Period;
import com.flippingutilities.v2.ui.model.ProfitSnapshot;
import com.flippingutilities.v2.ui.model.SearchHit;
import com.flippingutilities.v2.ui.model.SidebarActions;
import com.flippingutilities.v2.ui.model.SwapPreview;
import java.time.LocalDate;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import lombok.Value;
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

		/** What goes to osrs.cloud now, or null when nothing does. */
		default FirstRunState.Sends sends()
		{
			return null;
		}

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

		/** The recipes that make an item, the user's own first. */
		default List<CatalogRecipe> recipesFor(int itemId)
		{
			return Collections.emptyList();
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
		this.sales = new SaleEdits(runtimes, host::zone, edits, this::name, host::recipesFor);
		this.holdings = new Holdings(runtimes, this::name);
		this.pages = new ItemPages(runtimes, host::zone, edits, this::name, id -> !host.recipesFor(id).isEmpty());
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

	/** 2.0 starts: which histories there are isn't known yet. */
	private boolean opening()
	{
		V2Runtime runtime = runtimes.get();
		return runtime != null && !runtime.ready().isDone();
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
			slots.add(isLive ? SlotRow.of(snap.slot(i), nowMs, host.idleMs()) : SlotRow.empty(i));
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
		return new TradeSnapshot(strip, slots, watchlist(r, accts, snap, nowMs), isLive, opening());
	}

	/** The session's sales its profit leaves out: those without a buy, and those with one at an unknown price. */
	private static int notCounted(V2Runtime r, LiveSnapshot snap)
	{
		int unknown = snap.getSession().getMissingBuys();
		if (r == null || snap.getSession().getStartMs() <= 0)
		{
			return unknown;
		}
		int missing = join(r.salesMissingBuys(snap.getAccountId(), snap.getSession().getStartMs(), Long.MAX_VALUE));
		return missing < 0 ? missing : missing + unknown;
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
			Stock held = Stock.toFlip(ledger, accts, id);
			long lastAt = 0;
			TransactionRecord last = null;
			for (String a : accts)
			{
				com.flippingutilities.v2.ledger.LastPrices t = join(r.lastPrices(a, id));
				lastAt = Math.max(lastAt, t.lastAt());
				TransactionRecord flip = t.getLastFlip();
				last = flip == null || (last != null && last.getClosedAt() > flip.getClosedAt()) ? last : flip;
			}
			MarketPrices m = snap.market(id);
			LimitInfo limit = snap.limit(id);
			out.add(WatchRow.builder().itemId(id).itemName(name(id)).starred(starred.contains(id))
				.margin(m == null ? null : m.marginAfterTax(nowMs))
				.held(held.getQty())
				.limitUsed(limitUsed(limit, nowMs))
				.limit(limitSize(limit, id))
				.limitResetAt(limit == null ? null : limit.getResetAt())
				.wikiBuy(m == null || !m.hasLow() ? null : m.getLow())
				.wikiSell(m == null || !m.hasHigh() ? null : m.getHigh())
				.pricesAt(m == null || !m.hasLow() || !m.hasHigh() || Math.min(m.getLowTime(), m.getHighTime()) <= 0 ? null
					: Long.valueOf(Math.min(m.getLowTime(), m.getHighTime()) * 1000))
				.avgCost(held.average())
				.breakEven(held.breakEven(id, nowMs))
				.ifSoldNow(held.gain(snap, id, nowMs))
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

	@Override
	public ProfitSnapshot profit(AccountScope scope, Period period, long nowMs)
	{
		Set<String> accts = accounts(scope);
		if (accts.isEmpty())
		{
			return ProfitSnapshot.builder().period(period).ready(false).build();
		}
		return new ProfitReport(runtime(), oldTotals, host, scope, accts).of(period, nowMs, sessionStartMs(scope), live.current(),
			holdings(scope, nowMs), accountNames(), this::name);
	}

	/** What was read of old months for the Profit tab, while it holds. */
	private final OldTotals oldTotals = new OldTotals();

	@Override
	public HoldingsSnapshot holdings(AccountScope scope, long nowMs)
	{
		Set<String> accts = accounts(scope);
		return accts.isEmpty() ? HoldingsSnapshot.NOT_READY : holdings.of(accts, accountNames(), live.current(), nowMs);
	}

	@Override
	public ItemPageSnapshot item(AccountScope scope, int itemId, ItemQuery query, long nowMs)
	{
		ItemPageSnapshot.ItemPageSnapshotBuilder out = ItemPageSnapshot.builder().itemId(itemId).itemName(name(itemId)).period(query.getPeriod())
			.starred(starred(scope, itemId));
		LiveSnapshot live = this.live.current();
		LimitInfo limit = live == null ? null : live.limit(itemId);
		out.limit(limitSize(limit, itemId));
		if (live != null && live.getAccountId() != null && scope.covers(live.getAccountId()))
		{
			// what is used is the playing account's, whoever else is shown
			out.limitUsed(limitUsed(limit, nowMs)).limitResetAt(limit == null ? null : limit.getResetAt())
				.limitPlayer(scope.isAll() ? accountNames().get(live.getAccountId()) : null);
		}
		if (!onLedger(scope))
		{
			return out.build();
		}
		Map<String, String> names = accountNames();
		Map<String, String> shown = new LinkedHashMap<>();
		Map<String, Long> hidden = new HashMap<>();
		for (String a : accounts(scope))
		{
			shown.put(a, names.get(a));
			Long before = host.hiddenBefore(a);
			if (before != null)
			{
				hidden.put(a, before);
			}
		}
		// each account hides its own; the page begins where the first of them does
		Long first = hidden.size() < shown.size() || hidden.isEmpty() ? null : Collections.min(hidden.values());
		pages.fill(out, shown, itemId, hidden, query, query.getPeriod().resolve(nowMs, host.zone(), sessionStartMs(scope), first), nowMs);
		LedgerSnapshot snap = runtime().snapshot();
		Map<MoveTarget, Long> byType = new EnumMap<>(MoveTarget.class);
		for (String a : shown.keySet())
		{
			LedgerPosition p = snap.position(a, itemId);
			for (Ledger.OpenUnits u : p == null ? Collections.<Ledger.OpenUnits>emptyList() : p.getOpenLots())
			{
				byType.merge(Holdings.typeOf(u.pool), u.qty(), Long::sum);
			}
		}
		Stock held = Stock.toFlip(snap, shown.keySet(), itemId);
		out.held(held.getQty()).heldByType(byType).avgCost(held.average()).breakEven(held.breakEven(itemId, nowMs))
			.ifSoldNow(held.gain(live, itemId, nowMs));
		return out.build();
	}

	/** {@link #traded} at a ledger generation: the search asks per keystroke. */
	@Value
	private static class Traded
	{
		long generation;
		Map<Long, Set<String>> accounts;
		List<SearchHit> items;
	}

	private volatile Traded traded;

	@Override
	public List<SearchHit> traded(AccountScope scope)
	{
		Set<String> accts = accounts(scope);
		if (accts.isEmpty())
		{
			return Collections.emptyList();
		}
		V2Runtime r = runtime();
		LedgerSnapshot snap = r.snapshot();
		Map<Long, Set<String>> shown = OldTotals.byCutOff(host, accts);
		Traded known = traded;
		if (known != null && known.generation == snap.getGeneration() && known.accounts.equals(shown))
		{
			return known.items;
		}
		Map<Integer, Long> held = new HashMap<>();
		for (String a : accts)
		{
			snap.getActivity().getOrDefault(a, Collections.emptyMap()).forEach((item, act) ->
			{
				if (act[LedgerSnapshot.ACT_COUNT] > 0)
				{
					held.merge(item, 0L, Long::sum);
				}
			});
			snap.getPositions().getOrDefault(a, Collections.emptyMap()).forEach((item, p) ->
				held.merge(item, p.getOpenLots().stream().mapToLong(Ledger.OpenUnits::qty).sum(), Long::sum));
		}
		Map<Integer, PeriodTotals.Row> made = oldTotals.since(r.engine(), Collections.singletonList(new TimeSpan(0, Long.MAX_VALUE)), shown)
			.get(0).getByItem();
		List<SearchHit> items = new ArrayList<>();
		held.forEach((item, qty) -> items.add(new SearchHit(item, name(item), true, qty,
			made.containsKey(item) ? Long.valueOf(made.get(item).getProfit()) : null)));
		traded = new Traded(snap.getGeneration(), shown, Collections.unmodifiableList(items));
		return items;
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
	private final SaleEdits sales;
	private final ItemPages pages;
	private final Holdings holdings;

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

	@Override
	public ActionResult move(AccountScope scope, String holdingKey, MoveTarget target, long qty, boolean future)
	{
		return holdings.move(holdingKey, target, qty, future);
	}

	@Override
	public ActionResult markGone(AccountScope scope, String holdingKey, long qty, WriteoffMode mode)
	{
		return holdings.gone(holdingKey, qty, mode);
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

	@Override
	public SwapPreview previewSwap(AccountScope scope, int itemId, String historyKey)
	{
		return historyKey == null || !onLedger(scope) ? null : sales.previewSwap(accounts(scope), itemId, historyKey);
	}

	@Override
	public ActionResult applySwap(AccountScope scope, int itemId, String historyKey)
	{
		return sales.swap(accounts(scope), itemId, historyKey);
	}

	@Override
	public List<TradeChoice> recipesOf(AccountScope scope, int itemId, String historyKey)
	{
		return historyKey == null || !onLedger(scope) ? Collections.emptyList() : sales.recipes(accounts(scope), itemId, historyKey);
	}

	@Override
	public ChangePreview previewMakeFrom(int itemId, String choiceKey)
	{
		return sales.previewRecipe(itemId, choiceKey);
	}

	@Override
	public ActionResult makeFrom(int itemId, String choiceKey)
	{
		return sales.makeFrom(itemId, choiceKey);
	}

	// ================================================================== MigrationSource

	@Override
	public FirstRunState firstRun(AccountScope scope)
	{
		if (runtimes.get() == null)
		{
			return FirstRunState.NONE;
		}
		Collection<MigrationStatus> all = runtime().statuses().values(); // once: progress moves between two looks
		MigrationStatus scoped = scope.isAll() ? null : statusFor(scope.getAccountId(), all);
		List<FirstRunState.Upgrade> mine = new ArrayList<>();
		List<FirstRunState.Upgrade> waiting = new ArrayList<>();
		for (MigrationStatus m : all)
		{
			// without a file there is nothing of 1.x to tell about
			FirstRunState.Upgrade u = m.getV1File() == null || runtime().isOthersHistory(m.getV1File()) ? null : upgrade(m);
			// (by its file: its progress can have moved since)
			if (u != null && (scope.isAll() || scoped != null && m.getV1File().equals(scoped.getV1File())))
			{
				mine.add(u);
			}
			else if (u != null && u.getState() == FirstRunState.Upgrade.State.WAITING)
			{
				waiting.add(u);
			}
		}
		Comparator<FirstRunState.Upgrade> biggest = Comparator.comparingInt(FirstRunState.Upgrade::getOffers).reversed()
			.thenComparing(FirstRunState.Upgrade::getDisplayName, String.CASE_INSENSITIVE_ORDER);
		mine.sort(biggest);
		waiting.sort(biggest);
		return new FirstRunState(!opening() || !all.isEmpty(), !host.whatsNewSeen(), mine, waiting, host.sends(), notices(scope));
	}

	/** One file's upgrade as the player sees it; null while its account's figures are compared or rebuilt. */
	private FirstRunState.Upgrade upgrade(MigrationStatus m)
	{
		boolean loggedIn = m.getAccountHash() != null || m.getDisplayName() != null && m.getDisplayName().equalsIgnoreCase(runtime().loggedInName());
		FirstRunState.Upgrade.State state;
		switch (m.getState())
		{
			case QUEUED:
			case WAITING:
			case RUNNING:
				if (m.isOpen())
				{
					return null;
				}
				// read before the login too, but what the player waits for is the login
				state = loggedIn ? FirstRunState.Upgrade.State.LOADING : FirstRunState.Upgrade.State.WAITING;
				break;
			case MIGRATED:
			case CONFIRMED:
				state = FirstRunState.Upgrade.State.LOADED;
				break;
			case FAILED:
				state = FirstRunState.Upgrade.State.FAILED;
				break;
			default:
				return null;
		}
		MigrationStatus.Found f = m.getFound();
		return FirstRunState.Upgrade.builder().state(state).accountId(m.getAccountHash() == null ? m.getDisplayName() : m.getAccountHash())
			.displayName(m.getDisplayName() == null ? m.getV1File() : m.getDisplayName()).oldName(m.getTakenFrom()).offers(f == null ? 0 : f.getOffers())
			.sinceYear(f == null || f.getSince() == 0 ? 0 : Instant.ofEpochMilli(f.getSince()).atZone(host.zone()).getYear())
			.backupOf(m.getBackupAt() == 0 ? null : UiFormat.date(m.getBackupAt(), host.zone()))
			.v1AllTime(m.getV1AllTime()).v2AllTime(m.getV2AllTime()).kept(m.getMode() == MigrationMode.HYBRID)
			.confirmed(m.getState() == MigrationStatus.State.CONFIRMED).progress(progress(m))
			.addingUp(m.getState() == MigrationStatus.State.RUNNING && m.getProgress() > 0 && m.getTotal() > 0 && m.getDone() >= m.getTotal()).error(m.getError()).details(m.getDetails()).build();
	}

	/** A big history is counted first and then written: the count is the first half, unless it was done before the login. */
	private static double progress(MigrationStatus m)
	{
		if (m.getState() != MigrationStatus.State.RUNNING || m.getTotal() == 0)
		{
			return -1;
		}
		if (m.getProgress() < 0)
		{
			return Math.min(1, (double) m.getDone() / m.getTotal()) / 2;
		}
		boolean once = m.getMode() != null || MigrationPolicy.small((int) m.getTotal());
		return once || m.getProgress() == 0 ? m.getProgress() : (1 + m.getProgress()) / 2;
	}

	private List<FirstRunState.Notice> notices(AccountScope scope)
	{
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
				case CHOICES_LOST:
					kind = FirstRunState.Notice.Kind.CHOICES_LOST;
					break;
				case NOT_CALCULATED:
					kind = FirstRunState.Notice.Kind.NOT_CALCULATED;
					break;
				case HISTORY_ELSEWHERE:
					kind = FirstRunState.Notice.Kind.HISTORY_ELSEWHERE;
					break;
				default:
					kind = FirstRunState.Notice.Kind.DELETIONS_PENDING;
					break;
			}
			notices.add(new FirstRunState.Notice(kind, n.getAccountHash(), n.getDisplayName(), n.getCount(), n.getDetail()));
		}
		return notices;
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

	/**
	 * The upgrade status of an account in view: by hash, else by its display name (a v1 file whose account id 2.0
	 * couldn't read waits under its name while 1.x already knows the hash).
	 */
	private MigrationStatus statusFor(String accountId, Collection<MigrationStatus> all)
	{
		MigrationStatus s = V2Runtime.statusOf(accountId, all);
		if (s != null)
		{
			return s;
		}
		for (AccountRef a : directory.accounts())
		{
			if (a.getId().equals(accountId))
			{
				return V2Runtime.statusOf(a.getDisplayName(), all);
			}
		}
		return null;
	}

	@Override
	public ActionResult retry(String accountId)
	{
		MigrationStatus s = accountId == null || runtimes.get() == null ? null : statusFor(accountId, runtime().statuses().values());
		if (s == null || s.getState() != MigrationStatus.State.FAILED)
		{
			return ActionResult.failed("Nothing to retry");
		}
		runtime().retry(s.getV1File());
		return ActionResult.done("Trying again", null);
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
		return ActionResult.done("Compare with 1.x any time: Settings, Backup and data", null);
	}
}
