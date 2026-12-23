package com.flippingutilities.v2.ingame;

import com.flippingutilities.model.Option;
import com.flippingutilities.sync.Trade;
import com.flippingutilities.v2.live.LimitInfo;
import com.flippingutilities.v2.live.LiveSnapshot;
import com.flippingutilities.v2.live.MarketPrices;
import com.flippingutilities.v2.live.OpenLotReplay;
import com.flippingutilities.v2.live.SlotView;
import com.flippingutilities.v2.live.SnapshotBuilder;
import com.flippingutilities.v2.live.TestSnapshots;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** The mockup-08 scenario as a real snapshot (items, positions, slots, wiki prices), for tests and renders. */
public final class W11Fixtures
{
	public static final long NOW = 1_797_000_000_000L;
	public static final String ACC = "Novitas";
	public static final int AGS = 11802;
	public static final int TBOW = 20997;
	public static final int RAPIER = 22324;
	public static final int WHIP = 4151;
	public static final int NATURE = 561;
	public static final int SCALES = 12934;
	static final long MIN = 60_000;
	static final long HOUR = 60 * MIN;

	static final long IDLE = 15 * MIN;

	private W11Fixtures()
	{
	}

	static Trade t(String id, int item, boolean buy, long qty, long spent, long at, String state)
	{
		Trade t = new Trade();
		t.setId(id);
		t.setAccountId(ACC);
		t.setItemId(item);
		t.setBuy(buy);
		t.setFilledQty(qty);
		t.setTotalQty(qty);
		t.setSpent(spent);
		t.setState(state);
		t.setCreatedAt(at);
		t.setUpdatedAt(at);
		return t;
	}

	static MarketPrices market(int item, long low, long high, long ageSec, long vol24)
	{
		long t = NOW / 1000 - ageSec;
		MarketPrices.Window w = new MarketPrices.Window(high, vol24 / 48, low, vol24 / 48);
		MarketPrices.Window d = new MarketPrices.Window(high, vol24 / 2, low, vol24 / 2);
		return new MarketPrices(item, high, t, low, t, w, w, d);
	}

	public static List<Option> options()
	{
		return com.flippingutilities.v2.ingame.OptionMigration.defaults();
	}

	static OfferContext context(boolean buy)
	{
		OfferContext.OfferContextBuilder b = OfferContext.builder().itemId(AGS).itemName("Armadyl godsword").buy(buy).geLimit(8).nowMs(NOW);
		return buy ? b.price(14_810_001).quantity(5).coins(80_000_000).slot(-1).build()
			: b.price(15_209_999).quantity(2).coins(1_000_000).slot(0).build();
	}

