package com.flippingutilities.v2.ui.v1;

import com.flippingutilities.flips.ComputedFlip;
import com.flippingutilities.flips.FlipAlgorithm;
import com.flippingutilities.flips.FlipCalculator;
import com.flippingutilities.flips.FlipReport;
import com.flippingutilities.flips.UnmatchedSale;
import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.FlippingItem;
import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.sync.Trade;
import com.flippingutilities.sync.TradeMapper;
import com.flippingutilities.v2.live.LimitInfo;
import com.flippingutilities.v2.live.LiveSnapshot;
import com.flippingutilities.v2.live.MarketPrices;
import com.flippingutilities.v2.live.OpenLotReplay;
import com.flippingutilities.v2.live.Position;
import com.flippingutilities.v2.live.SlotView;
import com.flippingutilities.v2.model.WriteoffMode;
import com.flippingutilities.v2.storage.StarStore;
import com.flippingutilities.v2.ui.UiFormat;
import com.flippingutilities.v2.ui.model.AccountRef;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.ChangePreview;
import com.flippingutilities.v2.ui.model.DayBar;
import com.flippingutilities.v2.ui.model.HistoryEntry;
import com.flippingutilities.v2.ui.model.HistoryKind;
import com.flippingutilities.v2.ui.model.HoldingBuy;
import com.flippingutilities.v2.ui.model.HoldingRow;
import com.flippingutilities.v2.ui.model.HoldingsSnapshot;
import com.flippingutilities.v2.ui.model.ItemPageSnapshot;
import com.flippingutilities.v2.ui.model.ItemQuery;
import com.flippingutilities.v2.ui.model.LedgerSource;
import com.flippingutilities.v2.ui.model.LiveSource;
import com.flippingutilities.v2.ui.model.MoveTarget;
import com.flippingutilities.v2.ui.model.Period;
import com.flippingutilities.v2.ui.model.ProfitRow;
import com.flippingutilities.v2.ui.model.ProfitSnapshot;
import com.flippingutilities.v2.ui.model.SearchHit;
import com.flippingutilities.v2.ui.model.SessionStrip;
import com.flippingutilities.v2.ui.model.SidebarActions;
import com.flippingutilities.v2.ui.model.SlotRow;
import com.flippingutilities.v2.ui.model.SlotState;
import com.flippingutilities.v2.ui.model.SwapPreview;
import com.flippingutilities.v2.ui.model.TradeSnapshot;
import com.flippingutilities.v2.ui.model.WatchRow;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.ConcurrentModificationException;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;

/**
 * Feeds the 2.0 sidebar from today's data until W2's ledger exists: the 1.x account files (trades per item) for
 * history, profit and search, and W11's {@link LiveSnapshot} for slots, positions, limits and prices.
 * <p>
 * Profit is FIFO v2 over each account's trades ({@link FlipCalculator}), computed once per data change and cached.
 * Everything here is "Flip stock": the 1.x data has no types, so Move to…, Mark as gone, Unresolved and Change
 * pairing are not offered ({@link #supports}). Hide history before… is a view filter kept by the host.
 * <p>
 * Threading: called on the sidebar worker thread. The 1.x lists are mutated on the client thread, so reads copy them
 * and retry once on a concurrent modification.
 */
@Slf4j
public class V1SidebarSource implements LiveSource, LedgerSource, SidebarActions
{
	private static final long DAY = 86_400_000L;
	private static final int WATCH_RECENT = 8;
	private static final int MAX_BARS = 30;

	/** What this adapter needs from the plugin. */
	public interface Host
	{
		/** Every account's 1.x data by display name. */
		Map<String, AccountData> accounts();

		/** Display name of the logged-in account, or null. */
		String loggedInAccount();

		/** W11's live snapshot (slots, positions by account id, limits, prices). */
		LiveSnapshot live();

		/** Idle threshold for slot states (W11 config). */
		long idleMs();

		/** After a 1.x edit (reset session): marks the account file dirty. */
		void markChanged(String displayName);

		/** The stars of the loaded history folder, or null before it is loaded. */
		StarStore stars();

		/** The account id {@link #stars} knows an account under: its hash, also while only its 1.x name is known here. */
		String starAccount(String accountId);

		/** A star was set or removed here (the 1.x copies follow, for the Classic sidebar). */
		void starsChanged();

		/** "Hide history before…" per account id (null = show everything). */
		Long hiddenBefore(String accountId);

		void setHiddenBefore(String accountId, Long ms);

		/** "osrs" / "osrs-hc", for trade ids; may be null. */
		String game();

		ZoneId zone();
	}

