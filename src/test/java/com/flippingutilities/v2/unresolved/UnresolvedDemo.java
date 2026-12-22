package com.flippingutilities.v2.unresolved;

import com.flippingutilities.v2.ui.unresolved.UnresolvedSidebar;
import com.flippingutilities.v2.ledger.IdSource;
import com.flippingutilities.v2.ledger.InMemoryLedgerStore;
import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.ledger.PriceSource;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A scripted demo profile (made-up accounts and trades, no real data) driven through the real engine and the real
 * detectors, for the W4 renders and dev runs. Accounts use the sample sidebar ids (Novitas, Pak hem).
 */
public final class UnresolvedDemo
{
	public static final String MAIN = "1001";
	public static final String ALT = "1002";
	static final long H = 3_600_000L;
	static final long D = 24 * H;
	static final Map<Integer, String> NAMES = new HashMap<>();
	static final Map<Integer, Long> PRICES = new HashMap<>();

	static
	{
		name(26378, "Torva platebody (damaged)", 290_000_000L);
		name(26394, "Bandosian components", 9_800_000L);
		name(26384, "Torva platebody", 382_000_000L);
		name(20997, "Twisted bow", 1_460_000_000L);
		name(4151, "Abyssal whip", 1_750_000L);
		name(11802, "Armadyl godsword", 14_900_000L);
		name(6685, "Saradomin brew(4)", 8_300L);
		name(6687, "Saradomin brew(3)", 6_100L);
		name(561, "Nature rune", 110L);
		name(22325, "Scythe of vitur", 1_520_000_000L);
		name(12926, "Toxic blowpipe", 5_100_000L);
		name(563, "Law rune", 150L);
		name(560, "Death rune", 210L);
		name(565, "Blood rune", 330L);
		name(536, "Dragon bones", 2_300L);
		name(12934, "Zulrah's scales", 160L);
		name(11832, "Bandos chestplate", 21_000_000L);
		name(13652, "Dragon claws", 52_000_000L);
		name(21003, "Elder maul", 31_000_000L);
		name(27277, "Tumeken's shadow", 1_200_000_000L);
	}

	private static void name(int id, String name, long price)
	{
		NAMES.put(id, name);
		PRICES.put(id, price);
	}

	public final AtomicLong clock;
	public final LedgerEngine engine;
	public final UnresolvedService service;
	public final UnresolvedSidebar sidebar;
	private final AtomicInteger seq = new AtomicInteger();
	/** When the Twisted bow sale happened (the item page's inline fix render matches it). */
	public long bowSaleAt;

	private UnresolvedDemo(long now, ZoneId zone)
	{
		clock = new AtomicLong(now - 500 * D);
		PriceSource ps = (item, at) -> PRICES.get(item);
		engine = new LedgerEngine(new InMemoryLedgerStore(), LedgerEngine.Options.builder().inline(true).clock(clock::get)
			.ids(IdSource.sequential("demo")).prices(ps).build());
		engine.open().join();
		AtomicInteger ids = new AtomicInteger();
		service = new UnresolvedService(engine, UnresolvedService.Options.builder().recipes(RecipeIndex.of(UnresolvedKit.CATALOG))
			.itemNames(i -> NAMES.getOrDefault(i, "Item " + i)).accountNames(UnresolvedDemo::accountName).prices(ps).zone(zone)
			.clock(clock::get).ids(() -> "a" + ids.incrementAndGet()).inline(true).build());
		sidebar = new UnresolvedSidebar(service, engine, UnresolvedSidebar.Options.builder().zone(zone).clock(clock::get)
			.accountNames(UnresolvedDemo::accountName).build());
	}

	static String accountName(String id)
	{
		return MAIN.equals(id) ? "Novitas" : ALT.equals(id) ? "Pak hem" : id;
	}

	/** The demo profile as of {@code now}: inbox, pre-2.0 backlog and a scan done. */
	public static UnresolvedDemo build(long now, ZoneId zone)
	{
		return build(now, zone, null);
	}

	/**
	 * The demo with the main account's profit this week (Monday to now) topped up to {@code weekProfit} by one plain
	 * flip, so a render's Profit tab (sample data) and a decision's "Profit this week" before → after tell one story.
	 */
	public static UnresolvedDemo build(long now, ZoneId zone, Long weekProfit)
	{
		UnresolvedDemo d = new UnresolvedDemo(now, zone);
		d.script(now);
		if (weekProfit != null)
		{
			d.topUpWeek(now, zone, weekProfit);
		}
		d.clock.set(now);
		d.service.start();
		return d;
	}

