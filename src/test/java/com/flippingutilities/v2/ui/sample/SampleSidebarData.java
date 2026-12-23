package com.flippingutilities.v2.ui.sample;

import com.flippingutilities.v2.model.Confidence;
import com.flippingutilities.v2.model.WriteoffMode;
import com.flippingutilities.v2.ui.UiFormat;
import com.flippingutilities.v2.ui.model.AccountRef;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.ChangePreview;
import com.flippingutilities.v2.ui.model.ProfitBar;
import com.flippingutilities.v2.ui.model.FirstRunState;
import com.flippingutilities.v2.ui.model.HistoryEntry;
import com.flippingutilities.v2.ui.model.HistoryGroup;
import com.flippingutilities.v2.ui.model.HistoryKind;
import com.flippingutilities.v2.ui.model.HoldingBuy;
import com.flippingutilities.v2.ui.model.HoldingRow;
import com.flippingutilities.v2.ui.model.HoldingsSnapshot;
import com.flippingutilities.v2.ui.model.InlineFix;
import com.flippingutilities.v2.ui.model.ItemPageSnapshot;
import com.flippingutilities.v2.ui.model.ItemQuery;
import com.flippingutilities.v2.ui.model.LedgerSource;
import com.flippingutilities.v2.ui.model.LiveSource;
import com.flippingutilities.v2.ui.model.MigrationSource;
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
import com.flippingutilities.v2.ui.model.TradeChoice;
import com.flippingutilities.v2.ui.model.TradeSnapshot;
import com.flippingutilities.v2.ui.model.UnresolvedChoice;
import com.flippingutilities.v2.ui.model.UnresolvedDetail;
import com.flippingutilities.v2.ui.model.UnresolvedKind;
import com.flippingutilities.v2.ui.model.UnresolvedRow;
import com.flippingutilities.v2.ui.model.UnresolvedSnapshot;
import com.flippingutilities.v2.ui.model.UnresolvedSource;
import com.flippingutilities.v2.ui.model.WatchRow;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

/**
 * Realistic stand-in for every sidebar seam, matching the approved mockups (07, 09): a mid-size flipper with
 * holdings in all three types, five Unresolved sales and a migration banner. Actions really change the data and
 * really undo, so the screens can be exercised (render harness, dev runs, tests) before W2/W3/W4 exist.
 * <p>
 * Thread safe (synchronized); all times are relative to the {@code baseNow} given at construction.
 */
public final class SampleSidebarData implements LiveSource, LedgerSource, UnresolvedSource, MigrationSource, SidebarActions
{
	public static final String NOVITAS = "1001";
	/**
	 * Novitas's profit this week. The Unresolved render demo tops its own ledger up to this, so the Profit tab and a
	 * decision's "Profit this week" before → after start from the same number.
	 */
	public static final long WEEK_PROFIT = 41_600_000L;
	/** The session of the in-game fixture (W11Fixtures: the rapier flip and two whips sold, 2h59 logged in). */
	public static final long SESSION_PROFIT = 1_145_320L;
	public static final String PAK_HEM = "1002";
	static final long H = 3_600_000L;
	static final long D = 24 * H;

	static final int AGS = 11802;
	static final int TBOW = 20997;
	static final int SCALES = 12934;
	static final int WHIP = 4151;
	static final int NATURE = 561;
	static final int RAPIER = 22324;
	static final int BLOWPIPE = 12926;
	static final int BREW = 6685;
	static final int BOND = 13190;
	static final int BCP = 11832;

	private final long baseNow;
	private final ZoneId zone;
	private final boolean fresh;
	private final AtomicLong version = new AtomicLong(1);

	private long sessionStart;
	private boolean showWhatsNew = true;
	private boolean migrationConfirmed;
	private Long hiddenBefore;
	private final Set<Integer> starred = new LinkedHashSet<>(Collections.singletonList(BLOWPIPE));
	private final List<HoldingRow> holdings = new ArrayList<>();
	private final List<UnresolvedRow> unresolved = new ArrayList<>();
	private int resolvedThisMonth = 14;
	private final Map<String, HistoryKind> swapped = new LinkedHashMap<>();

	private SampleSidebarData(long baseNow, ZoneId zone, boolean fresh)
	{
		this.baseNow = baseNow;
		this.zone = zone;
		this.fresh = fresh;
		this.sessionStart = baseNow - 3 * H;
		if (!fresh)
		{
			seedHoldings();
			seedUnresolved();
		}
	}

	/** The mid-size flipper of the mockups. */
	public static SampleSidebarData novitas(long baseNow, ZoneId zone)
	{
		return new SampleSidebarData(baseNow, zone, false);
	}

	/** A fresh install: no history at all (progressive disclosure, explanatory empty states). */
	public static SampleSidebarData fresh(long baseNow, ZoneId zone)
	{
		SampleSidebarData d = new SampleSidebarData(baseNow, zone, true);
		d.migrationConfirmed = true;
		return d;
	}

	public long version()
	{
		return version.get();
	}

	public synchronized SampleSidebarData whatsNew(boolean show)
	{
		showWhatsNew = show;
		bump();
		return this;
	}

	public synchronized SampleSidebarData migrationConfirmed(boolean confirmed)
	{
		migrationConfirmed = confirmed;
		bump();
		return this;
	}

	/** Resolve everything (the all-caught-up state, 09-F). */
	public synchronized SampleSidebarData allCaughtUp()
	{
		resolvedThisMonth += unresolved.size();
		unresolved.clear();
		bump();
		return this;
	}

	private void bump()
	{
		version.incrementAndGet();
	}

	// ---- seeds -------------------------------------------------------------------------------------------------

