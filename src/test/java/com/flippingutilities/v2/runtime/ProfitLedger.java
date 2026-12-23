package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.live.LiveSnapshot;
import com.flippingutilities.v2.live.LiveSnapshotProvider;
import com.flippingutilities.v2.live.MarketPrices;
import com.flippingutilities.v2.live.SessionTotals;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.RecipeNode;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.ui.model.LedgerSource;
import com.flippingutilities.v2.ui.model.SidebarActions;
import com.flippingutilities.v2.ui.model.UnresolvedSource;
import com.flippingutilities.v2.ui.unresolved.UnresolvedSidebar;
import com.flippingutilities.v2.unresolved.RecipeIndex;
import com.flippingutilities.v2.unresolved.UnresolvedService;
import java.io.IOException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Real ledgers for renders of the Profit tab: trades go through the engine and the figures come out of the plugin's own
 * code, so a render shows what a player with these trades would see. Written so it also compiles against the tab as it was
 * before 2026-12 (the "before" renders).
 */
public final class ProfitLedger extends MultiClientFixture
{
	public static final String NOVITAS = "9801", PAK_HEM = "9802";
	/** A 1.x account that is upgraded at its next login: 2.0 has no figures for it yet. Listed by its name. */
	public static final String WAITING = "TakinaInoue";
	private static final ZoneId ZONE = ZoneId.of("America/Toronto");
	private static final long MIN = 60_000L, H = 60 * MIN;

	private static final int AGS = 11802, HILT = 11810, BLADE = 11798, BREW4 = 6685, BREW3 = 6687, BOW = 20997, SCALES = 12934,
		WHIP = 4151, BCP = 11832, RAPIER = 22324, DEX = 21034, BLOWPIPE = 12924, CLAWS = 13652, NATS = 561, BLOODS = 565, DEATHS = 560,
		BALLS = 2, BONES = 536, BOND = 13190, SCYTHE = 22325, TORVA = 26378, MAUL = 21003, DAGGER = 13265, BLUDGEON = 13263, YEW = 855;

	private static final class Item
	{
		final String name;
		/** What it trades for now, and how many go in one offer. */
		final long price;
		final int lot;

		Item(String name, long price, int lot)
		{
			this.name = name;
			this.price = price;
			this.lot = lot;
		}
	}

	private static final Map<Integer, Item> ITEMS = new HashMap<>();

	static
	{
		ITEMS.put(AGS, new Item("Armadyl godsword", 15_010_000, 1));
		ITEMS.put(HILT, new Item("Armadyl hilt", 13_600_000, 1));
		ITEMS.put(BLADE, new Item("Godsword blade", 640_000, 1));
		ITEMS.put(BREW4, new Item("Saradomin brew(4)", 9_890, 1_500));
		ITEMS.put(BREW3, new Item("Saradomin brew(3)", 7_050, 2_000));
		ITEMS.put(BOW, new Item("Twisted bow", 1_486_000_000L, 1));
		ITEMS.put(SCALES, new Item("Zulrah's scales", 162, 20_000));
		ITEMS.put(WHIP, new Item("Abyssal whip", 1_715_000, 10));
		ITEMS.put(BCP, new Item("Bandos chestplate", 18_700_000, 2));
		ITEMS.put(RAPIER, new Item("Ghrazi rapier", 26_700_000, 2));
		ITEMS.put(DEX, new Item("Dexterous prayer scroll", 26_400_000, 2));
		ITEMS.put(BLOWPIPE, new Item("Toxic blowpipe (empty)", 3_410_000, 4));
		ITEMS.put(CLAWS, new Item("Dragon claws", 44_500_000, 1));
		ITEMS.put(NATS, new Item("Nature rune", 115, 18_000));
		ITEMS.put(BLOODS, new Item("Blood rune", 243, 25_000));
		ITEMS.put(DEATHS, new Item("Death rune", 180, 25_000));
		ITEMS.put(BALLS, new Item("Steel cannonball", 275, 11_000));
		ITEMS.put(BONES, new Item("Dragon bones", 2_440, 7_500));
		ITEMS.put(BOND, new Item("Old school bond", 9_230_000, 3));
		ITEMS.put(SCYTHE, new Item("Scythe of vitur (uncharged)", 1_618_000_000L, 1));
		ITEMS.put(TORVA, new Item("Torva platebody (damaged)", 492_700_000, 1));
		ITEMS.put(MAUL, new Item("Elder maul", 1_177_000, 4));
		ITEMS.put(DAGGER, new Item("Abyssal dagger", 2_310_000, 6));
		ITEMS.put(BLUDGEON, new Item("Abyssal bludgeon", 20_900_000, 1));
		ITEMS.put(YEW, new Item("Yew longbow", 740, 18_000));
	}

