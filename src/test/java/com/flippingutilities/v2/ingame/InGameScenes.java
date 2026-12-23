package com.flippingutilities.v2.ingame;

import com.flippingutilities.sync.Trade;
import com.flippingutilities.v2.live.LimitInfo;
import com.flippingutilities.v2.live.LiveSnapshot;
import com.flippingutilities.v2.live.MarketPrices;
import com.flippingutilities.v2.live.OpenLotReplay;
import com.flippingutilities.v2.live.SlotView;
import com.flippingutilities.v2.live.SnapshotBuilder;
import com.flippingutilities.v2.live.TestSnapshots;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Snapshots for the in-game renders and their tests, written as raw facts (wiki prices, trades, offers); every figure
 * comes out of the live loop's own rules. {@link #working} and {@link #busy} are the sidebar's scenes of the same name
 * ({@code TradeScenes}), so the two can be laid side by side.
 */
final class InGameScenes
{
	static final long MIN = 60_000L;
	static final long H = 60 * MIN;
	static final long D = 24 * H;
	static final long IDLE = 15 * MIN;
	private static final String ACC = "acc";

	static final int AGS = 11802;
	static final int TBOW = 20997;
	static final int RAPIER = 22324;
	static final int WHIP = 4151;
	static final int NATURE = 561;
	static final int SCALES = 12934;
	static final int SCYTHE = 22325;
	static final int BONES = 526;
	static final int BCP = 11832;

	private final long now;
	private final Map<Integer, String> names = new LinkedHashMap<>();
	private final Map<Integer, List<Trade>> trades = new HashMap<>();
	private final Map<Integer, MarketPrices> market = new HashMap<>();
	private final Map<Integer, LimitInfo> limits = new HashMap<>();
	private final List<SnapshotBuilder.SlotInput> slots = new ArrayList<>();
	private long session = 2 * H + 59 * MIN;
	private int ids;

	private InGameScenes(long now)
	{
		this.now = now;
	}

	private void item(int id, String name, long low, long high, long volume, long priceAge)
	{
		names.put(id, name);
		if (low > 0)
		{
			long t = (now - priceAge) / 1000;
			MarketPrices.Window w = new MarketPrices.Window(high, Math.max(1, volume / 48), low, Math.max(1, volume / 48));
			MarketPrices.Window d = new MarketPrices.Window(high, volume / 2, low, volume / 2);
			market.put(id, new MarketPrices(id, high, t, low, t, w, w, d));
		}
	}

	private void limit(int id, int limit, int used, long resetIn)
	{
		limits.put(id, new LimitInfo(id, limit, used, now + resetIn));
	}

	/** @return the trade's id */
	private String trade(int item, boolean buy, long qty, long spent, long ago, boolean done)
	{
		Trade t = new Trade();
		t.setId("t" + ids++);
		t.setAccountId(ACC);
		t.setItemId(item);
		t.setBuy(buy);
		t.setFilledQty(qty);
		t.setTotalQty(qty);
		t.setSpent(spent);
		t.setState(done ? Trade.COMPLETE : Trade.ACTIVE);
		t.setCreatedAt(now - ago);
		t.setUpdatedAt(now - ago);
		trades.computeIfAbsent(item, k -> new ArrayList<>()).add(t);
		return t.getId();
	}

	private void offer(int item, boolean buy, long filled, long total, long price, Long ago, boolean done, String trade)
	{
		slots.add(SnapshotBuilder.SlotInput.builder().index(slots.size()).itemId(item).itemName(names.get(item)).buy(buy)
			.phase(done ? SlotView.Phase.DONE : SlotView.Phase.ACTIVE).listedPrice(price).filledQty(filled).totalQty(total)
			.spent(filled * price).lastActivityAt(ago == null ? null : Long.valueOf(now - ago)).tradeId(trade).build());
	}

	private LiveSnapshot build()
	{
		Map<Integer, TestSnapshots.ItemState> items = new HashMap<>();
		names.forEach((id, name) -> items.put(id, new TestSnapshots.ItemState(ACC, id, name,
			OpenLotReplay.replay(trades.getOrDefault(id, Collections.emptyList())))));
		while (slots.size() < 8)
		{
			slots.add(null);
		}
		return TestSnapshots.build(1, now, TestSnapshots.Inputs.builder().accountId(ACC).sessionStartMs(now - session - MIN)
			.loggedInMs(session).items(Collections.singletonMap(ACC, items)).limits(limits).market(market).slots(slots).build());
	}