	private void seedHoldings()
	{
		holdings.add(holding("h-rapier", RAPIER, "Ghrazi rapier", MoveTarget.FLIP, 4, 104_480_000, 107_400_000L, D, false,
			buys(HistoryKind.FLIP, 4, D, 26_120_000), 26_640_000L, 27_090_000L, 20 * H));
		holdings.add(holding("h-ags", AGS, "Armadyl godsword", MoveTarget.FLIP, 2, 29_300_000, 29_780_000L, 2 * D, false,
			buys(HistoryKind.FLIP, 2, 2 * D, 14_650_000), 14_980_000L, 15_210_000L, 30 * H));
		List<HoldingBuy> whipBuys = new ArrayList<>();
		whipBuys.add(new HoldingBuy(HistoryKind.FLIP, 2, baseNow - 41 * D, 1_830_000));
		whipBuys.add(new HoldingBuy(HistoryKind.FLIP, 1, baseNow - 39 * D, 1_770_000));
		holdings.add(holding("h-whip", WHIP, "Abyssal whip", MoveTarget.FLIP, 3, 5_430_000, 5_220_000L, 41 * D, true,
			whipBuys, 1_850_000L, 1_730_000L, 6 * H));
		holdings.add(holding("h-nature", NATURE, "Nature rune", MoveTarget.FLIP, 9_600, 1_123_200, 1_132_800L, 3 * H, false,
			buys(HistoryKind.FLIP, 9_600, 3 * H, 117), 120L, 121L, 5 * H));
		holdings.add(holding("h-scales", SCALES, "Zulrah's scales", MoveTarget.INVEST, 400_000, 59_200_000, 63_800_000L, 61 * D, false,
			buys(HistoryKind.FLIP, 400_000, 61 * D, 148), 151L, 162L, null));
		holdings.add(holding("h-bond", BOND, "Old school bond", MoveTarget.INVEST, 5, 44_500_000, 46_000_000L, 94 * D, false,
			buys(HistoryKind.FLIP, 5, 94 * D, 8_900_000), 9_080_000L, 9_380_000L, null));
		holdings.add(holding("h-bcp", BCP, "Bandos chestplate", MoveTarget.INVEST, 3, 52_800_000, 57_000_000L, 20 * D, false,
			buys(HistoryKind.FLIP, 3, 20 * D, 17_600_000), 17_960_000L, 19_400_000L, null));
		holdings.add(holding("h-tbow", TBOW, "Twisted bow", MoveTarget.KEPT, 1, 1_402_000_000, null, 210 * D, false,
			buys(HistoryKind.FLIP, 1, 210 * D, 1_402_000_000), 1_430_600_000L, 1_480_000_000L, null));
		holdings.add(holding("h-whip-p", WHIP, "Abyssal whip", MoveTarget.FLIP, 2, 3_520_000, 3_480_000L, 2 * D, false,
			buys(HistoryKind.FLIP, 2, 2 * D, 1_760_000), 1_800_000L, 1_730_000L, 6 * H).toBuilder()
			.key("h-whip-p").accountId(PAK_HEM).accountName("Pak hem").build());
	}

	private List<HoldingBuy> buys(HistoryKind kind, long qty, long ago, long unit)
	{
		return Collections.singletonList(new HoldingBuy(kind, qty, baseNow - ago, unit));
	}

	private HoldingRow holding(String key, int itemId, String name, MoveTarget type, long qty, long cost, Long worth,
		long heldFor, boolean longHeld, List<HoldingBuy> buys, Long breakEven, Long wikiSell, Long usual)
	{
		return HoldingRow.builder().key(key).accountId(NOVITAS).accountName("Novitas").itemId(itemId).itemName(name)
			.type(type).qty(qty).costTotal(cost).worthNow(type == MoveTarget.KEPT ? null : worth)
			.heldSinceMs(baseNow - heldFor).longHeld(longHeld).buys(buys).breakEven(breakEven).wikiSell(wikiSell)
			.usualHoldMs(usual).build();
	}

	private void seedUnresolved()
	{
		unresolved.add(UnresolvedRow.builder().key("u-tbow").kind(UnresolvedKind.MISSING_BUY).accountId(NOVITAS)
			.itemId(TBOW).itemName("Twisted bow").qty(1).headline("sold 1.48B").guess("from {Kept}")
			.guessEffect(73_000_000L).confidence(Confidence.LIKELY).gp(1_480_000_000L).atMs(baseNow - 20 * H).build());
		unresolved.add(UnresolvedRow.builder().key("u-ags").kind(UnresolvedKind.MISSING_BUY).accountId(NOVITAS)
			.itemId(AGS).itemName("Armadyl godsword").qty(1).headline("sold 15.3M").guess("rebought 9h later")
			.guessResult("reverse").confidence(Confidence.MAYBE).gp(15_310_000L).atMs(baseNow - 6 * D).build());
		unresolved.add(UnresolvedRow.builder().key("u-blowpipe").kind(UnresolvedKind.MADE_FROM_PARTS).accountId(NOVITAS)
			.itemId(BLOWPIPE).itemName("Toxic blowpipe").qty(2).headline("x2").guess("blowpipe + 20K scales")
			.guessEffect(410_000L).confidence(Confidence.SURE).gp(9_000_000L).atMs(baseNow - 2 * D).build());
		unresolved.add(UnresolvedRow.builder().key("u-brew").kind(UnresolvedKind.MADE_FROM_PARTS).accountId(NOVITAS)
			.itemId(BREW).itemName("Saradomin brew(4)").qty(400).headline("").guess("decanted from (3)")
			.guessEffect(96_000L).confidence(Confidence.SURE).gp(400_000L).atMs(baseNow - 3 * D).build());
		unresolved.add(UnresolvedRow.builder().key("u-whip").kind(UnresolvedKind.OTHER_ACCOUNT).accountId(NOVITAS)
			.itemId(WHIP).itemName("Abyssal whip").qty(2).headline("x2").guess("bought on Pak hem 2d ago")
			.guessEffect(null).confidence(Confidence.LIKELY).gp(3_600_000L).atMs(baseNow - D).build());
	}

	// ---- LedgerSource ------------------------------------------------------------------------------------------

	@Override
	public List<AccountRef> accounts()
	{
		return Arrays.asList(
			new AccountRef(NOVITAS, "Novitas", Collections.singletonList("Novitas Flips"), true),
			new AccountRef(PAK_HEM, "Pak hem", Collections.emptyList(), false));
	}

	@Override
	public synchronized long sessionStartMs(AccountScope scope)
	{
		return sessionStart;
	}