	private final Host host;
	private final LongSupplier clock;
	private final Map<String, Cached> cache = new HashMap<>();
	/**
	 * The last account map copied without a concurrent modification. The 1.x map is a plain HashMap the client thread
	 * changes; when a copy keeps colliding with a write, the sidebar shows this one instead of no accounts at all.
	 */
	private volatile Map<String, AccountData> lastAccounts = Collections.emptyMap();

	public V1SidebarSource(Host host, LongSupplier clock)
	{
		this.host = host;
		this.clock = clock;
	}

	/** One account: its ids, its items and the flips computed from them. */
	private static final class Account
	{
		final String id;
		final String name;
		final AccountData data;
		final List<FlippingItem> items;

		Account(String id, String name, AccountData data, List<FlippingItem> items)
		{
			this.id = id;
			this.name = name;
			this.data = data;
			this.items = items;
		}
	}

	private static final class Cached
	{
		final long fingerprint;
		final FlipReport report;

		Cached(long fingerprint, FlipReport report)
		{
			this.fingerprint = fingerprint;
			this.report = report;
		}
	}

	/**
	 * O(accounts): changes when any account gains offers or is modified. Cheap enough for 1 Hz polling. Runs on the
	 * EDT, so it iterates a copy, never the client thread's live map.
	 */
	public long version()
	{
		StarStore stars = host.stars();
		long v = (host.live().getGeneration() * 31 + (stars == null ? 0 : stars.version())) * 31;
		for (Map.Entry<String, AccountData> e : snapshotAccounts().entrySet())
		{
			AccountData d = e.getValue();
			v = v * 31 + e.getKey().hashCode();
			v = v * 31 + d.getTrades().size();
			v = v * 31 + (d.getLastModifiedAt() == null ? 0 : d.getLastModifiedAt().toEpochMilli());
			v = v * 31 + (d.getSessionStartTime() == null ? 0 : d.getSessionStartTime().toEpochMilli());
		}
		return v;
	}

	// ---- accounts --------------------------------------------------------------------------------------------

	private static String idOf(String name, AccountData d)
	{
		return d.getAccountId() == null ? name : d.getAccountId();
	}

	/** Accounts keyed by account hash; display names that share a hash are its former names. */
	@Override
	public List<AccountRef> accounts()
	{
		String loggedIn = host.loggedInAccount();
		Map<String, List<Map.Entry<String, AccountData>>> byId = new LinkedHashMap<>();
		for (Map.Entry<String, AccountData> e : snapshotAccounts().entrySet())
		{
			byId.computeIfAbsent(idOf(e.getKey(), e.getValue()), k -> new ArrayList<>()).add(e);
		}
		List<AccountRef> out = new ArrayList<>();
		for (Map.Entry<String, List<Map.Entry<String, AccountData>>> e : byId.entrySet())
		{
			List<Map.Entry<String, AccountData>> names = new ArrayList<>(e.getValue());
			names.sort(Comparator.comparing((Map.Entry<String, AccountData> n) -> n.getKey().equals(loggedIn))
				.thenComparing(n -> n.getValue().getLastModifiedAt() == null ? Instant.EPOCH : n.getValue().getLastModifiedAt())
				.reversed());
			List<String> former = names.stream().skip(1).map(Map.Entry::getKey).collect(Collectors.toList());
			boolean in = names.stream().anyMatch(n -> n.getKey().equals(loggedIn));
			out.add(new AccountRef(e.getKey(), names.get(0).getKey(), former, in));
		}
		out.sort(Comparator.comparing(AccountRef::isLoggedIn).reversed().thenComparing(a -> a.getDisplayName().toLowerCase(Locale.ROOT)));
		return out;
	}

	private Map<String, AccountData> snapshotAccounts()
	{
		Map<String, AccountData> accounts = host.accounts();
		for (int attempt = 0; attempt < 3; attempt++)
		{
			try
			{
				Map<String, AccountData> copy = Collections.unmodifiableMap(new LinkedHashMap<>(accounts));
				lastAccounts = copy;
				return copy;
			}
			catch (ConcurrentModificationException e)
			{
				// the client thread is adding or removing an account right now: try again
			}
		}
		return lastAccounts;
	}

	private List<Account> inScope(AccountScope scope)
	{
		List<Account> out = new ArrayList<>();
		for (Map.Entry<String, AccountData> e : snapshotAccounts().entrySet())
		{
			String id = idOf(e.getKey(), e.getValue());
			if (scope.covers(id))
			{
				out.add(new Account(id, e.getKey(), e.getValue(), copy(e.getValue().getTrades())));
			}
		}
		return out;
	}

	private static <T> List<T> copy(List<T> list)
	{
		for (int attempt = 0; ; attempt++)
		{
			try
			{
				return new ArrayList<>(list);
			}
			catch (ConcurrentModificationException e)
			{
				if (attempt > 0)
				{
					return Collections.emptyList();
				}
			}
		}
	}