	/** Three hours in: every slot state, two free slots. */
	static LiveSnapshot working(long now)
	{
		InGameScenes s = new InGameScenes(now);
		s.item(AGS, "Armadyl godsword", 14_810_000, 15_210_000, 1_200, 2 * MIN);
		s.item(TBOW, "Twisted bow", 1_470_000_000L, 1_502_000_000L, 40, 41 * MIN);
		s.item(RAPIER, "Ghrazi rapier", 26_400_000, 27_090_000, 410, 2 * MIN);
		s.item(WHIP, "Abyssal whip", 1_700_000, 1_730_000, 24_000, 2 * MIN);
		s.item(NATURE, "Nature rune", 112, 118, 4_100_000, 2 * MIN);
		s.item(SCALES, "Zulrah's scales", 158, 166, 9_000_000, 2 * MIN);
		s.item(BCP, "Bandos chestplate", 17_960_000, 19_400_000, 880, 2 * MIN);
		s.item(SCYTHE, "Scythe of vitur (uncharged)", 1_598_000_000L, 1_639_000_000L, 33, 2 * MIN);
		s.item(26378, "Torva platebody (damaged)", 486_500_000, 498_900_000, 61, 2 * MIN);
		s.trade(AGS, true, 1, 14_416_000, 6 * H, true);
		s.trade(AGS, true, 2, 29_300_000, 5 * H, true);
		String ags = s.trade(AGS, false, 1, 15_200_000, 4 * MIN, false);
		s.trade(RAPIER, true, 1, 25_400_000, 9 * H, true);
		s.trade(RAPIER, true, 4, 104_480_000, 8 * H, true);
		String rapier = s.trade(RAPIER, false, 1, 26_950_000, MIN / 2, true);
		s.trade(WHIP, true, 5, 8_200_000, 6 * H, true);
		String whip = s.trade(WHIP, false, 2, 2 * 1_742_000, 47 * MIN, false);
		String nature = s.trade(NATURE, true, 8_400, 8_400 * 115, MIN, false);
		String scales = s.trade(SCALES, true, 20_000, 20_000 * 158, 2 * MIN, true);
		s.trade(BCP, true, 1, 17_970_000, 4 * D, true);
		s.trade(BCP, false, 1, 19_350_000, 3 * D, true);
		s.limit(AGS, 8, 5, 2 * H + 14 * MIN);
		s.limit(RAPIER, 8, 2, 3 * H);
		s.limit(WHIP, 70, 5, 40 * MIN);
		s.limit(NATURE, 18_000, 8_400, 3 * H + 40 * MIN);
		s.limit(SCALES, 30_000, 20_000, 3 * H + 52 * MIN);
		s.offer(AGS, false, 1, 3, 15_200_000, 4 * MIN, false, ags);
		s.offer(TBOW, true, 0, 1, 1_476_000_000L, 22 * MIN, false, null);
		s.offer(RAPIER, false, 1, 1, 26_950_000, MIN / 2, true, rapier);
		s.offer(WHIP, false, 2, 5, 1_742_000, 47 * MIN, false, whip);
		s.offer(NATURE, true, 8_400, 18_000, 115, MIN, false, nature);
		s.offer(SCALES, true, 20_000, 20_000, 158, 2 * MIN, true, scales);
		return s.build();
	}

