package com.flippingutilities.v2.ui.sample;

import com.flippingutilities.v2.live.LiveTax;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.LiveSource;
import com.flippingutilities.v2.ui.model.SessionStrip;
import com.flippingutilities.v2.ui.model.SidebarActions;
import com.flippingutilities.v2.ui.model.SlotRow;
import com.flippingutilities.v2.ui.model.SlotState;
import com.flippingutilities.v2.ui.model.TradeSnapshot;
import com.flippingutilities.v2.ui.model.WatchRow;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Trade tab scenes for renders and tests. A scene is written as raw facts (wiki prices, what is held at what cost,
 * the offers); every shown number (margin, tax, break-even, profit, outbid) is computed from them with the live
 * loop's own rules ({@code SnapshotBuilder}, {@link LiveTax}), so no two figures of a scene contradict each other.
 */
public final class TradeScenes implements LiveSource
{
	static final long MIN = 60_000L;
	static final long H = 60 * MIN;
	static final long D = 24 * H;
	/** The plugin's default "Idle after". */
	static final long IDLE = 15 * MIN;

	/** One item: the wiki's prices, the account's position and its GE limit. Ages are millis before now. */
	private static final class Item
	{
		int id;
		String name;
		long low;
		long high;
		long priceAge = 2 * MIN;
		Long volume;
		long held;
		long cost;
		int limit;
		Integer used;
		Long resetIn;
		Long lastProfit;
		Long lastFlipAge;
		boolean star;
		long activity = D;

		Item(int id, String name)
		{
			this.id = id;
			this.name = name;
		}

		Item prices(long low, long high)
		{
			this.low = low;
			this.high = high;
			return this;
		}

		Item priceAge(long priceAge)
		{
			this.priceAge = priceAge;
			return this;
		}

		Item volume(long volume)
		{
			this.volume = volume;
			return this;
		}

		Item limit(int limit)
		{
			this.limit = limit;
			return this;
		}

		Item activity(long activity)
		{
			this.activity = activity;
			return this;
		}

		Item held(long held, long cost)
		{
			this.held = held;
			this.cost = cost;
			return this;
		}

		Item used(int used, long resetIn)
		{
			this.used = used;
			this.resetIn = resetIn;
			return this;
		}

		Item lastFlip(long lastProfit, long lastFlipAge)
		{
			this.lastProfit = lastProfit;
			this.lastFlipAge = lastFlipAge;
			return this;
		}

		Item starred()
		{
			this.star = true;
			return this;
		}
	}

	private final long now;
	private final Map<Integer, Item> items = new LinkedHashMap<>();
	private final List<SlotRow> slots = new ArrayList<>();
	private SessionStrip session;
	private boolean live = true;

	private TradeScenes(long now)
	{
		this.now = now;
		this.session = new SessionStrip(0, null, 0, now);
	}

	// ---- scenes ------------------------------------------------------------------------------------------------