	private static List<OfferEvent> offers(FlippingItem item)
	{
		for (int attempt = 0; ; attempt++)
		{
			try
			{
				return item.getIntervalHistory(Instant.EPOCH);
			}
			catch (ConcurrentModificationException e)
			{
				if (attempt > 0)
				{
					return Collections.emptyList();
				}
			}
		}
	}

	private FlipReport report(Account a)
	{
		long fp = a.items.size();
		for (FlippingItem i : a.items)
		{
			fp = fp * 31 + i.getItemId();
			fp = fp * 31 + offers(i).size();
		}
		fp = fp * 31 + (a.data.getLastModifiedAt() == null ? 0 : a.data.getLastModifiedAt().toEpochMilli());
		synchronized (cache)
		{
			Cached c = cache.get(a.name);
			if (c != null && c.fingerprint == fp)
			{
				return c.report;
			}
		}
		List<Trade> trades = new ArrayList<>();
		for (FlippingItem i : a.items)
		{
			for (OfferEvent o : offers(i))
			{
				if (o.getCurrentQuantityInTrade() > 0)
				{
					trades.add(TradeMapper.toTrade(o, a.id, host.game()));
				}
			}
		}
		FlipReport r = FlipCalculator.compute(FlipAlgorithm.FIFO_V2, null, trades);
		synchronized (cache)
		{
			cache.put(a.name, new Cached(fp, r));
		}
		return r;
	}

	private Map<Integer, String> names(List<Account> accounts)
	{
		Map<Integer, String> names = new HashMap<>();
		for (Account a : accounts)
		{
			for (FlippingItem i : a.items)
			{
				names.putIfAbsent(i.getItemId(), i.getItemName());
			}
		}
		return names;
	}

	@Override
	public long sessionStartMs(AccountScope scope)
	{
		long start = Long.MAX_VALUE;
		for (Account a : inScope(scope))
		{
			if (a.data.getSessionStartTime() != null)
			{
				start = Math.min(start, a.data.getSessionStartTime().toEpochMilli());
			}
		}
		return start == Long.MAX_VALUE ? clock.getAsLong() : start;
	}

	/** Each account's stars by {@link Host#starAccount}: 2.0's own, or the 1.x copy's until those were taken over. */
	private Map<String, Map<Integer, StarStore.Star>> stars(AccountScope scope)
	{
		Map<String, Map<Integer, StarStore.Star>> out = new LinkedHashMap<>();
		if (!scope.isAll() && scope.getAccountId() != null)
		{
			out.put(host.starAccount(scope.getAccountId()), new LinkedHashMap<>());
		}
		for (Account a : inScope(scope))
		{
			out.computeIfAbsent(host.starAccount(a.id), k -> new LinkedHashMap<>()).putAll(stars1x(a.items));
		}
		StarStore store = host.stars();
		out.replaceAll((id, from1x) ->
		{
			Map<Integer, StarStore.Star> own = store == null ? null : store.of(id);
			return own == null ? from1x : own;
		});
		return out;
	}

	/** The items starred in a 1.x copy. */
	public static Map<Integer, StarStore.Star> stars1x(List<FlippingItem> items)
	{
		Map<Integer, StarStore.Star> out = new LinkedHashMap<>();
		for (FlippingItem i : items)
		{
			if (i.isFavorite())
			{
				out.put(i.getItemId(), new StarStore.Star(i.getItemName(), codeOf(i)));
			}
		}
		return out;
	}

	private static String codeOf(FlippingItem i)
	{
		return i.getFavoriteCode() == null ? StarStore.DEFAULT_CODE : i.getFavoriteCode();
	}

	private Long hiddenBefore(AccountScope scope)
	{
		return scope.isAll() ? null : host.hiddenBefore(scope.getAccountId());
	}

	// ---- live (Trade tab) ------------------------------------------------------------------------------------

	@Override
	public TradeSnapshot trade(AccountScope scope, long nowMs)
	{
		LiveSnapshot snap = host.live();
		boolean live = snap.getAccountId() != null && scope.covers(snap.getAccountId());
		List<SlotRow> slots = new ArrayList<>(8);
		for (int i = 0; i < 8; i++)
		{
			slots.add(live ? slot(snap.slot(i), nowMs) : SlotRow.empty(i));
		}
		List<Account> accounts = inScope(scope);
		long today = 0;
		Period.Range todayRange = Period.of(Period.Kind.TODAY).resolve(nowMs, host.zone(), 0, null);
		for (Account a : accounts)
		{
			for (ComputedFlip f : report(a).getFlips())
			{
				if (todayRange.contains(f.getClosedAt()) && !f.isMarginCheck())
				{
					today += f.getProfit();
				}
			}
		}
		SessionStrip strip = live
			? new SessionStrip(snap.getSession().getProfit(), snap.getSession().gpPerHour(), today, snap.getSession().getStartMs())
			: new SessionStrip(0, null, today, sessionStartMs(scope));
		return new TradeSnapshot(strip, slots, watchlist(accounts, stars(scope), snap, nowMs), live);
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
			.profitIfFilled(v.getProfitIfFilled()).lastActivityAt(v.getLastActivityAt()).build();
	}