	/** {@link #ledger}: with the counts of the Unresolved queue, as the plugin wires it. */
	public LedgerSource ledger;
	public UnresolvedSource unresolved;
	public SidebarActions actions;
	private final long at;
	private final Map<String, Long> hidden = new HashMap<>();
	private final Map<String, List<LedgerRecord>> lines = new HashMap<>();
	private final List<DecisionRecord> recipes = new ArrayList<>();
	private UnresolvedService service;
	private int ids;

	private ProfitLedger(long nowMs)
	{
		at = nowMs;
		now.set(nowMs);
	}

	public static String name(int item)
	{
		Item i = ITEMS.get(item);
		return i == null ? "Item " + item : i.name;
	}

	// ---- histories --------------------------------------------------------------------------------------------------

	/** Two years of a mid-size flipper with an alt: a good week with a losing day, recipes, investments, stock on hand. */
	public static ProfitLedger working(long nowMs)
	{
		ProfitLedger p = new ProfitLedger(nowMs);
		p.past(NOVITAS, 700, 7, 3, 0.021, 1, WHIP, BCP, RAPIER, DEX, BLOWPIPE, CLAWS, NATS, BLOODS, DEATHS, BALLS, BONES, SCALES, MAUL, DAGGER,
			BLUDGEON, YEW, AGS);
		p.past(PAK_HEM, 200, 0, 1, 0.018, 2, NATS, BONES, WHIP, YEW, DEATHS);
		// Monday
		p.flip(NOVITAS, RAPIER, 2, 26_010_000, 27_090_000, p.day(14, 19, 12), 3 * H);
		p.flip(NOVITAS, SCALES, 20_000, 157, 166, p.day(14, 20, 5), 2 * H, 12_000, 8_000);
		p.recipeAgs(NOVITAS, 13_420_000, 610_000, 15_190_000, p.day(14, 21, 40));
		// Tuesday
		p.flip(NOVITAS, BCP, 2, 17_980_000, 18_720_000, p.day(15, 18, 30), 5 * H, 1, 1);
		p.flip(NOVITAS, WHIP, 10, 1_668_000, 1_729_000, p.day(15, 22, 2), H);
		p.flip(NOVITAS, BLOODS, 25_000, 239, 245, p.day(15, 22, 41), H);
		// Wednesday: a claw drop caught them
		p.flip(NOVITAS, CLAWS, 1, 46_900_000, 44_100_000, p.day(16, 20, 15), 20 * H);
		p.flip(NOVITAS, BLOWPIPE, 4, 3_352_000, 3_449_000, p.day(16, 21, 0), 2 * H);
		// Thursday
		p.brews(NOVITAS, 1_500, 7_020, 9_905, p.day(17, 19, 20));
		p.flip(NOVITAS, DEX, 2, 25_880_000, 26_790_000, p.day(17, 23, 10), 4 * H);
		// Friday
		p.flip(NOVITAS, AGS, 1, 14_720_000, 15_240_000, p.day(18, 17, 45), 8 * H);
		p.recipeAgs(NOVITAS, 13_390_000, 618_000, 15_205_000, p.day(18, 20, 30));
		p.flip(NOVITAS, DEATHS, 25_000, 181, 181, p.day(18, 23, 2), 3 * H);
		// Saturday, one of them bought before midnight
		p.flip(NOVITAS, RAPIER, 1, 26_180_000, 26_950_000, p.day(19, 0, 25), 90 * MIN);
		p.flip(NOVITAS, BLUDGEON, 1, 20_310_000, 21_090_000, p.day(19, 15, 10), 7 * H);
		p.flip(NOVITAS, NATS, 18_000, 113, 117, p.day(19, 16, 44), 2 * H, 6_000, 6_000, 6_000);
		// Sunday, today
		p.flip(NOVITAS, RAPIER, 2, 26_240_000, 27_010_000, p.day(20, 10, 12), 9 * H);
		p.flip(NOVITAS, MAUL, 4, 1_169_000, 1_158_000, p.day(20, 11, 30), 14 * H);
		p.recipeAgs(NOVITAS, 13_450_000, 622_000, 15_170_000, p.day(20, 13, 5));
		p.flip(NOVITAS, WHIP, 6, 1_681_000, 1_733_000, p.day(20, 14, 20), 3 * H, 2, 3, 1);
		p.flip(NOVITAS, SCALES, 20_000, 158, 165, p.day(20, 16, 50), 5 * H);
		p.flip(PAK_HEM, NATS, 18_000, 112, 117, p.day(20, 12, 0), 2 * H);
		p.flip(PAK_HEM, WHIP, 3, 1_690_000, 1_731_000, p.day(18, 12, 0), 2 * H);
		// two sales of things that weren't bought on the Grand Exchange
		p.trade(NOVITAS, DAGGER, false, 2_330_000, p.day(16, 22, 30), 1);
		p.trade(NOVITAS, BONES, false, 2_455, p.day(20, 15, 15), 4_000);
		// stock on hand
		p.trade(NOVITAS, AGS, true, 14_650_000, p.day(20, 9, 0), 2);
		p.trade(NOVITAS, BONES, true, 2_431, p.day(20, 17, 0), 5_200);
		p.trade(NOVITAS, BLOWPIPE, true, 3_398_000, p.day(20, 17, 20), 3);
		return p.start();
	}