	/** A mid-size flipper three hours in: every slot state, two empty slots, eight watched items. */
	public static TradeScenes working(long now)
	{
		TradeScenes s = new TradeScenes(now);
		s.add(new Item(11802, "Armadyl godsword").prices(14_810_000, 15_210_000).volume(1_200L).held(2, 29_300_000).limit(8).used(5, 2 * H + 14 * MIN).lastFlip(952_000L, 2 * D).activity(4 * MIN));
		s.add(new Item(20997, "Twisted bow").prices(1_470_000_000L, 1_502_000_000L).volume(40L).limit(8)
			.activity(22 * MIN).priceAge(41 * MIN));
		s.add(new Item(22324, "Ghrazi rapier").prices(26_400_000, 27_090_000).volume(410L).held(4, 104_480_000).limit(8).used(2, 3 * H).lastFlip(1_011_000L, MIN / 2).activity(MIN / 2).starred());
		s.add(new Item(4151, "Abyssal whip").prices(1_700_000, 1_730_000).volume(24_000L).held(3, 4_920_000)
			.limit(70).used(5, 40 * MIN).lastFlip(134_320L, 47 * MIN).activity(47 * MIN));
		s.add(new Item(561, "Nature rune").prices(112, 118).volume(4_100_000L).held(8_400, 8_400 * 115L)
			.limit(18_000).used(8_400, 3 * H + 40 * MIN).lastFlip(61_300L, D).activity(MIN));
		s.add(new Item(12934, "Zulrah's scales").prices(158, 166).volume(9_000_000L).held(20_000, 3_160_000)
			.limit(30_000).used(20_000, 3 * H + 52 * MIN).activity(2 * MIN));
		s.add(new Item(12926, "Toxic blowpipe").prices(3_410_000, 3_530_000).volume(3_100L).limit(8).used(8, 55 * MIN).lastFlip(120_000L, 5 * D).activity(5 * D).starred());
		s.add(new Item(6685, "Saradomin brew(4)").prices(4_890, 4_990).volume(1_100_000L).limit(2_000)
			.priceAge(9 * H).activity(6 * D));
		s.offer(false, 11802, 1, 3, 15_200_000, 4 * MIN, false, 480_000L);
		s.offer(true, 20997, 0, 1, 1_476_000_000L, 22 * MIN, false, null);
		s.offer(false, 22324, 1, 1, 26_950_000, MIN / 2, true, 1_011_000L);
		s.offer(false, 4151, 2, 5, 1_742_000, 47 * MIN, false, 134_320L);
		s.offer(true, 561, 8_400, 18_000, 115, MIN, false, null);
		s.offer(true, 12934, 20_000, 20_000, 158, 2 * MIN, true, null);
		// 480,000 + 1,011,000 + 134,320 over 2h59
		s.session = new SessionStrip(1_625_320, 544_800L, 9_820_000, now - 3 * H, 3, 0, 2 * H + 59 * MIN);
		return s;
	}

	/** Eight slots and twenty watched items with long names, huge and tiny values, missing prices and buys. */
	public static TradeScenes busy(long now)
	{
		TradeScenes s = new TradeScenes(now);
		s.add(new Item(26378, "Torva platebody (damaged)").prices(486_500_000, 498_900_000).volume(61L).held(2, 1_012_000_000L).limit(8).used(8, 12 * MIN).lastFlip(-11_240_000L, 9 * D).activity(38 * MIN)
			.starred());
		s.add(new Item(20997, "Twisted bow").prices(1_470_000_000L, 1_502_000_000L).volume(40L).held(1, 1_519_000_000L).limit(8).used(1, H).lastFlip(-48_600_000L, 12 * D).activity(3 * H).starred());
		s.add(new Item(22325, "Scythe of vitur (uncharged)").prices(1_598_000_000L, 1_639_000_000L).volume(33L)
			.limit(8).activity(5 * MIN).starred());
		s.add(new Item(21034, "Dexterous prayer scroll").prices(26_010_000, 26_800_000).volume(540L).held(3, 77_100_000).limit(8).used(6, 3 * H + 4 * MIN).lastFlip(284_000L, 7 * H).activity(71 * MIN));
		s.add(new Item(855, "Yew longbow").prices(731, 748).volume(1_900_000L).held(11_000, 11_000 * 729L)
			.limit(18_000).used(18_000, 26 * MIN).lastFlip(-1_200L, 3 * H).activity(8 * MIN));
		s.add(new Item(526, "Bones").limit(3_000).used(3_000, 2 * H).activity(3 * MIN));
		s.add(new Item(2, "Steel cannonball").prices(271, 279).volume(41_000_000L).held(1_250_000, 1_250_000 * 268L).limit(11_000).used(11_000, 3 * H + 58 * MIN).lastFlip(3_310_000L, 20 * MIN).activity(2 * MIN).starred());
		s.add(new Item(12924, "Toxic blowpipe (empty)").prices(3_350_000, 3_468_000).volume(1_650L).held(1, 3_361_000).limit(8).used(1, 3 * H + 51 * MIN).activity(9 * MIN));
		s.add(new Item(11832, "Bandos chestplate").prices(17_960_000, 19_400_000).volume(880L).held(3, 52_800_000).limit(8).lastFlip(1_310_000L, 3 * D).activity(3 * D).starred());
		s.add(new Item(13652, "Dragon claws").prices(43_900_000, 45_100_000).volume(1_400L).limit(8)
			.lastFlip(690_000L, 4 * D).activity(4 * D));
		s.add(new Item(26233, "Ancient godsword").prices(61_000_000, 62_900_000).volume(210L).limit(8).activity(4 * D));
		s.add(new Item(21003, "Elder maul").prices(1_150_000, 1_204_000).volume(300L).limit(8).priceAge(26 * H)
			.activity(5 * D));
		s.add(new Item(560, "Death rune").prices(178, 181).volume(12_000_000L).limit(25_000).activity(5 * D));
		s.add(new Item(565, "Blood rune").prices(241, 246).volume(9_800_000L).limit(25_000).lastFlip(84_000L, 6 * D).activity(6 * D));
		s.add(new Item(13190, "Old school bond").prices(9_080_000, 9_380_000).volume(6_400L).held(5, 44_500_000).limit(100).activity(8 * D).starred());
		s.add(new Item(536, "Dragon bones").prices(2_410, 2_475).volume(1_250_000L).limit(7_500).activity(9 * D));
		s.add(new Item(11804, "Bandos godsword").prices(9_100_000, 9_260_000).volume(700L).limit(8).activity(9 * D));
		s.add(new Item(11806, "Saradomin godsword").prices(31_200_000, 32_000_000).volume(260L).limit(8)
			.activity(14 * MIN));
		s.add(new Item(1777, "Bow string").prices(98, 103).volume(7_700_000L).limit(13_000).activity(12 * D));
		s.add(new Item(6685, "Saradomin brew(4)").prices(4_890, 4_990).volume(1_100_000L).limit(2_000)
			.activity(13 * D).starred());
		s.offer(false, 26378, 0, 2, 512_000_000, 38 * MIN, false, null);
		s.offer(true, 22325, 0, 1, 1_600_100_000L, 5 * MIN, false, null);
		s.offer(false, 21034, 1, 4, 26_790_000, 71 * MIN, false, 512_000L);
		s.offer(true, 855, 11_000, 18_000, 729, 8 * MIN, false, null);
		s.offer(true, 526, 1_200, 3_000, 95, 3 * MIN, false, null);
		s.offer(false, 2, 750_000, 2_000_000, 279, 2 * MIN, false, 3_310_000L);
		s.offer(true, 12924, 1, 1, 3_361_000, 9 * MIN, true, null);
		s.offer(false, 11806, 1, 1, 31_990_000, 14 * MIN, true, null);
		// 6h05 logged in
		s.session = new SessionStrip(-128_400_000, -21_106_849L, -112_600_000, now - 7 * H, 11, 2, 6 * H + 5 * MIN);
		return s;
	}