	/** Recent items (last trade first) plus every starred one. */
	private List<WatchRow> watchlist(List<Account> accounts, Map<String, Map<Integer, StarStore.Star>> stars, LiveSnapshot snap,
		long nowMs)
	{
		Map<Integer, FlippingItem> latest = new LinkedHashMap<>();
		Map<Integer, Long> lastAt = new HashMap<>();
		Map<Integer, StarStore.Star> starred = new LinkedHashMap<>();
		stars.values().forEach(m -> m.forEach(starred::putIfAbsent));
		for (Account a : accounts)
		{
			for (FlippingItem i : a.items)
			{
				Instant t = i.getLatestActivityTime();
				long at = t == null ? 0 : t.toEpochMilli();
				if (at >= lastAt.getOrDefault(i.getItemId(), -1L))
				{
					lastAt.put(i.getItemId(), at);
					latest.put(i.getItemId(), i);
				}
			}
		}
		List<Integer> ids = lastAt.entrySet().stream()
			.sorted(Map.Entry.<Integer, Long>comparingByValue().reversed())
			.limit(WATCH_RECENT).map(Map.Entry::getKey).collect(Collectors.toList());
		Set<Integer> show = new LinkedHashSet<>(ids);
		show.addAll(starred.keySet());
		List<WatchRow> out = new ArrayList<>();
		for (int id : show)
		{
			// null: starred, but not in the 1.x copy (first traded in 2.0, or never traded)
			FlippingItem item = latest.get(id);
			String name = item != null ? item.getItemName() : starred.get(id).getName();
			Position p = position(accounts, snap, id);
			MarketPrices m = snap.market(id);
			LimitInfo limit = snap.limit(id);
			ComputedFlip last = lastFlip(accounts, id);
			out.add(WatchRow.builder().itemId(id).itemName(name == null ? "Item " + id : name).starred(starred.containsKey(id))
				.margin(m == null ? null : m.marginAfterTax(nowMs))
				.held(p == null ? 0 : p.getHeldQty())
				.limitUsed(limitUsed(limit, nowMs))
				.limit(limit != null && limit.getLimit() > 0 ? Integer.valueOf(limit.getLimit())
					: item != null && item.getTotalGELimit() > 0 ? Integer.valueOf(item.getTotalGELimit()) : null)
				.limitResetAt(limit == null ? null : limit.getResetAt())
				.wikiBuy(m == null || !m.hasLow() ? null : m.getLow())
				.wikiSell(m == null || !m.hasHigh() ? null : m.getHigh())
				.breakEven(p == null ? null : p.getBreakEven())
				.ifSoldNow(p == null ? null : p.getProfitIfSoldNow())
				.lastFlipProfit(last == null ? null : last.getProfit())
				.lastFlipAt(last == null ? null : last.getClosedAt())
				.volume24h(m == null ? null : m.volume24h())
				.lastActivityAt(lastAt.getOrDefault(id, 0L)).build());
		}
		return out;
	}

	private static Integer limitUsed(LimitInfo limit, long nowMs)
	{
		Integer remaining = limit == null ? null : limit.remaining(nowMs);
		return remaining == null ? null : limit.getLimit() - remaining;
	}

	private static Position position(List<Account> accounts, LiveSnapshot snap, int itemId)
	{
		Position best = null;
		for (Account a : accounts)
		{
			Position p = snap.position(a.id, itemId);
			if (p != null && p.holds() && (best == null || p.getHeldQty() > best.getHeldQty()))
			{
				best = p;
			}
		}
		return best;
	}

	private ComputedFlip lastFlip(List<Account> accounts, int itemId)
	{
		ComputedFlip last = null;
		for (Account a : accounts)
		{
			for (ComputedFlip f : report(a).getFlips())
			{
				if (f.getItemId() == itemId && !f.isMarginCheck() && (last == null || f.getClosedAt() > last.getClosedAt()))
				{
					last = f;
				}
			}
		}
		return last;
	}

	// ---- profit ----------------------------------------------------------------------------------------------