	/** Eight slots with long names, billions and single coins, a missing price and a missing buy. */
	static LiveSnapshot busy(long now)
	{
		InGameScenes s = new InGameScenes(now);
		s.session = 6 * H + 5 * MIN;
		s.item(26378, "Torva platebody (damaged)", 486_500_000, 498_900_000, 61, 2 * MIN);
		s.item(SCYTHE, "Scythe of vitur (uncharged)", 1_598_000_000L, 1_639_000_000L, 33, 2 * MIN);
		s.item(21034, "Dexterous prayer scroll", 26_010_000, 26_800_000, 540, 2 * MIN);
		s.item(855, "Yew longbow", 731, 748, 1_900_000, 2 * MIN);
		s.item(BONES, "Bones", 0, 0, 0, 0);
		s.item(2, "Steel cannonball", 271, 279, 41_000_000, 2 * MIN);
		s.item(12924, "Toxic blowpipe (empty)", 3_350_000, 3_468_000, 1_650, 2 * MIN);
		s.item(11806, "Saradomin godsword", 31_200_000, 32_000_000, 260, 2 * MIN);
		s.item(TBOW, "Twisted bow", 1_470_000_000L, 1_502_000_000L, 40, 2 * MIN);
		s.trade(26378, true, 2, 1_012_000_000L, 9 * D, true);
		s.trade(TBOW, true, 1, 1_600_000_000L, 5 * D, true);
		s.trade(TBOW, false, 1, 1_519_000_000L, 5 * H, true);
		s.trade(21034, true, 4, 103_002_000, 7 * H, true);
		String scroll = s.trade(21034, false, 1, 26_790_000, 71 * MIN, false);
		String bow = s.trade(855, true, 11_000, 11_000 * 729, 8 * MIN, false);
		String bones = s.trade(BONES, true, 1_200, 1_200 * 95, 3 * MIN, false);
		s.trade(2, true, 2_000_000, 2_000_000L * 268, 3 * H, true);
		String balls = s.trade(2, false, 750_000, 750_000L * 279, 2 * MIN, false);
		String pipe = s.trade(12924, true, 1, 3_361_000, 9 * MIN, true);
		String sgs = s.trade(11806, false, 1, 31_990_000, 14 * MIN, true);
		s.limit(855, 18_000, 18_000, 26 * MIN);
		s.limit(BONES, 3_000, 3_000, 2 * H);
		s.offer(26378, false, 0, 2, 512_000_000, 38 * MIN, false, null);
		s.offer(SCYTHE, true, 0, 1, 1_600_100_000L, 5 * MIN, false, null);
		s.offer(21034, false, 1, 4, 26_790_000, 71 * MIN, false, scroll);
		s.offer(855, true, 11_000, 18_000, 729, 8 * MIN, false, bow);
		s.offer(BONES, true, 1_200, 3_000, 95, 3 * MIN, false, bones);
		s.offer(2, false, 750_000, 2_000_000, 279, 2 * MIN, false, balls);
		s.offer(12924, true, 1, 1, 3_361_000, 9 * MIN, true, pipe);
		s.offer(11806, false, 1, 1, 31_990_000, 14 * MIN, true, sgs);
		return s.build();
	}

	/** What goes wrong: old wiki prices, cancelled offers with and without fills, no price, a fill that happened while logged out, a loss. */
	static LiveSnapshot odd(long now)
	{
		InGameScenes s = new InGameScenes(now);
		s.session = 11 * MIN;
		s.item(AGS, "Armadyl godsword", 14_810_000, 15_010_000, 1_200, 3 * H);
		s.item(TBOW, "Twisted bow", 1_480_000_000L, 1_502_000_000L, 40, 5 * H);
		s.item(WHIP, "Abyssal whip", 1_700_000, 1_730_000, 24_000, 2 * MIN);
		s.item(NATURE, "Nature rune", 112, 118, 4_100_000, 2 * MIN);
		s.item(BONES, "Bones", 0, 0, 0, 0);
		s.item(RAPIER, "Ghrazi rapier", 26_400_000, 27_090_000, 410, 2 * MIN);
		s.item(BCP, "Bandos chestplate", 17_960_000, 19_400_000, 880, 2 * MIN);
		s.item(SCYTHE, "Scythe of vitur (uncharged)", 1_598_000_000L, 1_639_000_000L, 33, 2 * MIN);
		s.item(26378, "Torva platebody (damaged)", 486_500_000, 498_900_000, 61, 2 * MIN);
		s.trade(AGS, true, 2, 29_300_000, 5 * H, true);
		s.trade(WHIP, true, 10, 16_400_000, 6 * H, true);
		String whip = s.trade(WHIP, false, 4, 4 * 1_742_000, 3 * MIN, true);
		s.trade(RAPIER, true, 2, 56_000_000, 6 * H, true);
		s.offer(AGS, false, 0, 2, 15_200_000, 4 * MIN, false, null);
		s.offer(TBOW, true, 0, 1, 1_476_000_000L, 22 * MIN, false, null);
		s.offer(WHIP, false, 4, 10, 1_742_000, 3 * MIN, true, whip);
		s.offer(NATURE, true, 0, 18_000, 115, MIN, true, null);
		s.offer(BONES, false, 0, 900, 95, 3 * MIN, false, null);
		s.offer(RAPIER, false, 0, 2, 27_000_000, null, false, null);
		s.offer(BCP, true, 0, 1, 18_000_000, 0L, false, null);
		return s.build();
	}