	/** The top of the market: a year of billions, long names, a losing week. */
	public static ProfitLedger busy(long nowMs)
	{
		ProfitLedger p = new ProfitLedger(nowMs);
		p.past(NOVITAS, 500, 7, 9, 0.016, 3, BOW, SCYTHE, TORVA, CLAWS, RAPIER, DEX, BCP, BLUDGEON, WHIP, BLOWPIPE, BALLS, BONES, BLOODS, DEATHS,
			NATS, SCALES, YEW, MAUL, DAGGER, AGS, BREW4);
		p.flip(NOVITAS, BOW, 2, 1_531_000_000L, 1_489_000_000L, p.day(14, 12, 0), 30 * H, 1, 1);
		p.flip(NOVITAS, SCYTHE, 1, 1_589_000_000L, 1_641_000_000L, p.day(15, 12, 0), 30 * H);
		p.flip(NOVITAS, TORVA, 2, 498_000_000, 489_500_000, p.day(16, 12, 0), 30 * H);
		p.flip(NOVITAS, BALLS, 1_250_000, 268, 279, p.day(17, 9, 0), 30 * H, 400_000, 400_000, 450_000);
		p.recipeAgs(NOVITAS, 13_420_000, 610_000, 15_190_000, p.day(18, 21, 40));
		p.brews(NOVITAS, 30_000, 7_020, 9_905, p.day(18, 22, 20));
		p.flip(NOVITAS, TORVA, 1, 486_000_000, 499_000_000, p.day(19, 12, 0), 30 * H);
		p.flip(NOVITAS, CLAWS, 8, 43_800_000, 45_250_000, p.day(20, 12, 0), 30 * H, 4, 4);
		for (int item : new int[]{RAPIER, DEX, BCP, WHIP, BLOWPIPE, BONES, BLOODS, NATS, MAUL, DAGGER})
		{
			Item i = ITEMS.get(item);
			p.flip(NOVITAS, item, i.lot * 6L, i.price * 98 / 100, i.price * 101 / 100, p.day(14 + item % 7, 14, item % 60), 5 * H);
		}
		for (int i = 0; i < 14; i++)
		{
			p.trade(NOVITAS, BOND, false, 9_240_000 + i * 1_000, p.day(14 + i % 6, 8, i), 1 + i % 3);
		}
		p.trade(NOVITAS, BOW, true, 1_519_000_000L, p.day(20, 9, 0), 2);
		p.trade(NOVITAS, TORVA, true, 506_000_000L, p.day(20, 9, 30), 3);
		return p.start();
	}

	/** A few days in, and today went wrong. */
	public static ProfitLedger losing(long nowMs)
	{
		ProfitLedger p = new ProfitLedger(nowMs);
		p.flip(NOVITAS, WHIP, 5, 1_690_000, 1_741_000, p.day(18, 20, 0), 2 * H);
		p.flip(NOVITAS, MAUL, 2, 1_214_000, 1_166_000, p.day(20, 11, 0), 2 * H);
		p.flip(NOVITAS, BLOWPIPE, 1, 3_460_000, 3_402_000, p.day(20, 15, 0), 2 * H);
		return p.start();
	}