	public static LiveSnapshot snapshot()
	{
		Map<Integer, List<Trade>> trades = new HashMap<>();
		trades.put(AGS, Arrays.asList(
			t("ags-b1", AGS, true, 2, 29_300_000L, NOW - 50 * HOUR, Trade.COMPLETE),
			t("ags-b2", AGS, true, 1, 14_700_000L, NOW - 3 * HOUR, Trade.COMPLETE)));
		trades.put(TBOW, new ArrayList<>());
		trades.put(RAPIER, Arrays.asList(
			t("rap-b1", RAPIER, true, 1, 25_400_000L, NOW - 9 * HOUR - 4 * MIN, Trade.COMPLETE),
			t("rap-s1", RAPIER, false, 1, 26_950_000L, NOW - MIN / 2, Trade.COMPLETE)));
		trades.put(WHIP, Arrays.asList(
			t("whip-b1", WHIP, true, 5, 5 * 1_640_000L, NOW - 6 * HOUR, Trade.COMPLETE),
			t("whip-s1", WHIP, false, 2, 2 * 1_742_000L, NOW - 47 * MIN, Trade.ACTIVE)));
		trades.put(NATURE, Arrays.asList(
			t("nat-b1", NATURE, true, 8_400, 8_400L * 112, NOW - MIN, Trade.ACTIVE)));
		trades.put(SCALES, Arrays.asList(
			t("sc-b1", SCALES, true, 20_000, 20_000L * 160, NOW - 2 * MIN, Trade.COMPLETE)));

		Map<Integer, String> names = new HashMap<>();
		names.put(AGS, "Armadyl godsword");
		names.put(TBOW, "Twisted bow");
		names.put(RAPIER, "Ghrazi rapier");
		names.put(WHIP, "Abyssal whip");
		names.put(NATURE, "Nature rune");
		names.put(SCALES, "Zulrah's scales");

		Map<Integer, TestSnapshots.ItemState> items = new HashMap<>();
		trades.forEach((id, list) -> items.put(id, new TestSnapshots.ItemState(ACC, id, names.get(id), OpenLotReplay.replay(list))));
		Map<String, Map<Integer, TestSnapshots.ItemState>> byAcc = new HashMap<>();
		byAcc.put(ACC, items);

		Map<Integer, MarketPrices> market = new HashMap<>();
		market.put(AGS, market(AGS, 14_810_000, 15_210_000, 120, 1_200));
		market.put(TBOW, market(TBOW, 1_470_000_000L, 1_477_200_000L, 120, 40));
		market.put(RAPIER, market(RAPIER, 26_600_000, 26_950_000, 60, 300));
		market.put(WHIP, market(WHIP, 1_700_000, 1_730_000, 300, 9_000));
		market.put(NATURE, market(NATURE, 112, 118, 30, 4_000_000));
		market.put(SCALES, market(SCALES, 158, 163, 30, 9_000_000));

		Map<Integer, LimitInfo> limits = new HashMap<>();
		limits.put(AGS, new LimitInfo(AGS, 8, 3, NOW + 2 * HOUR + 14 * MIN));
		limits.put(NATURE, new LimitInfo(NATURE, 18_000, 8_400, NOW + 3 * HOUR + 40 * MIN));

		List<SnapshotBuilder.SlotInput> slots = Arrays.asList(
			slot(0, AGS, names, false, 15_200_000, 1, 3, NOW - 4 * MIN, SlotView.Phase.ACTIVE, null),
			slot(1, TBOW, names, true, 1_476_000_000L, 0, 1, NOW - 22 * MIN, SlotView.Phase.ACTIVE, null),
			slot(2, RAPIER, names, false, 26_950_000, 1, 1, NOW - MIN / 2, SlotView.Phase.DONE, "rap-s1"),
			slot(3, WHIP, names, false, 1_742_000, 2, 5, NOW - 47 * MIN, SlotView.Phase.ACTIVE, "whip-s1"),
			slot(4, NATURE, names, true, 118, 8_400, 18_000, NOW - MIN, SlotView.Phase.ACTIVE, "nat-b1"),
			slot(5, SCALES, names, true, 160, 20_000, 20_000, NOW - 2 * MIN, SlotView.Phase.DONE, "sc-b1"),
			null, null);

		return TestSnapshots.build(7, NOW, TestSnapshots.Inputs.builder()
			.accountId(ACC)
			.sessionStartMs(NOW - 3 * HOUR)
			.loggedInMs(2 * HOUR + 59 * MIN)
			.items(byAcc)
			.limits(limits)
			.market(market)
			.slots(slots)
			.settings(SnapshotBuilder.Settings.builder().build())
			.build());
	}

	static SnapshotBuilder.SlotInput slot(int i, int item, Map<Integer, String> names, boolean buy, long price, long filled,
										  long total, long last, SlotView.Phase phase, String tradeId)
	{
		return SnapshotBuilder.SlotInput.builder().index(i).itemId(item).itemName(names.get(item)).buy(buy).phase(phase)
			.listedPrice(price).filledQty(filled).totalQty(total).spent(filled * price).lastActivityAt(last)
			.tradeId(tradeId).build();
	}
}