	@Override
	public synchronized ProfitSnapshot profit(AccountScope scope, Period period, long nowMs)
	{
		if (fresh)
		{
			return ProfitSnapshot.builder().period(period).hasHistory(false).build();
		}
		double scale = scale(period.getKind());
		boolean all = scope.isAll();
		List<ProfitRow> items = new ArrayList<>();
		items.add(row("i-ags", AGS, "Armadyl godsword", 8_920_000, 14, 0.031, 2 * D, all ? "Novitas" : null, scale));
		items.add(row("i-rapier", RAPIER, "Ghrazi rapier", 5_400_000, 6, 0.022, D, null, scale));
		items.add(row("i-nature", NATURE, "Nature rune", 2_100_000, 31, 0.014, 3 * H, null, scale));
		items.add(row("i-bcp", BCP, "Bandos chestplate", 1_310_000, 4, 0.019, 3 * D, null, scale));
		items.add(row("i-scales", SCALES, "Zulrah's scales", 960_000, 12, 0.008, 5 * D, null, scale));
		items.add(row("i-whip", WHIP, "Abyssal whip", -184_000, 9, -0.003, 4 * D, all ? "Pak hem" : null, scale));
		items.add(row("i-brew", BREW, "Saradomin brew(4)", 412_000, 22, 0.011, 6 * D, null, scale));
		List<ProfitRow> recipes = new ArrayList<>();
		recipes.add(ProfitRow.builder().key("r-blowpipe").itemId(BLOWPIPE).name("Toxic blowpipe").recipe(true)
			.qty(Math.max(1, Math.round(4 * scale))).profit(Math.round(4_880_000 * scale)).roi(0.054)
			.lastAt(baseNow - 2 * D).build());
		recipes.add(ProfitRow.builder().key("r-ags").itemId(AGS).name("Armadyl godsword").recipe(true)
			.qty(1).flips(1).profit(310_000).roi(0.021).lastAt(baseNow - 3 * D).build());
		long profit = Math.round(WEEK_PROFIT * scale);
		int flips = (int) Math.max(1, Math.round(212 * scale));
		Long gph = period.getKind() == Period.Kind.ALL ? null : 1_100_000L;
		HoldingsSnapshot h = holdings(scope, nowMs);
		long unresolvedGp = unresolved.stream().filter(r -> r.getKind() == UnresolvedKind.MISSING_BUY).mapToLong(UnresolvedRow::getGp).sum();
		return ProfitSnapshot.builder()
			.period(period)
			.profit(profit)
			.flips(flips)
			.roi(0.024)
			.gpPerHour(gph)
			.bars(bars(period, nowMs))
			.items(items)
			.recipes(recipes)
			.showHolding(!h.getRows().isEmpty())
			.holdingAtCost(h.atCost())
			.holdingIfSold(h.ifSoldNow())
			.showUnresolved(true)
			.unresolvedCount(unresolved.size())
			.unresolvedNotCounted(unresolved.isEmpty() ? 0 : Math.max(unresolvedGp, 30_000_000L))
			.unresolvedNew(!unresolved.isEmpty())
			.hiddenBeforeMs(hiddenBefore)
			.hasHistory(true)
			.build();
	}

	private static double scale(Period.Kind kind)
	{
		switch (kind)
		{
			case SESSION:
				return 0.0986;
			case TODAY:
				return 0.236;
			case LAST_7D:
				return 1.05;
			case THIS_MONTH:
				return 2.6;
			case LAST_30D:
				return 3.9;
			case THIS_YEAR:
				return 40;
			case ALL:
				return 96;
			case CUSTOM:
				return 0.7;
			case THIS_WEEK:
			default:
				return 1;
		}
	}

	private ProfitRow row(String key, int itemId, String name, long profit, int flips, double roi, long ago, String account, double scale)
	{
		return ProfitRow.builder().key(key).itemId(itemId).name(name).profit(Math.round(profit * scale))
			.flips((int) Math.max(1, Math.round(flips * scale))).roi(roi).lastAt(baseNow - ago).accountName(account).build();
	}

	private List<ProfitBar> bars(Period period, long nowMs)
	{
		LocalDate today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate();
		int days;
		switch (period.getKind())
		{
			case SESSION:
			case TODAY:
				days = 1;
				break;
			case LAST_30D:
			case THIS_MONTH:
				days = 30;
				break;
			case THIS_YEAR:
			case ALL:
				return weekly(today, 26);
			default:
				days = 7;
		}
		long[][] week = {
			{4_100_000, 900_000, 0}, {6_300_000, 600_000, 0}, {-900_000, 0, 0}, {5_200_000, 0, 1_900_000},
			{7_400_000, 1_200_000, 0}, {5_600_000, 0, 0}, {3_400_000, 450_000, 0}};
		List<ProfitBar> out = new ArrayList<>();
		for (int i = days - 1; i >= 0; i--)
		{
			long[] v = week[(int) ((today.toEpochDay() - i) % 7 + 7) % 7];
			out.add(ProfitBar.of(today.minusDays(i).atStartOfDay(), ProfitBar.Unit.DAYS, 1, false, v[0], v[1], v[2]));
		}
		return out;
	}

	private List<ProfitBar> weekly(LocalDate today, int weeks)
	{
		List<ProfitBar> out = new ArrayList<>();
		for (int i = weeks - 1; i >= 0; i--)
		{
			long f = 30_000_000 + (i * 7_919_000L % 21_000_000) - (i == 9 ? 38_000_000 : 0);
			out.add(ProfitBar.of(today.minusWeeks(i).atStartOfDay(), ProfitBar.Unit.DAYS, 7, false, f, (i % 3) * 2_100_000L, i % 4 == 0 ? 5_000_000 : 0));
		}
		return out;
	}

	@Override
	public synchronized HoldingsSnapshot holdings(AccountScope scope, long nowMs)
	{
		return new HoldingsSnapshot(holdings.stream().filter(h -> scope.covers(h.getAccountId()))
			.collect(Collectors.toList()));
	}