	/** Bought for the first time an hour ago; nothing sold. */
	public static ProfitLedger firstBuy(long nowMs)
	{
		ProfitLedger p = new ProfitLedger(nowMs);
		p.trade(NOVITAS, WHIP, true, 1_702_000, nowMs - H, 3);
		return p.start();
	}

	/** Nothing traded. */
	public static ProfitLedger fresh(long nowMs)
	{
		return new ProfitLedger(nowMs).start();
	}

	/** Same days, same trades every time: {@code perDay} sales a day (none on some days) from {@code days} days ago until this week. */
	private void past(String account, int days, int until, int perDay, double margin, long seed, int... items)
	{
		Random r = new Random(seed);
		for (int d = days; d >= until; d--)
		{
			int n = r.nextInt(5) == 0 ? 0 : 1 + r.nextInt(perDay * 2);
			for (int i = 0; i < n; i++)
			{
				int id = items[r.nextInt(items.length)];
				Item item = ITEMS.get(id);
				double drift = 1 - d / 9_000.0 + r.nextGaussian() * 0.01;
				long buy = Math.max(1, Math.round(item.price * drift));
				long sell = Math.max(1, Math.round(buy * (1.02 + margin + r.nextGaussian() * 0.022)));
				flip(account, id, 1 + r.nextInt(item.lot), buy, sell, at - d * 24 * H - r.nextInt(12 * 60) * MIN, (1 + r.nextInt(20)) * H);
			}
		}
	}

	// ---- building ----------------------------------------------------------------------------------------------------