	private long weekProfit(long now, ZoneId zone)
	{
		long from = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
			.with(java.time.temporal.TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY)).atStartOfDay(zone).toInstant().toEpochMilli();
		return engine.totals(from, now + 1, java.util.Collections.singleton(MAIN)).join().getTotal().getProfit();
	}

	private void topUpWeek(long now, ZoneId zone, long target)
	{
		long need = target - weekProfit(now, zone);
		if (need <= 0)
		{
			return;
		}
		// one Tumeken's shadow flip in the last quarter hour; above 250M the GE tax is its 5M cap, so the sale price is exact
		int item = 27277;
		long buy = 1_200_000_000L;
		long sell = buy + need + com.flippingutilities.v2.model.Tax.taxFor(item, buy + need + 5_000_000L, now - 10 * 60_000L);
		trade(MAIN, item, true, 1, buy, now - 15 * 60_000L, false);
		trade(MAIN, item, false, 1, sell, now - 10 * 60_000L, false);
		long got = weekProfit(now, zone);
		if (got != target)
		{
			throw new IllegalStateException("demo week profit " + got + ", wanted " + target);
		}
	}

	private void script(long now)
	{
		// ---- before 2.0 (1.x history, legacy quality) ----
		for (int i = 0; i < 3; i++)
		{
			trade(MAIN, 536, false, 2_000, 2_150, now - (420 - i) * D, true); // bones sold, never bought here
		}
		trade(MAIN, 12934, false, 20_000, 150, now - 200 * D, true);
		trade(MAIN, 12934, false, 15_000, 152, now - 190 * D, true);
		trade(MAIN, 6687, true, 900, 5_600, now - 120 * D - 2 * H, true);
		trade(MAIN, 6685, false, 600, 7_900, now - 120 * D, true); // decanted brews
		trade(MAIN, 11832, true, 1, 19_500_000L, now - 300 * D, true); // never sold
		trade(MAIN, 13652, true, 1, 48_000_000L, now - 150 * D, true); // never sold
		for (int item : new int[]{563, 560, 565, 12926})
		{
			trade(MAIN, item, true, 10, 100, now - 450 * D, true); // bought once long ago (not "produced")
			trade(MAIN, item, false, 10, 110, now - 449 * D, true);
		}
		String bow = trade(MAIN, 20997, true, 1, 1_402_000_000L, now - 210 * D, true);
		move(MAIN, 20997, bow, 1, Pool.PERSONAL, now - 209 * D);
		// ---- 2.0 (live) ----
		trade(MAIN, 26378, true, 1, 300_000_000L, now - 3 * D, false);
		trade(MAIN, 26394, true, 2, 10_000_000L, now - 3 * D + H, false);
		trade(MAIN, 26384, false, 1, 380_000_000L, now - 2 * D, false); // made from parts (sure)
		bowSaleAt = now - 9 * H;
		trade(MAIN, 20997, false, 1, 1_480_000_000L, bowSaleAt, false); // from Kept (likely), rebought later
		trade(MAIN, 20997, true, 1, 1_455_000_000L, now - 20 * 60_000L, false);
		trade(ALT, 4151, true, 2, 1_700_000L, now - 3 * D, false);
		trade(MAIN, 4151, false, 2, 1_800_000L, now - D, false); // bought on Pak hem
		trade(MAIN, 6687, true, 400, 6_000, now - 2 * D, false);
		trade(MAIN, 6685, false, 300, 8_200, now - D - 3 * H, false); // decant (sure)
		trade(MAIN, 561, true, 20_000, 100, now - 45 * D, false); // held 45d
		trade(MAIN, 22325, true, 1, 1_500_000_000L, now - 60 * D, false); // held 60d, big
		trade(MAIN, 21003, true, 1, 29_000_000L, now - 40 * D, false);
		trade(MAIN, 21003, false, 1, 31_500_000L, now - 10 * H, false);
		trade(MAIN, 21003, true, 1, 30_200_000L, now - H, false); // maybe a reverse flip
		trade(MAIN, 12926, false, 1, 5_000_000L, now - 6 * H, false); // missing buy, no guess
		trade(MAIN, 563, false, 2_000, 148, now - 5 * H, false);
		trade(MAIN, 560, false, 1_500, 205, now - 4 * H, false);
		trade(MAIN, 565, false, 1_200, 320, now - 3 * H, false);
	}

	private String trade(String account, int item, boolean buy, long qty, long unit, long at, boolean legacy)
	{
		String id = "t" + seq.incrementAndGet();
		clock.set(Math.max(clock.get(), at));
		List<LedgerRecord> rs = Arrays.asList(
			TradeRecord.builder().id(id).account(account).itemId(item).buy(buy).totalQty(qty).filledQty(qty).spent(qty * unit)
				.state(TradeState.COMPLETE).createdAt(at - 60_000).updatedAt(at).slot(1).build(),
			FillRecord.builder().tradeId(id).seq(0).account(account).itemId(item).buy(buy).qty(qty).spent(qty * unit).atMin(at)
				.atMax(at).quality(legacy ? Quality.LEGACY : Quality.LIVE).build());
		engine.append(account, rs).join();
		return id;
	}

	private void move(String account, int item, String buyTrade, long qty, Pool pool, long at)
	{
		clock.set(Math.max(clock.get(), at));
		engine.apply(account, DecisionRecord.builder().id("mv" + seq.incrementAndGet()).account(account).type(DecisionType.EDIT)
			.op(DecisionOp.MOVE).ref("f:" + buyTrade + ":0").from(0L).to(qty).pool(pool).itemId(item).madeAt(at)
			.origin(Origin.USER).pinned(true).build(), item).join();
	}
}