	@Override
	public synchronized ItemPageSnapshot item(AccountScope scope, int itemId, ItemQuery query, long nowMs)
	{
		String name = nameOf(itemId);
		if (fresh || itemId != AGS && itemId != WHIP)
		{
			return ItemPageSnapshot.builder().itemId(itemId).itemName(name).limit(limitOf(itemId)).limitUsed(0)
				.period(query.getPeriod()).build();
		}
		List<HistoryEntry> all = itemId == AGS ? agsHistory() : whipHistory();
		Map<HistoryKind, Integer> counts = new EnumMap<>(HistoryKind.class);
		for (HistoryEntry e : all)
		{
			counts.merge(e.getKind(), 1, Integer::sum);
		}
		List<HistoryEntry> filtered = all.stream()
			.filter(e -> query.getFilter() == null || e.getKind() == query.getFilter())
			.sorted(java.util.Comparator.comparingLong(HistoryEntry::getAtMs).reversed())
			.collect(Collectors.toList());
		Map<MoveTarget, Long> byType = new EnumMap<>(MoveTarget.class);
		for (HoldingRow h : holdings)
		{
			if (h.getItemId() == itemId && scope.covers(h.getAccountId()))
			{
				byType.merge(h.getType(), h.getQty(), Long::sum);
			}
		}
		if (itemId == AGS)
		{
			byType.merge(MoveTarget.KEPT, 1L, Long::sum);
		}
		HoldingRow flip = holdings.stream().filter(h -> h.getItemId() == itemId && h.getType() == MoveTarget.FLIP
			&& scope.covers(h.getAccountId())).findFirst().orElse(null);
		List<ItemPageSnapshot.ChartFill> fills = new ArrayList<>();
		long base = itemId == AGS ? 14_650_000 : 1_800_000;
		for (int i = 0; i < 6; i++)
		{
			boolean buy = i % 2 == 0;
			fills.add(new ItemPageSnapshot.ChartFill(nowMs - (6 - i) * 20 * H, base + (buy ? -1 : 1) * base / 90 + i * base / 400, buy, 1));
		}
		return ItemPageSnapshot.builder()
			.itemId(itemId).itemName(name).starred(starred(scope, itemId))
			.limit(limitOf(itemId)).limitUsed(itemId == AGS ? 3 : 12).limitResetAt(nowMs + 2 * H + 14 * 60_000)
			.held(flip == null ? 0 : flip.getQty())
			.avgCost(flip == null ? null : flip.avgCost())
			.breakEven(flip == null ? null : flip.getBreakEven())
			.ifSoldNow(flip == null ? null : flip.gain())
			.period(query.getPeriod()).filter(query.getFilter())
			.made(itemId == AGS ? 14_850_000L : -184_000L)
			.sales(itemId == AGS ? new ItemPageSnapshot.Sales(31, 446_400_000, 470_700_000, 14_850_000) : new ItemPageSnapshot.Sales(40, 72_000_000, 73_300_000, -184_000))
			.lastFlip(itemId == AGS ? new ItemPageSnapshot.Sales(2, 28_840_000, 30_400_000, 952_000) : new ItemPageSnapshot.Sales(10, 18_000_000, 18_330_000, -36_000))
			.lastFlipAt(baseNow - 3 * D - 2 * H)
			.bought(new ItemPageSnapshot.Offers(12, 34, 489_600_000)).sold(new ItemPageSnapshot.Offers(11, 32, 485_900_000))
			.lastTradedAt(baseNow - 2 * D)
			.groups(byDay(filtered, query))
			.kindCounts(counts)
			.heldByType(byType)
			.fills(fills)
			.build();
	}

	private List<HistoryGroup> byDay(List<HistoryEntry> rows, ItemQuery query)
	{
		Map<LocalDate, List<HistoryEntry>> days = new java.util.LinkedHashMap<>();
		rows.forEach(e -> days.computeIfAbsent(Instant.ofEpochMilli(e.getAtMs()).atZone(zone).toLocalDate(), d -> new ArrayList<>()).add(e));
		List<HistoryGroup> out = new ArrayList<>();
		days.forEach((d, g) ->
		{
			boolean open = query.getOpen() == null || query.getOpen().getOrDefault("D:" + d, true);
			out.add(HistoryGroup.builder().key("D:" + d).span(HistoryGroup.Span.WEEK).from(d).to(d).count(g.size())
				.profit(g.stream().noneMatch(e -> e.getProfit() != null) ? null
					: Long.valueOf(g.stream().filter(e -> e.getProfit() != null).mapToLong(HistoryEntry::getProfit).sum()))
				.open(open).entries(open ? g : java.util.Collections.emptyList()).build());
		});
		return out;
	}

	private List<HistoryEntry> agsHistory()
	{
		List<HistoryEntry> out = new ArrayList<>();
		HistoryKind first = swapped.getOrDefault("ags-1", HistoryKind.FLIP);
		out.add(HistoryEntry.builder().key("ags-1").kind(first).atMs(baseNow - 3 * D - 2 * H).qtyText("2")
			.detail(first == HistoryKind.REVERSE ? "14.80M -> 15.20M" : "14.42M -> 15.20M")
			.profit(first == HistoryKind.REVERSE ? 292_000L : 952_000L).swappable(true).editable(true).build());
		if (deleted != null)
		{
			out.set(0, HistoryEntry.builder().key("x:ags-1").kind(HistoryKind.DELETED).atMs(baseNow - 3 * D - 2 * H).qtyText("2 sold")
				.detail("15.20M").sideText("deleted").build());
		}
		out.add(HistoryEntry.builder().key("ags-2").kind(HistoryKind.RECIPE).atMs(baseNow - 3 * D - 5 * H).qtyText("1")
			.detail("14.90M -> 15.52M").profit(310_000L).build());
		boolean fixed = unresolved.stream().noneMatch(u -> u.getKey().equals("u-ags"));
		out.add(HistoryEntry.builder().key("ags-3").kind(fixed ? HistoryKind.FLIP : HistoryKind.MISSING_BUY)
			.atMs(baseNow - 6 * D).qtyText(fixed ? "1" : "1 sold")
			.detail(fixed ? "14.10M -> 15.31M" : "15.31M")
			.profit(fixed ? 1_210_000L : null)
			.fix(fixed ? null : new InlineFix("u-ags", "Probably your {Kept} AGS (bought 74d ago, 14.1M) ->", 1_210_000L,
				"Yes, use it", "Other…"))
			.build());
		out.add(HistoryEntry.builder().key("ags-4").kind(HistoryKind.FLIP).atMs(baseNow - 6 * D - 3 * H).qtyText("3")
			.detail("14.98M -> 15.27M").profit(-46_000L).swappable(true).build());
		out.add(HistoryEntry.builder().key("ags-5").kind(HistoryKind.HOLDING).atMs(baseNow - 2 * D).qtyText("2 bought")
			.detail("14.65M").sideText("2d ago").build());
		out.add(HistoryEntry.builder().key("ags-6").kind(HistoryKind.KEPT).atMs(baseNow - 74 * D).qtyText("1 bought")
			.detail("14.10M").sideText("74d ago").build());
		for (int i = 0; i < 22; i++)
		{
			long p = 380_000 + (i * 137_000L % 900_000) - (i % 5 == 0 ? 700_000 : 0);
			out.add(HistoryEntry.builder().key("ags-old-" + i).kind(HistoryKind.FLIP).atMs(baseNow - (8 + i) * D)
				.qtyText(String.valueOf(1 + i % 3)).detail("14." + (30 + i) + "M -> 15." + (10 + i % 20) + "M")
				.profit(p).swappable(true).build());
		}
		return out;
	}