	@Override
	public ProfitSnapshot profit(AccountScope scope, Period period, long nowMs)
	{
		List<Account> accounts = inScope(scope);
		Long hidden = hiddenBefore(scope);
		Period.Range range = period.resolve(nowMs, host.zone(), sessionStartMs(scope), hidden);
		Map<Integer, String> names = names(accounts);
		long profit = 0;
		long cost = 0;
		int flips = 0;
		long first = Long.MAX_VALUE;
		boolean any = false;
		Map<String, ProfitRow.ProfitRowBuilder> rows = new LinkedHashMap<>();
		Map<String, long[]> rowCost = new HashMap<>();
		List<ComputedFlip> inRange = new ArrayList<>();
		for (Account a : accounts)
		{
			for (ComputedFlip f : report(a).getFlips())
			{
				any = true;
				if (!range.contains(f.getClosedAt()) || f.isMarginCheck())
				{
					continue;
				}
				inRange.add(f);
				first = Math.min(first, f.getClosedAt());
				profit += f.getProfit();
				cost += f.getBuyTotal();
				flips++;
				String key = scope.isAll() ? a.id + ":" + f.getItemId() : String.valueOf(f.getItemId());
				ProfitRow.ProfitRowBuilder b = rows.computeIfAbsent(key, k -> ProfitRow.builder().key(k).itemId(f.getItemId())
					.name(names.getOrDefault(f.getItemId(), "Item " + f.getItemId())).accountName(scope.isAll() ? a.name : null));
				long[] acc = rowCost.computeIfAbsent(key, k -> new long[4]);
				acc[0] += f.getProfit();
				acc[1] += f.getBuyTotal();
				acc[2]++;
				acc[3] = Math.max(acc[3], f.getClosedAt());
			}
		}
		List<ProfitRow> items = new ArrayList<>();
		for (Map.Entry<String, ProfitRow.ProfitRowBuilder> e : rows.entrySet())
		{
			long[] acc = rowCost.get(e.getKey());
			items.add(e.getValue().profit(acc[0]).flips((int) acc[2]).roi(acc[1] > 0 ? (double) acc[0] / acc[1] : null).lastAt(acc[3]).build());
		}
		LiveSnapshot snap = host.live();
		long atCost = 0;
		long ifSold = 0;
		boolean ifSoldKnown = true;
		for (Account a : accounts)
		{
			Map<Integer, Position> byItem = snap.getPositions().get(a.id);
			if (byItem == null)
			{
				continue;
			}
			for (Position p : byItem.values())
			{
				if (p.holds())
				{
					atCost += p.getCostTotal();
					if (p.getProfitIfSoldNow() == null)
					{
						ifSoldKnown = false;
					}
					else
					{
						ifSold += p.getProfitIfSoldNow();
					}
				}
			}
		}
		Long gpPerHour = null;
		if (period.getKind() == Period.Kind.SESSION && snap.getAccountId() != null && scope.covers(snap.getAccountId()))
		{
			gpPerHour = snap.getSession().gpPerHour();
		}
		return ProfitSnapshot.builder().period(period).profit(profit).flips(flips).roi(cost > 0 ? (double) profit / cost : null)
			.gpPerHour(gpPerHour).bars(bars(inRange, range, first, nowMs)).items(items)
			.showHolding(atCost > 0).holdingAtCost(atCost).holdingIfSold(ifSoldKnown ? ifSold : null)
			.hiddenBeforeMs(hidden).hasHistory(any).build();
	}

	/** Daily bars over the range (at most {@link #MAX_BARS}; longer ranges bucket several days per bar). */
	List<DayBar> bars(List<ComputedFlip> flips, Period.Range range, long first, long nowMs)
	{
		if (flips.isEmpty())
		{
			return Collections.emptyList();
		}
		ZoneId zone = host.zone();
		LocalDate from = Instant.ofEpochMilli(Math.max(range.getFromMs(), Math.min(first, nowMs))).atZone(zone).toLocalDate();
		LocalDate to = Instant.ofEpochMilli(Math.min(range.getToMs(), nowMs)).atZone(zone).toLocalDate();
		long days = Math.max(1, to.toEpochDay() - from.toEpochDay() + 1);
		int per = (int) Math.max(1, (days + MAX_BARS - 1) / MAX_BARS);
		int n = (int) ((days + per - 1) / per);
		long[] sums = new long[n];
		for (ComputedFlip f : flips)
		{
			long d = Instant.ofEpochMilli(f.getClosedAt()).atZone(zone).toLocalDate().toEpochDay() - from.toEpochDay();
			int i = (int) Math.max(0, Math.min(n - 1, d / per));
			sums[i] += f.getProfit();
		}
		List<DayBar> out = new ArrayList<>(n);
		for (int i = 0; i < n; i++)
		{
			out.add(new DayBar(from.plusDays((long) i * per), per, sums[i], 0, 0));
		}
		return out;
	}