	/** An offer in each state. */
	static LiveSnapshot states(long now)
	{
		InGameScenes s = new InGameScenes(now);
		s.item(WHIP, "Abyssal whip", 1_700_000, 1_730_000, 24_000, 2 * MIN);
		s.item(AGS, "Armadyl godsword", 14_810_000, 15_210_000, 1_200, 2 * MIN);
		s.item(NATURE, "Nature rune", 112, 118, 4_100_000, 2 * MIN);
		s.item(RAPIER, "Ghrazi rapier", 26_400_000, 27_090_000, 410, 2 * MIN);
		s.item(TBOW, "Twisted bow", 1_482_400_000L, 1_502_000_000L, 40, 2 * MIN);
		s.item(SCALES, "Zulrah's scales", 158, 166, 9_000_000, 2 * MIN);
		s.item(BCP, "Bandos chestplate", 17_960_000, 19_400_000, 880, 2 * MIN);
		s.item(BONES, "Bones", 0, 0, 0, 0);
		s.trade(WHIP, true, 5, 8_200_000, 6 * H, true);
		String whip = s.trade(WHIP, false, 2, 2 * 1_742_000, 47 * MIN, false);
		s.trade(AGS, true, 3, 43_716_000, 6 * H, true);
		String ags = s.trade(AGS, false, 1, 15_200_000, 4 * MIN, false);
		s.trade(RAPIER, true, 1, 25_400_000, 9 * H, true);
		String rapier = s.trade(RAPIER, false, 1, 26_950_000, 2 * MIN, true);
		String nature = s.trade(NATURE, true, 8_400, 8_400 * 125, MIN / 2, false);
		s.offer(WHIP, false, 2, 5, 1_742_000, 47 * MIN, false, whip);
		s.offer(AGS, false, 1, 3, 15_200_000, 4 * MIN, false, ags);
		s.offer(NATURE, true, 8_400, 18_000, 125, MIN / 2, false, nature);
		s.offer(RAPIER, false, 1, 1, 26_950_000, 2 * MIN, true, rapier);
		s.offer(TBOW, true, 0, 1, 1_476_000_000L, 5 * MIN, false, null);
		s.offer(SCALES, true, 0, 20_000, 160, 22 * MIN, false, null);
		s.offer(BCP, true, 0, 1, 17_958_880, 8 * MIN, false, null);
		s.offer(BONES, false, 0, 900, 95, 3 * MIN, false, null);
		return s.build();
	}

	/** Logged in for the first time: nothing traded. */
	static LiveSnapshot fresh(long now)
	{
		InGameScenes s = new InGameScenes(now);
		s.session = 0;
		s.item(AGS, "Armadyl godsword", 14_810_000, 15_210_000, 1_200, 2 * MIN);
		return s.build();
	}

	/** An offer being set up. */
	static OfferContext setup(LiveSnapshot snap, long now, int item, String name, boolean buy, long quantity, long price, long coins, int limit)
	{
		return OfferContext.builder().itemId(item).itemName(name).buy(buy).quantity(quantity).price(price).coins(coins).geLimit(limit)
			.nowMs(now).build();
	}

	/** What the search finds for "armadyl": short and long names, a held item, items without a price. */
	static Map<Integer, String> results()
	{
		Map<Integer, String> m = new LinkedHashMap<>();
		m.put(AGS, "Armadyl godsword");
		m.put(BCP, "Bandos chestplate");
		m.put(TBOW, "Twisted bow");
		m.put(SCYTHE, "Scythe of vitur (uncharged)");
		m.put(RAPIER, "Ghrazi rapier");
		m.put(NATURE, "Nature rune");
		m.put(26378, "Torva platebody (damaged)");
		m.put(WHIP, "Abyssal whip");
		m.put(BONES, "Bones");
		return m;
	}
}