	private List<HistoryEntry> whipHistory()
	{
		List<HistoryEntry> out = new ArrayList<>();
		out.add(HistoryEntry.builder().key("whip-1").kind(HistoryKind.FLIP).atMs(baseNow - 4 * D).qtyText("5")
			.detail("1.84M -> 1.79M ea · 9h held").profit(-410_000L).swappable(true).build());
		out.add(HistoryEntry.builder().key("whip-2").kind(HistoryKind.HOLDING).atMs(baseNow - 39 * D).qtyText("3 bought")
			.detail("1.81M ea · long-held").sideText("41d").build());
		return out;
	}

	@Override
	public synchronized List<SearchHit> searchMine(AccountScope scope, String query, int max)
	{
		if (fresh)
		{
			return Collections.emptyList();
		}
		String q = query.toLowerCase(Locale.ROOT);
		List<SearchHit> out = new ArrayList<>();
		for (int id : new int[]{AGS, RAPIER, WHIP, NATURE, SCALES, BLOWPIPE, BREW, BOND, TBOW, BCP})
		{
			String name = nameOf(id);
			if (name.toLowerCase(Locale.ROOT).contains(q))
			{
				long held = holdings.stream().filter(h -> h.getItemId() == id && scope.covers(h.getAccountId())).mapToLong(HoldingRow::getQty).sum();
				out.add(new SearchHit(id, name, true, held, id == WHIP ? -184_000L : id == TBOW ? null : 1_000_000L + id * 100L));
			}
		}
		return out.size() > max ? out.subList(0, max) : out;
	}

	static String nameOf(int id)
	{
		switch (id)
		{
			case AGS:
				return "Armadyl godsword";
			case TBOW:
				return "Twisted bow";
			case SCALES:
				return "Zulrah's scales";
			case WHIP:
				return "Abyssal whip";
			case NATURE:
				return "Nature rune";
			case RAPIER:
				return "Ghrazi rapier";
			case BLOWPIPE:
				return "Toxic blowpipe";
			case BREW:
				return "Saradomin brew(4)";
			case BOND:
				return "Old school bond";
			case BCP:
				return "Bandos chestplate";
			default:
				return "Item " + id;
		}
	}

	static int limitOf(int id)
	{
		switch (id)
		{
			case NATURE:
				return 18_000;
			case SCALES:
				return 30_000;
			case BREW:
				return 2_000;
			case WHIP:
				return 70;
			default:
				return 8;
		}
	}

	// ---- LiveSource --------------------------------------------------------------------------------------------

	@Override
	public synchronized TradeSnapshot trade(AccountScope scope, long nowMs)
	{
		if (fresh)
		{
			return new TradeSnapshot(new SessionStrip(0, null, 0, sessionStart), TradeSnapshot.emptySlots(),
				Collections.emptyList(), true);
		}
		List<SlotRow> slots = new ArrayList<>();
		// the same eight slots as the in-game fixture (W11Fixtures), so the sidebar row and the slot overlay / tooltip
		// never disagree about one offer: AGS sell at best price, the bow an idle buy, the rapier sold (collect), the
		// whip an outbid sell, nature runes buying, the scales bought
		slots.add(slot(0, SlotState.COMPETITIVE, false, AGS, 1, 3, 15_200_000, 0, 688_000L, nowMs - 4 * 60_000));
		slots.add(slot(1, SlotState.IDLE, true, TBOW, 0, 1, 1_476_000_000, 0, -3_800_000L, nowMs - 22 * 60_000));
		slots.add(slot(2, SlotState.DONE, false, RAPIER, 1, 1, 26_950_000, 0, null, nowMs - 30_000));
		slots.add(slot(3, SlotState.OUTBID, false, WHIP, 2, 5, 1_742_000, 12_000, 84_000L, nowMs - 47 * 60_000));
		slots.add(slot(4, SlotState.COMPETITIVE, true, NATURE, 8_400, 18_000, 118, 0, -36_000L, nowMs - 60_000));
		slots.add(slot(5, SlotState.DONE, true, SCALES, 20_000, 20_000, 160, 0, null, nowMs - 2 * 60_000));
		slots.add(SlotRow.empty(6));
		slots.add(SlotRow.empty(7));
		long sessionProfit = SESSION_PROFIT;
		// logged in for all but the session's first minute (2h59 of 3h, as in game)
		long loggedIn = Math.max(60_000, nowMs - sessionStart - 60_000);
		Long gph = sessionStart >= nowMs - 60_000 ? null : Math.round(sessionProfit * 3_600_000d / loggedIn);
		if (sessionStart > baseNow - 3 * H)
		{
			sessionProfit = 0; // reset
			gph = null;
		}
		List<WatchRow> watch = new ArrayList<>();
		watch.add(WatchRow.builder().itemId(AGS).itemName("Armadyl godsword").starred(starred.contains(AGS)).margin(96_000L).held(2)
			.limitUsed(5).limit(8).limitResetAt(nowMs + 2 * H + 14 * 60_000).wikiBuy(14_810_000L).wikiSell(15_210_000L)
			.breakEven(14_980_000L).ifSoldNow(480_000L).lastFlipProfit(952_000L).lastFlipAt(nowMs - 2 * D)
			.volume24h(1_200L).lastActivityAt(nowMs - 4 * 60_000).build());
		watch.add(WatchRow.builder().itemId(BLOWPIPE).itemName("Toxic blowpipe").starred(starred.contains(BLOWPIPE)).margin(41_000L)
			.limitUsed(8).limit(8).wikiBuy(3_410_000L).wikiSell(3_490_000L).lastFlipProfit(120_000L).lastFlipAt(nowMs - 5 * D)
			.volume24h(3_100L).lastActivityAt(nowMs - 5 * D).build());
		watch.add(WatchRow.builder().itemId(BREW).itemName("Saradomin brew(4)").starred(starred.contains(BREW)).margin(-2L)
			.limitUsed(2_000).limit(2_000).wikiBuy(4_890L).wikiSell(4_990L).volume24h(1_100_000L)
			.lastActivityAt(nowMs - 6 * D).build());
		watch.add(WatchRow.builder().itemId(RAPIER).itemName("Ghrazi rapier").starred(starred.contains(RAPIER)).margin(312_000L).held(4)
			.limitUsed(2).limit(8).limitResetAt(nowMs + 3 * H).wikiBuy(26_400_000L).wikiSell(27_090_000L)
			.breakEven(26_640_000L).ifSoldNow(2_900_000L).lastFlipProfit(640_000L).lastFlipAt(nowMs - D)
			.volume24h(410L).lastActivityAt(nowMs - 9 * 60_000).build());
		watch.add(WatchRow.builder().itemId(WHIP).itemName("Abyssal whip").starred(starred.contains(WHIP)).margin(18_400L).held(3)
			.limitUsed(5).limit(70).limitResetAt(nowMs + 40 * 60_000).wikiBuy(1_720_000L).wikiSell(1_760_000L)
			.breakEven(1_850_000L).ifSoldNow(-210_000L).lastFlipProfit(-410_000L).lastFlipAt(nowMs - 4 * D)
			.volume24h(24_000L).lastActivityAt(nowMs - 47 * 60_000).build());
		// recent first, starred items always included
		watch.sort((a, b) -> Long.compare(b.getLastActivityAt(), a.getLastActivityAt()));
		return new TradeSnapshot(new SessionStrip(sessionProfit, gph, 9_820_000, sessionStart), slots, watch, true);
	}