	/** Toronto time in the shown month. */
	private long day(int day, int hour, int minute)
	{
		LocalDateTime month = LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(at), ZONE);
		return LocalDateTime.of(month.getYear(), month.getMonthValue(), day, hour, minute).atZone(ZONE).toInstant().toEpochMilli();
	}

	/** Bought {@code took} before it sold; {@code fills}: the sale's parts, an hour apart, the last one at {@code soldAt}. */
	private void flip(String account, int item, long qty, long buy, long sell, long soldAt, long took, long... fills)
	{
		long[] parts = fills.length == 0 ? new long[]{qty} : fills;
		trade(account, item, true, buy, soldAt - took - (parts.length - 1) * H, qty);
		trade(account, item, false, sell, soldAt - (parts.length - 1) * H, parts);
	}

	private String trade(String account, int item, boolean buy, long each, long when, long... fills)
	{
		String id = "t" + ids++;
		List<LedgerRecord> out = lines.computeIfAbsent(account, a -> new ArrayList<>());
		long total = 0;
		for (long f : fills)
		{
			total += f;
		}
		long qty = 0;
		for (int i = 0; i < fills.length; i++)
		{
			long t = when + i * H;
			qty += fills[i];
			out.add(TradeRecord.builder().id(id).account(account).itemId(item).buy(buy).slot(0).offerPrice(each).totalQty(total)
				.filledQty(qty).spent(qty * each).state(qty == total ? TradeState.COMPLETE : TradeState.ACTIVE).createdAt(when - 1000)
				.updatedAt(t).source("plugin").build());
			out.add(FillRecord.builder().tradeId(id).seq(i).account(account).itemId(item).buy(buy).qty(fills[i])
				.spent(fills[i] * each).atMin(t).atMax(t).quality(Quality.LIVE).build());
		}
		return id;
	}

	private void recipeAgs(String account, long hilt, long blade, long sold, long when)
	{
		trade(account, HILT, true, hilt, when - 5 * H, 1);
		trade(account, BLADE, true, blade, when - 4 * H, 1);
		String sale = trade(account, AGS, false, sold, when, 1);
		recipe(account, sale, RecipeNode.builder().itemId(AGS).qty(1L).child(RecipeNode.builder().itemId(HILT).qty(1L).build())
			.child(RecipeNode.builder().itemId(BLADE).qty(1L).build()).build(), 1);
	}

	/** Four doses for every three. */
	private void brews(String account, long made, long three, long four, long when)
	{
		trade(account, BREW3, true, three, when - 5 * H, made * 4 / 3);
		String sale = trade(account, BREW4, false, four, when, made);
		recipe(account, sale, RecipeNode.builder().itemId(BREW4).qty(made).child(RecipeNode.builder().itemId(BREW3).qty(made * 4 / 3).build())
			.build(), made);
	}

	private void recipe(String account, String sale, RecipeNode tree, long qty)
	{
		recipes.add(DecisionRecord.builder().id("r" + sale).account(account).type(DecisionType.EDIT).op(DecisionOp.RECIPE).ref("f:" + sale + ":0")
			.from(0L).to(qty).pinned(true).madeAt(at).origin(Origin.USER).tree(tree).build());
	}

	private ProfitLedger start()
	{
		try
		{
			setUpClients();
			seedAs(801, NOVITAS, "Novitas");
			seedAs(802, PAK_HEM, "Pak hem");
			seedAs(803, null, WAITING);
			Client c = client();
			awaitUpgraded(c, "Novitas");
			awaitUpgraded(c, "Pak hem");
			c.rt.onLogin(NOVITAS, "Novitas", at);
			for (Map.Entry<String, List<LedgerRecord>> e : lines.entrySet())
			{
				e.getValue().sort(Comparator.comparingLong(r -> r instanceof FillRecord ? ((FillRecord) r).getAtMax() : ((TradeRecord) r).getUpdatedAt()));
				c.rt.engine().append(e.getKey(), e.getValue()).join();
			}
			for (DecisionRecord d : recipes)
			{
				c.rt.engine().apply(d.getAccount(), d, d.getTree().getItemId()).join();
			}
			LedgerSidebarSource s = new LedgerSidebarSource(() -> c.rt, host(), prices(), new AccountDirectory(() -> c.rt), ProfitLedger::name);
			service = new UnresolvedService(c.rt.engine(), UnresolvedService.Options.builder().recipes(new RecipeIndex(() -> null))
				.itemNames(ProfitLedger::name).accountNames(a -> a).limits(id -> null).lastSeen(() -> 0L).saveLastSeen(x -> { }).build());
			UnresolvedSidebar queue = new UnresolvedSidebar(service, c.rt.engine(), UnresolvedSidebar.Options.builder()
				.accountNames(a -> a).sessionStart(x -> 0L).hiddenBefore(x -> null).build());
			service.start();
			await("the queue", () -> service.view().isComplete());
			ledger = queue.ledger(s);
			unresolved = queue;
			actions = queue.actions(s);
			return this;
		}
		catch (IOException | InterruptedException e)
		{
			throw new IllegalStateException(e);
		}
	}

	private void seedAs(long seed, String hash, String name) throws IOException
	{
		String as = seed(seed, 0, hash == null ? "0" : hash);
		java.nio.file.Path from = root.resolve(as + ".json");
		com.google.gson.JsonObject file = new com.google.gson.JsonParser().parse(new String(java.nio.file.Files.readAllBytes(from),
			java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject();
		// the generator always adds a few trades of its own
		file.add("trades", new com.google.gson.JsonArray());
		file.add("recipeFlipGroups", new com.google.gson.JsonArray());
		if (hash == null)
		{
			file.remove("accountId");
		}
		java.nio.file.Files.delete(from);
		java.nio.file.Files.write(root.resolve(name + ".json"), file.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
		v1MayChange(root.resolve(name + ".json"));
	}

	private LedgerSidebarSource.Host host()
	{
		return new LedgerSidebarSource.Host()
		{
			@Override
			public Long hiddenBefore(String accountId)
			{
				return hidden.get(accountId);
			}

			@Override
			public void setHiddenBefore(String accountId, Long ms)
			{
				hidden.put(accountId, ms);
			}

			@Override
			public ZoneId zone()
			{
				return ZONE;
			}

			@Override
			public boolean whatsNewSeen()
			{
				return true;
			}
		};
	}

	/** Prices to value the stock at. */
	private LiveSnapshotProvider prices()
	{
		Map<Integer, MarketPrices> market = new HashMap<>();
		MarketPrices.Window none = new MarketPrices.Window(null, 0, null, 0);
		ITEMS.forEach((id, i) -> market.put(id, new MarketPrices(id, i.price * 1_021 / 1_000, at / 1000, i.price * 99 / 100, at / 1000, none, none, none)));
		LiveSnapshot base = LiveSnapshot.EMPTY;
		LiveSnapshot snap = new LiveSnapshot(1, at, NOVITAS, Collections.emptyMap(), base.getSlots(), SessionTotals.EMPTY,
			Collections.emptyMap(), market, Collections.emptyList());
		return new LiveSnapshotProvider()
		{
			@Override
			public LiveSnapshot current()
			{
				return snap;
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
	}

	public void close()
	{
		service.close();
		tearDownClients();
	}
}