	/** Back at the desk: every offer finished, nothing running. */
	public static TradeScenes allDone(long now)
	{
		TradeScenes s = working(now);
		s.slots.clear();
		s.offer(false, 11802, 2, 2, 15_200_000, 34 * MIN, true, 480_000L);
		s.offer(false, 22324, 1, 1, 26_950_000, 21 * MIN, true, 1_011_000L);
		s.offer(true, 12934, 20_000, 20_000, 158, 2 * MIN, true, null);
		return s;
	}

	/** An offer in each state. */
	public static TradeScenes states(long now)
	{
		TradeScenes s = working(now);
		s.slots.clear();
		s.items.put(526, new Item(526, "Bones").limit(3_000).activity(3 * MIN));
		s.offer(false, 4151, 2, 5, 1_742_000, 47 * MIN, false, 134_320L);
		s.offer(false, 11802, 1, 3, 15_200_000, 4 * MIN, false, 480_000L);
		s.offer(true, 561, 8_400, 18_000, 125, MIN / 2, false, null);
		s.offer(false, 22324, 1, 1, 26_950_000, 2 * MIN, true, 1_011_000L);
		s.offer(true, 12934, 0, 20_000, 160, 22 * MIN, false, null);
		s.offer(true, 526, 0, 900, 95, 3 * MIN, false, null);
		return s;
	}

	/** The selected account isn't the logged-in one (or nobody is logged in): no offers, no limits. */
	public static TradeScenes loggedOut(long now)
	{
		TradeScenes s = working(now);
		s.slots.clear();
		s.live = false;
		s.items.remove(20997);
		s.items.values().forEach(i ->
		{
			i.used = null;
			i.resetIn = null;
		});
		s.session = new SessionStrip(0, null, 9_820_000, now - 3 * H);
		return s;
	}

	/** Logged in for the first time: nothing traded, nothing starred. */
	public static TradeScenes fresh(long now)
	{
		return new TradeScenes(now);
	}