	private SlotRow slot(int index, SlotState state, boolean buy, int item, long filled, long total, long price, long outbidBy,
		Long profit, long last)
	{
		return SlotRow.builder().index(index).state(state).buy(buy).itemId(item).itemName(nameOf(item)).filledQty(filled)
			.totalQty(total).listedPrice(price).outbidBy(outbidBy).profitIfFilled(profit).lastActivityAt(last).build();
	}

	// ---- UnresolvedSource --------------------------------------------------------------------------------------

	@Override
	public synchronized UnresolvedSnapshot unresolved(AccountScope scope)
	{
		if (fresh)
		{
			return UnresolvedSnapshot.EMPTY;
		}
		long notCounted = unresolved.stream().mapToLong(UnresolvedRow::getGp).sum();
		return UnresolvedSnapshot.builder()
			.notCounted(unresolved.isEmpty() ? 0 : Math.max(notCounted, 30_000_000L))
			.rows(new ArrayList<>(unresolved))
			.newCount(unresolved.size())
			.olderCount(2_056)
			.resolvedThisMonth(resolvedThisMonth)
			.sureWhat("recipes")
			.build();
	}

	@Override
	public synchronized UnresolvedDetail detail(AccountScope scope, String key)
	{
		for (int i = 0; i < unresolved.size(); i++)
		{
			UnresolvedRow r = unresolved.get(i);
			if (!r.getKey().equals(key))
			{
				continue;
			}
			LocalDate day = Instant.ofEpochMilli(r.getAtMs()).atZone(zone).toLocalDate();
			String sale = "sold " + r.getQty() + " · " + UiFormat.gp(r.getGp()) + " · " + UiFormat.day(day);
			List<UnresolvedChoice> choices = new ArrayList<>();
			String saw;
			if (r.getKind() == UnresolvedKind.MISSING_BUY)
			{
				saw = r.getItemId() == TBOW
					? "No buy for this sale in your Flip stock. You have 1 Twisted bow in {Kept} (bought 210d ago at 1.402B), and you bought 1 again 9h later."
					: "No buy for this sale in your Flip stock. You bought 1 again 9h later, and you have 1 in {Kept} (bought 74d ago).";
				choices.add(new UnresolvedChoice("kept", r.getItemId() == TBOW ? "It was my Kept bow" : "It was my Kept AGS",
					r.getItemId() == TBOW ? "profit +73M · {Kept}: 1 -> 0" : "profit +1.21M · {Kept}: 1 -> 0", false, r.getConfidence() == Confidence.LIKELY));
				choices.add(new UnresolvedChoice("reverse", "Reverse flip: I rebought it",
					r.getItemId() == TBOW ? "profit +3.2M · rebuy goes back to {Kept}" : "profit +292K · rebuy goes back to {Kept}", false,
					r.getConfidence() == Confidence.MAYBE));
				choices.add(new UnresolvedChoice("account", "From another account…", null, true, false));
				choices.add(new UnresolvedChoice("cost", "Enter what it cost…", null, true, false));
				choices.add(new UnresolvedChoice("leave", "Don't count it", "stays out of profit; no more questions", false, false));
			}
			else if (r.getKind() == UnresolvedKind.MADE_FROM_PARTS)
			{
				saw = "You sold " + r.getQty() + " " + r.getItemName() + " you never bought. You bought the parts ("
					+ r.getGuess() + ") the same day.";
				choices.add(new UnresolvedChoice("recipe", "Made from " + r.getGuess(), "profit " + UiFormat.signedGp(r.getGuessEffect()), false, true));
				choices.add(new UnresolvedChoice("cost", "Enter what it cost…", null, true, false));
				choices.add(new UnresolvedChoice("leave", "Don't count it", "stays out of profit; no more questions", false, false));
			}
			else
			{
				saw = "No buy on this account. Pak hem bought 2 Abyssal whip 2d ago and hasn't sold them.";
				choices.add(new UnresolvedChoice("account", "Bought on Pak hem", "profit +40K · Pak hem's whips: 2 -> 0", false, true));
				choices.add(new UnresolvedChoice("cost", "Enter what it cost…", null, true, false));
				choices.add(new UnresolvedChoice("leave", "Don't count it", "stays out of profit; no more questions", false, false));
			}
			return new UnresolvedDetail(r, i + 1, unresolved.size(), sale, saw, choices);
		}
		return null;
	}