	// ---- holdings --------------------------------------------------------------------------------------------

	@Override
	public HoldingsSnapshot holdings(AccountScope scope, long nowMs)
	{
		LiveSnapshot snap = host.live();
		List<Account> accounts = inScope(scope);
		Map<Integer, String> names = names(accounts);
		List<HoldingRow> rows = new ArrayList<>();
		for (Account a : accounts)
		{
			Map<Integer, Position> byItem = snap.getPositions().get(a.id);
			if (byItem == null)
			{
				continue;
			}
			for (Position p : byItem.values())
			{
				if (!p.holds())
				{
					continue;
				}
				List<HoldingBuy> buys = new ArrayList<>();
				for (OpenLotReplay.Lot lot : p.getOpenLots())
				{
					buys.add(new HoldingBuy(HistoryKind.FLIP, lot.remainingQty, lot.openedAt, lot.remainingCost / Math.max(1, lot.remainingQty)));
				}
				long since = p.getHeldSince() == null ? nowMs : p.getHeldSince();
				Long usual = usualHold(a, p.getItemId());
				Long worth = p.getProfitIfSoldNow() == null ? null : p.getCostTotal() + p.getProfitIfSoldNow();
				String name = p.getItemName() != null ? p.getItemName() : names.getOrDefault(p.getItemId(), "Item " + p.getItemId());
				rows.add(HoldingRow.builder().key(a.id + ":" + p.getItemId()).accountId(a.id).accountName(a.name)
					.itemId(p.getItemId()).itemName(name).type(MoveTarget.FLIP).qty(p.getHeldQty()).costTotal(p.getCostTotal())
					.worthNow(worth).heldSinceMs(since).longHeld(usual != null && nowMs - since > Math.max(3 * usual, DAY))
					.buys(buys).breakEven(p.getBreakEven()).wikiSell(p.getValuation() == null ? null : p.getValuation().getPrice())
					.usualHoldMs(usual).build());
			}
		}
		return new HoldingsSnapshot(rows);
	}

	/** Median time you held this item in past flips, or null with fewer than 3 flips. */
	private Long usualHold(Account a, int itemId)
	{
		List<Long> held = new ArrayList<>();
		for (ComputedFlip f : report(a).getFlips())
		{
			if (f.getItemId() == itemId && f.getOpenedAt() != null && !f.isMarginCheck())
			{
				held.add(Math.max(0, f.getClosedAt() - f.getOpenedAt()));
			}
		}
		if (held.size() < 3)
		{
			return null;
		}
		Collections.sort(held);
		return held.get(held.size() / 2);
	}

	// ---- item page -------------------------------------------------------------------------------------------