	// ---- building ----------------------------------------------------------------------------------------------

	private void add(Item i)
	{
		items.put(i.id, i);
	}

	/** @param realised what a sell's filled part has made; null for a buy, or when a buy of the sold units is missing */
	private void offer(boolean buy, int item, long filled, long total, long price, long ago, boolean done, Long realised)
	{
		Item i = items.get(item);
		boolean priced = i.low > 0 && i.high > 0;
		long market = buy ? i.low : i.high;
		long outbid = !priced ? 0 : Math.max(0, buy ? market - price : price - market);
		SlotState state = done ? SlotState.DONE : outbid > 0 ? SlotState.OUTBID : ago >= IDLE ? SlotState.IDLE
			: !priced ? SlotState.UNKNOWN : (buy ? price > Math.max(i.low, i.high) : price < Math.min(i.low, i.high)) ? SlotState.OVERCUT
			: SlotState.COMPETITIVE;
		Long profit = null;
		String why = null;
		if (buy)
		{
			if (priced)
			{
				profit = (LiveTax.netUnit(item, i.high, now) - price) * total;
			}
			else
			{
				why = "no wiki price";
			}
		}
		else if (total - filled > i.held || filled > 0 && realised == null)
		{
			why = "missing buy";
		}
		else
		{
			long left = total - filled;
			profit = realised == null ? 0 : realised;
			if (left > 0)
			{
				profit += LiveTax.netUnit(item, price, now) * left - i.cost / i.held * left;
			}
		}
		slots.add(SlotRow.builder().index(slots.size()).state(state).buy(buy).itemId(item).itemName(i.name).filledQty(filled)
			.totalQty(total).listedPrice(price).outbidBy(outbid).marketPrice(priced ? market : null)
			.marketPriceAt(priced ? now - i.priceAge : null).profitIfFilled(profit)
			.resalePrice(buy && priced ? i.high : null).profitUnknownReason(why).lastActivityAt(now - ago).build());
	}

	private WatchRow watch(Item i)
	{
		boolean priced = i.low > 0 && i.high > 0;
		return WatchRow.builder().itemId(i.id).itemName(i.name).starred(i.star)
			.margin(priced ? LiveTax.netUnit(i.id, i.high, now) - i.low : null)
			.held(i.held)
			.limitUsed(i.used).limit(i.limit).limitResetAt(i.resetIn == null ? null : now + i.resetIn)
			.wikiBuy(priced ? i.low : null).wikiSell(priced ? i.high : null).pricesAt(priced ? now - i.priceAge : null)
			.avgCost(i.held > 0 ? i.cost / i.held : null)
			.breakEven(i.held > 0 ? LiveTax.breakEvenSell(i.id, i.cost, i.held, now) : null)
			.ifSoldNow(i.held > 0 && priced ? LiveTax.netUnit(i.id, i.high, now) * i.held - i.cost : null)
			.lastFlipProfit(i.lastProfit).lastFlipAt(i.lastFlipAge == null ? null : now - i.lastFlipAge)
			.volume24h(i.volume).lastActivityAt(now - i.activity).build();
	}

	@Override
	public synchronized TradeSnapshot trade(AccountScope scope, long nowMs)
	{
		List<SlotRow> eight = new ArrayList<>(slots);
		while (eight.size() < 8)
		{
			eight.add(SlotRow.empty(eight.size()));
		}
		List<WatchRow> watch = new ArrayList<>();
		items.values().stream().sorted((a, b) -> Long.compare(a.activity, b.activity)).forEach(i -> watch.add(watch(i)));
		return new TradeSnapshot(session, eight, watch, live);
	}

	public synchronized ActionResult star(int itemId, boolean on)
	{
		Item i = items.get(itemId);
		i.star = on;
		return ActionResult.done((on ? "Starred " : "Unstarred ") + i.name, () -> star(itemId, !on));
	}

	/** {@code base}'s actions, with stars going to this scene. */
	public SidebarActions actions(SidebarActions base)
	{
		return (SidebarActions) Proxy.newProxyInstance(TradeScenes.class.getClassLoader(), new Class<?>[]{SidebarActions.class},
			(p, m, args) -> "setStarred".equals(m.getName()) ? star((Integer) args[1], (Boolean) args[3]) : m.invoke(base, args));
	}
}