	@Override
	public synchronized ChangePreview preview(AccountScope scope, String key, String choiceId, Period period, long nowMs)
	{
		UnresolvedRow r = unresolved.stream().filter(u -> u.getKey().equals(key)).findFirst().orElse(null);
		if (r == null)
		{
			return ChangePreview.NONE;
		}
		long profit = Math.round(WEEK_PROFIT * scale(period.getKind()));
		long gain;
		switch (choiceId)
		{
			case "kept":
				gain = r.getItemId() == TBOW ? 73_000_000 : 1_210_000;
				break;
			case "reverse":
				gain = r.getItemId() == TBOW ? 3_200_000 : 292_000;
				break;
			case "recipe":
			case "account":
				gain = r.getGuessEffect() == null ? 40_000 : r.getGuessEffect();
				break;
			default:
				gain = 0;
		}
		long open = unresolved.stream().mapToLong(UnresolvedRow::getGp).sum();
		long after = "leave".equals(choiceId) ? open - r.getGp() : open - r.getGp();
		List<ChangePreview.Line> lines = new ArrayList<>();
		String label = "Profit " + period.phrase();
		if (period.getKind() == Period.Kind.ALL)
		{
			label = "All-time profit";
		}
		lines.add(new ChangePreview.Line(label, UiFormat.gp(profit), UiFormat.gp(profit + gain), gain > 0 ? 1 : 0));
		lines.add(new ChangePreview.Line("Unresolved", UiFormat.gp(open), UiFormat.gp(Math.max(0, after)), 1));
		return new ChangePreview(lines);
	}

	// ---- MigrationSource ---------------------------------------------------------------------------------------

	@Override
	public synchronized FirstRunState firstRun(AccountScope scope)
	{
		FirstRunState.Banner banner = migrationConfirmed ? null : new FirstRunState.Banner(20_500_000_000L, 24_300_000_000L, false);
		return new FirstRunState(showWhatsNew, banner);
	}

	@Override
	public synchronized ActionResult confirm(AccountScope scope)
	{
		migrationConfirmed = true;
		bump();
		return ActionResult.done("Thanks. Your old 1.x file is no longer updated", () -> migrationConfirmed(false));
	}

	// ---- SidebarActions ----------------------------------------------------------------------------------------

	@Override
	public boolean supports(Kind kind)
	{
		return true;
	}

	@Override
	public synchronized ActionResult resetSession(AccountScope scope)
	{
		long before = sessionStart;
		sessionStart = System.currentTimeMillis() > baseNow ? Math.max(baseNow, System.currentTimeMillis()) : baseNow;
		bump();
		return ActionResult.done("New session started", () ->
		{
			synchronized (this)
			{
				sessionStart = before;
				bump();
			}
		});
	}

	@Override
	public synchronized ActionResult hideHistoryBefore(AccountScope scope, LocalDate day)
	{
		Long before = hiddenBefore;
		hiddenBefore = day == null ? null : day.atStartOfDay(zone).toInstant().toEpochMilli();
		bump();
		String msg = day == null ? "Showing all history" : "Hiding history before " + UiFormat.day(day);
		return ActionResult.done(msg, () ->
		{
			synchronized (this)
			{
				hiddenBefore = before;
				bump();
			}
		});
	}

	@Override
	public boolean starred(AccountScope scope, int itemId)
	{
		return starred.contains(itemId);
	}

	@Override
	public synchronized ActionResult setStarred(AccountScope scope, int itemId, String itemName, boolean star)
	{
		if (star)
		{
			starred.add(itemId);
		}
		else
		{
			starred.remove(itemId);
		}
		bump();
		return ActionResult.done((star ? "Starred " : "Unstarred ") + itemName, () -> setStarred(scope, itemId, itemName, !star));
	}

	@Override
	public synchronized ChangePreview previewMove(AccountScope scope, String holdingKey, MoveTarget target, long qty)
	{
		HoldingRow h = find(holdingKey);
		if (h == null)
		{
			return ChangePreview.NONE;
		}
		List<ChangePreview.Line> lines = new ArrayList<>();
		lines.add(new ChangePreview.Line(h.getType().label, UiFormat.qty(h.getQty()), UiFormat.qty(h.getQty() - qty), 0));
		lines.add(new ChangePreview.Line(target.label, "0", UiFormat.qty(qty), 0));
		if (target == MoveTarget.USED)
		{
			lines.add(new ChangePreview.Line("Profit", null, UiFormat.signedGp(-h.avgCost() * qty) + " (expense)", -1));
		}
		return new ChangePreview(lines);
	}

	@Override
	public synchronized ActionResult move(AccountScope scope, String holdingKey, MoveTarget target, long qty, boolean future)
	{
		HoldingRow h = find(holdingKey);
		if (h == null)
		{
			return ActionResult.failed("That holding changed meanwhile");
		}
		List<HoldingRow> before = new ArrayList<>(holdings);
		int i = holdings.indexOf(h);
		long unit = h.avgCost();
		if (qty < h.getQty())
		{
			holdings.set(i, h.toBuilder().qty(h.getQty() - qty).costTotal(h.getCostTotal() - unit * qty)
				.worthNow(h.getWorthNow() == null ? null : h.getWorthNow() * (h.getQty() - qty) / h.getQty()).build());
		}
		else
		{
			holdings.remove(i);
		}
		if (target != MoveTarget.USED)
		{
			holdings.add(h.toBuilder().key(holdingKey + "-" + target.tag + "-" + version.get()).type(target).qty(qty)
				.costTotal(unit * qty).worthNow(target == MoveTarget.KEPT || h.getWorthNow() == null ? null : h.getWorthNow() * qty / h.getQty())
				.longHeld(false).build());
		}
		bump();
		String what = UiFormat.qty(qty) + " " + shortName(h.getItemName(), qty);
		return ActionResult.done(target == MoveTarget.USED ? "Marked " + what + " as used up" : "Moved " + what + " to " + target.label,
			() -> restore(before));
	}

	@Override
	public synchronized ActionResult markGone(AccountScope scope, String holdingKey, long qty, WriteoffMode mode)
	{
		HoldingRow h = find(holdingKey);
		if (h == null)
		{
			return ActionResult.failed("That holding changed meanwhile");
		}
		List<HoldingRow> before = new ArrayList<>(holdings);
		holdings.remove(h);
		bump();
		String what = UiFormat.qty(qty) + " " + shortName(h.getItemName(), qty);
		return ActionResult.done(mode == WriteoffMode.LOSS
			? what + " marked as gone (" + UiFormat.signedGp(-h.getCostTotal()) + ")"
			: what + " closed, no profit change", () -> restore(before));
	}