	@Override
	public ItemPageSnapshot item(AccountScope scope, int itemId, ItemQuery query, long nowMs)
	{
		LiveSnapshot snap = host.live();
		List<Account> accounts = inScope(scope);
		String name = names(accounts).get(itemId);
		List<HistoryEntry> all = new ArrayList<>();
		List<ItemPageSnapshot.ChartFill> fills = new ArrayList<>();
		Long hidden = hiddenBefore(scope);
		Period period = query.getPeriod();
		Period.Range range = period.resolve(nowMs, host.zone(), sessionStartMs(scope), hidden);
		long periodProfit = 0;
		Integer geLimit = null;
		for (Account a : accounts)
		{
			FlipReport r = report(a);
			for (ComputedFlip f : r.getFlips())
			{
				if (f.getItemId() != itemId || (hidden != null && f.getClosedAt() < hidden))
				{
					continue;
				}
				if (range.contains(f.getClosedAt()) && !f.isMarginCheck())
				{
					periodProfit += f.getProfit();
				}
				long q = Math.max(1, f.getQty());
				String held = f.getOpenedAt() == null ? "" : UiFormat.DOT + UiFormat.approxDuration(f.getClosedAt() - f.getOpenedAt()) + " held";
				all.add(HistoryEntry.builder().key(a.id + ":f:" + f.getClosedAt() + ":" + all.size()).kind(HistoryKind.FLIP)
					.atMs(f.getClosedAt()).qtyText(UiFormat.qty(f.getQty()) + (f.isMarginCheck() ? " (margin check)" : ""))
					.detail(UiFormat.price(f.getBuyTotal() / q) + " -> " + UiFormat.price(f.getSellTotal() / q) + " ea" + held)
					.profit(f.getProfit()).accountName(a.name).build());
			}
			for (UnmatchedSale u : r.getUnmatched())
			{
				if (u.getItemId() != itemId || (hidden != null && u.getClosedAt() < hidden))
				{
					continue;
				}
				all.add(HistoryEntry.builder().key(a.id + ":u:" + u.getClosedAt() + ":" + all.size()).kind(HistoryKind.MISSING_BUY)
					.atMs(u.getClosedAt()).qtyText(UiFormat.qty(u.getQty()) + " sold")
					.detail(UiFormat.gp(u.getRevenue()) + UiFormat.DOT + "not counted in profit").accountName(a.name).build());
			}
			for (FlippingItem i : a.items)
			{
				if (i.getItemId() != itemId)
				{
					continue;
				}
				if (i.getTotalGELimit() > 0)
				{
					geLimit = i.getTotalGELimit();
				}
				for (OfferEvent o : offers(i))
				{
					if (o.getCurrentQuantityInTrade() > 0 && o.getTime() != null)
					{
						fills.add(new ItemPageSnapshot.ChartFill(o.getTime().toEpochMilli(), o.getPrice(), o.isBuy()));
					}
				}
			}
			Position p = snap.position(a.id, itemId);
			if (p != null)
			{
				for (OpenLotReplay.Lot lot : p.getOpenLots())
				{
					all.add(HistoryEntry.builder().key(a.id + ":h:" + lot.openedAt + ":" + all.size()).kind(HistoryKind.HOLDING)
						.atMs(lot.openedAt).qtyText(UiFormat.qty(lot.remainingQty) + " bought")
						.detail(UiFormat.price(lot.remainingCost / Math.max(1, lot.remainingQty)) + " ea" + UiFormat.DOT + "in Flip stock")
						.sideText(UiFormat.approxDuration(nowMs - lot.openedAt)).accountName(a.name).build());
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

		Position pos = position(accounts, snap, itemId);
		LimitInfo limit = snap.limit(itemId);
		Integer total = limit != null && limit.getLimit() > 0 ? Integer.valueOf(limit.getLimit()) : geLimit;
		Integer used = limit != null && limit.getLimit() > 0 ? limitUsed(limit, nowMs) : (total == null ? null : 0);
		Map<MoveTarget, Long> byType = new EnumMap<>(MoveTarget.class);
		if (pos != null && pos.holds())
		{
			byType.put(MoveTarget.FLIP, pos.getHeldQty());
		}
		return ItemPageSnapshot.builder().itemId(itemId).itemName(name)
			.limit(total).limitUsed(used).limitResetAt(limit == null ? null : limit.getResetAt())
			.held(pos == null ? 0 : pos.getHeldQty()).avgCost(pos == null ? null : pos.avgCost())
			.breakEven(pos == null ? null : pos.getBreakEven()).ifSoldNow(pos == null ? null : pos.getProfitIfSoldNow())
			.profitPeriod(period).periodProfit(periodProfit).history(pageRows).historyTotal(filtered.size()).kindCounts(counts)
			.page(page).pages(pages).heldByType(byType).fills(fills).build();
	}

	@Override
	public List<SearchHit> searchMine(AccountScope scope, String query, int max)
	{
		String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
		if (q.isEmpty())
		{
			return Collections.emptyList();
		}
		LiveSnapshot snap = host.live();
		List<Account> accounts = inScope(scope);
		Map<Integer, SearchHit> hits = new LinkedHashMap<>();
		Map<Integer, Long> profit = new HashMap<>();
		for (Account a : accounts)
		{
			for (ComputedFlip f : report(a).getFlips())
			{
				profit.merge(f.getItemId(), f.getProfit(), Long::sum);
			}
		}
		for (Account a : accounts)
		{
			for (FlippingItem i : a.items)
			{
				if (i.getItemName() == null || !i.getItemName().toLowerCase(Locale.ROOT).contains(q) || hits.containsKey(i.getItemId()))
				{
					continue;
				}
				Position p = position(accounts, snap, i.getItemId());
				hits.put(i.getItemId(), new SearchHit(i.getItemId(), i.getItemName(), true, p == null ? 0 : p.getHeldQty(), profit.get(i.getItemId())));
			}
		}
		return hits.values().stream()
			.sorted(Comparator.comparing((SearchHit h) -> !h.getName().toLowerCase(Locale.ROOT).startsWith(q))
				.thenComparing(h -> h.getHeld() == 0)
				.thenComparing(h -> h.getName().length()))
			.limit(max).collect(Collectors.toList());
	}

	// ---- actions ---------------------------------------------------------------------------------------------

	@Override
	public boolean supports(Kind kind)
	{
		return kind == Kind.RESET_SESSION || kind == Kind.HIDE_HISTORY || kind == Kind.STAR;
	}

	@Override
	public ActionResult resetSession(AccountScope scope)
	{
		List<Account> accounts = inScope(scope);
		if (accounts.isEmpty())
		{
			return ActionResult.failed("No account to reset");
		}
		Map<AccountData, long[]> before = new java.util.IdentityHashMap<>(); // AccountData is @Data: its hash changes with the session
		for (Account a : accounts)
		{
			before.put(a.data, new long[]{a.data.getSessionStartTime() == null ? 0 : a.data.getSessionStartTime().toEpochMilli(),
				a.data.getAccumulatedSessionTimeMillis()});
			a.data.startNewSession();
			host.markChanged(a.name);
		}
		return ActionResult.done("New session started. Nothing was deleted", () ->
		{
			for (Account a : accounts)
			{
				long[] b = before.get(a.data);
				a.data.setSessionStartTime(Instant.ofEpochMilli(b[0]));
				a.data.setAccumulatedSessionTimeMillis(b[1]);
				host.markChanged(a.name);
			}
		});
	}

	@Override
	public ActionResult hideHistoryBefore(AccountScope scope, LocalDate day)
	{
		List<String> ids = scope.isAll() ? accounts().stream().map(AccountRef::getId).collect(Collectors.toList())
			: Collections.singletonList(scope.getAccountId());
		Map<String, Long> before = new HashMap<>();
		Long ms = day == null ? null : day.atStartOfDay(host.zone()).toInstant().toEpochMilli();
		for (String id : ids)
		{
			before.put(id, host.hiddenBefore(id));
			host.setHiddenBefore(id, ms);
		}
		return ActionResult.done(day == null ? "Showing all history" : "Hiding history before " + UiFormat.day(day) + ". Nothing was deleted", () ->
			before.forEach(host::setHiddenBefore));
	}

	@Override
	public ActionResult setStarred(AccountScope scope, int itemId, String itemName, boolean starred)
	{
		StarStore store = host.stars();
		if (store == null)
		{
			return ActionResult.failed("Your history is still loading; try again in a moment");
		}
		Map<String, Map<Integer, StarStore.Star>> before = stars(scope);
		if (before.isEmpty())
		{
			return ActionResult.failed("No account to star it for");
		}
		if (before.values().stream().allMatch(stars -> stars.containsKey(itemId) == starred))
		{
			return ActionResult.done(starred ? "Already starred" : "Not starred", null);
		}
		List<FlippingItem> in1x = inScope(scope).stream().flatMap(a -> a.items.stream()).filter(i -> i.getItemId() == itemId)
			.collect(Collectors.toList());
		StarStore.Star star = new StarStore.Star(itemName, in1x.isEmpty() ? StarStore.DEFAULT_CODE : codeOf(in1x.get(0)));
		try
		{
			store.set(before.keySet(), itemId, id -> starred ? before.get(id).getOrDefault(itemId, star) : null, before::get);
		}
		catch (IOException e)
		{
			log.warn("couldn't save the star of item {}", itemId, e);
			return ActionResult.failed("Couldn't save it: " + e.getMessage());
		}
		host.starsChanged();
		return ActionResult.done((starred ? "Starred " : "Unstarred ") + (itemName == null ? "item" : itemName), () ->
		{
			try
			{
				store.set(before.keySet(), itemId, id -> before.get(id).get(itemId), before::get);
			}
			catch (IOException e)
			{
				throw new UncheckedIOException(e);
			}
			host.starsChanged();
		});
	}

	@Override
	public boolean starred(AccountScope scope, int itemId)
	{
		return stars(scope).values().stream().anyMatch(stars -> stars.containsKey(itemId));
	}

	private static ActionResult notYet()
	{
		return ActionResult.failed("Needs the 2.0 ledger");
	}

	@Override
	public ChangePreview previewMove(AccountScope scope, String holdingKey, MoveTarget target, long qty)
	{
		return ChangePreview.NONE;
	}

	@Override
	public ActionResult move(AccountScope scope, String holdingKey, MoveTarget target, long qty, boolean future)
	{
		return notYet();
	}

	@Override
	public ActionResult markGone(AccountScope scope, String holdingKey, long qty, WriteoffMode mode)
	{
		return notYet();
	}

	@Override
	public ActionResult acceptGuess(AccountScope scope, String suggestionKey)
	{
		return notYet();
	}

	@Override
	public ActionResult dismiss(AccountScope scope, String suggestionKey)
	{
		return notYet();
	}

	@Override
	public ActionResult acceptAllSure(AccountScope scope)
	{
		return notYet();
	}

	@Override
	public ActionResult applyChoice(AccountScope scope, String suggestionKey, String choiceId, String input, boolean always)
	{
		return notYet();
	}

	@Override
	public SwapPreview previewSwap(AccountScope scope, int itemId, String historyKey)
	{
		return null;
	}

	@Override
	public ActionResult applySwap(AccountScope scope, int itemId, String historyKey, int laterBuyIndex)
	{
		return notYet();
	}
}