	private synchronized void restore(List<HoldingRow> before)
	{
		holdings.clear();
		holdings.addAll(before);
		bump();
	}

	private HoldingRow find(String key)
	{
		return holdings.stream().filter(h -> h.getKey().equals(key)).findFirst().orElse(null);
	}

	static String shortName(String name, long qty)
	{
		if ("Armadyl godsword".equals(name))
		{
			return "AGS";
		}
		if (name.startsWith("Abyssal whip"))
		{
			return qty == 1 ? "whip" : "whips";
		}
		return name;
	}

	@Override
	public synchronized ActionResult acceptGuess(AccountScope scope, String key)
	{
		return resolve(key, "Accepted: ");
	}

	@Override
	public synchronized ActionResult dismiss(AccountScope scope, String key)
	{
		return resolve(key, "Left unresolved: ");
	}

	private ActionResult resolve(String key, String prefix)
	{
		List<UnresolvedRow> before = new ArrayList<>(unresolved);
		int resolvedBefore = resolvedThisMonth;
		UnresolvedRow r = unresolved.stream().filter(u -> u.getKey().equals(key)).findFirst().orElse(null);
		if (r == null)
		{
			return ActionResult.failed("Already sorted out");
		}
		unresolved.remove(r);
		resolvedThisMonth++;
		bump();
		return ActionResult.done(prefix + r.getItemName(), () ->
		{
			synchronized (this)
			{
				unresolved.clear();
				unresolved.addAll(before);
				resolvedThisMonth = resolvedBefore;
				bump();
			}
		});
	}

	@Override
	public synchronized ActionResult acceptAllSure(AccountScope scope)
	{
		List<UnresolvedRow> before = new ArrayList<>(unresolved);
		int resolvedBefore = resolvedThisMonth;
		List<UnresolvedRow> sure = unresolved.stream().filter(u -> u.getConfidence() == Confidence.SURE).collect(Collectors.toList());
		unresolved.removeAll(sure);
		resolvedThisMonth += sure.size();
		bump();
		return ActionResult.done("Accepted " + sure.size() + " sure guesses", () ->
		{
			synchronized (this)
			{
				unresolved.clear();
				unresolved.addAll(before);
				resolvedThisMonth = resolvedBefore;
				bump();
			}
		});
	}

	@Override
	public synchronized ActionResult applyChoice(AccountScope scope, String key, String choiceId, String input, boolean always)
	{
		ActionResult r = resolve(key, "leave".equals(choiceId) ? "Left unresolved: " : "Applied: ");
		if (always && r.isOk())
		{
			return ActionResult.done(r.getMessage() + " (and from now on)", r.getUndo());
		}
		return r;
	}

	/** The trade of "ags-1" that was deleted, or null. */
	private String deleted;
	private final java.util.Map<Integer, String> codes = new java.util.HashMap<>();

	@Override
	public synchronized String searchCode(AccountScope scope, int itemId)
	{
		return starred.contains(itemId) ? codes.getOrDefault(itemId, "1") : null;
	}

	@Override
	public synchronized ActionResult setSearchCode(AccountScope scope, int itemId, String itemName, String code)
	{
		String before = codes.put(itemId, code);
		bump();
		return ActionResult.done("Typing \"" + code + "\" in the GE search lists " + itemName, () -> codes.put(itemId, before));
	}

	@Override
	public synchronized List<TradeChoice> tradesOf(AccountScope scope, int itemId, String historyKey)
	{
		return !"ags-1".equals(historyKey) || deleted != null ? java.util.Collections.emptyList()
			: Arrays.asList(new TradeChoice("sale", "Sold 2 @ 15.20M", "Sat 12 Dec", "Delete"),
				new TradeChoice("buy", "Bought 2 @ 14.42M", "Fri 2 Oct", "Delete"));
	}

	@Override
	public ChangePreview previewTakeBack(int itemId, String choiceKey)
	{
		boolean sale = "sale".equals(choiceKey);
		List<ChangePreview.Line> lines = new ArrayList<>();
		lines.add(new ChangePreview.Line("Profit, all time", "14.8M", "13.9M", -1));
		lines.add(new ChangePreview.Line("You hold", "2", sale ? "4" : "2", 0));
		if (!sale)
		{
			lines.add(new ChangePreview.Line("Sold without a known buy", null, "+2", -1));
		}
		return new ChangePreview(lines);
	}

	@Override
	public synchronized ActionResult takeBack(int itemId, String choiceKey)
	{
		deleted = choiceKey;
		bump();
		return ActionResult.done("Trade deleted · -952K", () -> bringBack(itemId, null));
	}

	@Override
	public synchronized ActionResult bringBack(int itemId, String historyKey)
	{
		deleted = null;
		bump();
		return ActionResult.done("The trade counts again", null);
	}

	@Override
	public synchronized SwapPreview previewSwap(AccountScope scope, int itemId, String historyKey)
	{
		if (!historyKey.startsWith("ags-") && !historyKey.startsWith("whip-"))
		{
			return null;
		}
		boolean reverse = swapped.get(historyKey) == HistoryKind.REVERSE;
		SwapPreview.Side before = new SwapPreview.Side("Bought before it, at 14.42M", 952_000L);
		SwapPreview.Side after = new SwapPreview.Side("Bought after it, at 14.75M", 292_000L);
		return new SwapPreview(historyKey, "2 sold at 15.20M, " + UiFormat.day(Instant.ofEpochMilli(baseNow - 3 * D).atZone(zone).toLocalDate()),
			reverse, reverse ? after : before, reverse ? before : after, java.util.Collections.singletonList(reverse
				? "2 come out of {Kept}." : "The 2 you had bought at 14.42M move to {Kept}."));
	}

	@Override
	public synchronized ActionResult applySwap(AccountScope scope, int itemId, String historyKey)
	{
		HistoryKind before = swapped.get(historyKey);
		boolean toReverse = before != HistoryKind.REVERSE;
		swapped.put(historyKey, toReverse ? HistoryKind.REVERSE : HistoryKind.FLIP);
		bump();
		return ActionResult.done(toReverse ? "Changed to reverse flip" : "Changed back to a flip", () ->
		{
			synchronized (this)
			{
				if (before == null)
				{
					swapped.remove(historyKey);
				}
				else
				{
					swapped.put(historyKey, before);
				}
				bump();
			}
		});
	}
}
