package com.flippingutilities.v2.runtime;

import com.flippingutilities.itemview.MarketQuote;
import com.flippingutilities.v2.live.LimitInfo;
import com.flippingutilities.v2.live.LiveSnapshot;
import com.flippingutilities.v2.live.LiveSnapshotProvider;
import com.flippingutilities.v2.live.MarketPrices;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.MovementKind;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.RecipeNode;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.recipes.CatalogRecipe;
import com.flippingutilities.v2.recipes.RecipeCatalog;
import com.flippingutilities.v2.recipes.RecipeCatalogService;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * A real ledger with hand-made trades for the item page's renders and tests: every figure on the page comes from the
 * engine and the sidebar's own source, so no two of them can contradict each other. Two accounts, "Novitas" (playing)
 * and "Pak hem".
 */
public final class ItemScenes extends MultiClientFixture implements LedgerSidebarSource.Host
{
	public static final String NOVITAS = "7701", PAK_HEM = "7702";
	/** A holding, a loss, a recipe, a deleted trade, a sale without its buy, one kept. */
	public static final int AGS = 11802;
	/** Partly sold at a loss; traded on both accounts. */
	public static final int WHIP = 4151;
	/** Hundreds of flips. */
	public static final int NATURE = 561;
	/** Old prices, one held. */
	public static final int BOW = 20997;
	/** The parts of the recipe. */
	public static final int HILT = 11810, BLADE = 11798;
	public static final int TENTACLE = 12004;
	/** The longest name. */
	public static final int RELIC = 28777;
	/** Traded, without a wiki price. */
	public static final int PAGE = 20718;

	public static final long MIN = 60_000L, HOUR = 60 * MIN, DAY = 24 * HOUR;
	/** This hour (the chart ends at the real time), and a zone in which it is noon, so the days of the scenes don't move. */
	public static final long NOW = System.currentTimeMillis() / HOUR * HOUR;
	public static final ZoneOffset ZONE = ZoneOffset.ofHours(12 - Instant.ofEpochMilli(NOW).atOffset(ZoneOffset.UTC).getHour());

	private static final RecipeCatalog RECIPES = RecipeCatalogService.loadBundled(new Gson());

	private final Map<Integer, long[]> prices = new HashMap<>();
	private final Map<Integer, LimitInfo> limits = new HashMap<>();
	private final Map<Integer, String> names = new HashMap<>();
	private final Set<Integer> stars = new HashSet<>(Collections.singleton(AGS));
	/** "Hide history before" per account. */
	public final Map<String, Long> hidden = new HashMap<>();
	Client client;
	private LedgerSidebarSource source;
	private int ids;
	/** The account playing, or null. */
	public String playing = NOVITAS;

	public static ItemScenes open() throws Exception
	{
		ItemScenes s = bare();
		s.trades();
		return s;
	}

	/** The two accounts, upgraded, without a trade. */
	public static ItemScenes bare() throws Exception
	{
		ItemScenes s = new ItemScenes();
		s.setUpClients();
		s.start();
		return s;
	}

	public void close()
	{
		tearDownClients();
	}

	public LedgerSidebarSource source()
	{
		return source;
	}

	public String name(int itemId)
	{
		return names.getOrDefault(itemId, "Item " + itemId);
	}

	/** An upgraded account that never traded. */
	private void account(String name, String hash) throws IOException
	{
		Path from = root.resolve(seed(Long.parseLong(hash), 1, hash) + ".json");
		JsonObject file = new JsonParser().parse(new String(Files.readAllBytes(from), StandardCharsets.UTF_8)).getAsJsonObject();
		file.add("trades", new JsonArray());
		file.add("recipeFlipGroups", new JsonArray());
		Files.delete(from);
		v1Seen.remove(from);
		Path to = root.resolve(name + ".json");
		Files.write(to, file.toString().getBytes(StandardCharsets.UTF_8));
		v1MayChange(to);
	}

	/** @param age how old the wiki's prices are, {@code low} 0 without any */
	public void item(int id, String name, int limit, int used, long resetIn, long low, long high, long age)
	{
		names.put(id, name);
		limits.put(id, new LimitInfo(id, limit, used, resetIn == 0 ? null : NOW + resetIn));
		if (low > 0)
		{
			prices.put(id, new long[]{low, high, age});
		}
	}

	private void start() throws Exception
	{
		now.set(NOW);
		account("Novitas", NOVITAS);
		account("Pak hem", PAK_HEM);
		client = client();
		awaitUpgraded(client, "Novitas");
		awaitUpgraded(client, "Pak hem");
		LiveSnapshotProvider live = new LiveSnapshotProvider()
		{
			@Override
			public LiveSnapshot current()
			{
				return new LiveSnapshot(1, NOW, playing, Collections.emptyMap(), LiveSnapshot.EMPTY.getSlots(), LiveSnapshot.EMPTY.getSession(),
					playing == null ? Collections.emptyMap() : limits, market(), Collections.emptyList());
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
		source = new LedgerSidebarSource(() -> client.rt, this, live, new AccountDirectory(() -> client.rt), this::name);
	}

	private void trades()
	{
		item(AGS, "Armadyl godsword", 8, 3, 2 * HOUR + 14 * MIN, 14_580_000, 15_210_000, 2 * MIN);
		item(WHIP, "Abyssal whip", 70, 0, 0, 1_700_000, 1_752_000, MIN);
		item(NATURE, "Nature rune", 18_000, 8_400, 2 * HOUR + 30 * MIN, 112, 118, MIN);
		item(BOW, "Twisted bow", 8, 0, 0, 1_470_000_000L, 1_502_000_000L, 9 * HOUR);
		item(HILT, "Armadyl hilt", 8, 0, 0, 13_900_000, 14_250_000, 4 * MIN);
		item(BLADE, "Godsword blade", 8, 0, 0, 600_000, 640_000, 4 * MIN);
		item(TENTACLE, "Kraken tentacle", 10, 0, 0, 610_000, 648_000, 3 * MIN);
		item(RELIC, "Trailblazer reloaded relic hunter (t1) armour set", 5, 0, 0, 9_100_000, 9_640_000, 25 * MIN);
		item(PAGE, "Burnt page", 30_000, 0, 0, 0, 0, 0);
		ags();
		whip();
		natures();
		trade(NOVITAS, BOW, true, 1, 1, 1_455_000_000L, 40 * DAY);
		trade(NOVITAS, PAGE, true, 500, 500, 4_200, 9 * DAY);
		trade(NOVITAS, PAGE, false, 500, 500, 4_390, 8 * DAY);
	}

	private void ags()
	{
		String kept = trade(NOVITAS, AGS, true, 1, 1, 14_100_000, 74 * DAY);
		decide(NOVITAS, AGS, d -> d.madeAt(NOW - 73 * DAY).op(DecisionOp.MOVE).ref("f:" + kept + ":0").from(0L).to(1L).pool(Pool.PERSONAL));
		for (int i = 0; i < 14; i++)
		{
			long at = (62 - i * 4) * DAY;
			long price = 14_300_000 + (i * 37 % 11) * 40_000L;
			int n = 1 + i % 3;
			trade(NOVITAS, AGS, true, n, n, price, at);
			trade(NOVITAS, AGS, false, n, n, price + (i % 5 == 3 ? 90_000 : 520_000 + (i * 53 % 7) * 35_000L), at - 20 * HOUR);
		}
		trade(NOVITAS, AGS, false, 1, 1, 15_310_000, 5 * DAY + 6 * HOUR);
		trade(NOVITAS, HILT, true, 2, 2, 13_800_000, 6 * DAY);
		trade(NOVITAS, BLADE, true, 2, 2, 610_000, 6 * DAY - HOUR);
		String made = trade(NOVITAS, AGS, false, 1, 1, 15_190_000, 3 * DAY + 5 * HOUR);
		decide(NOVITAS, AGS, d -> d.op(DecisionOp.RECIPE).ref("f:" + made + ":0").from(0L).to(1L).pinned(true).tree(RecipeNode.builder().itemId(AGS)
			.qty(1L).child(RecipeNode.builder().itemId(HILT).qty(1L).build()).child(RecipeNode.builder().itemId(BLADE).qty(1L).build()).build()));
		trade(NOVITAS, AGS, true, 2, 2, 14_420_000, 3 * DAY);
		trade(NOVITAS, AGS, false, 2, 2, 15_200_000, 2 * DAY + 2 * HOUR);
		trade(NOVITAS, AGS, true, 1, 1, 14_980_000, 2 * DAY - HOUR);
		trade(NOVITAS, AGS, false, 1, 1, 14_900_000, DAY + 3 * HOUR);
		trade(NOVITAS, AGS, true, 3, 3, 14_650_000, HOUR + 46 * MIN);
		String wrong = trade(NOVITAS, AGS, false, 1, 1, 15_050_000, HOUR + 10 * MIN);
		decide(NOVITAS, AGS, d -> d.op(DecisionOp.DELETE_TRADE).tradeId(wrong));
		trade(NOVITAS, AGS, false, 1, 1, 15_160_000, 47 * MIN);
	}

	private void whip()
	{
		trade(NOVITAS, WHIP, true, 10, 10, 1_800_000, 2 * DAY);
		trade(NOVITAS, WHIP, false, 10, 4, 1_741_000, 5 * HOUR);
		trade(PAK_HEM, WHIP, true, 5, 5, 1_700_000, 3 * DAY);
		trade(PAK_HEM, WHIP, false, 5, 5, 1_762_000, DAY);
	}

	/** Over a year of flips. */
	private void natures()
	{
		List<LedgerRecord> all = new ArrayList<>();
		for (int i = 0; i < 700; i++)
		{
			long at = NOW - DAY - (700 - i) * 14 * HOUR;
			long price = 100 + (i * 7 % 23);
			add(all, NOVITAS, NATURE, true, 9_000, 9_000, price, at);
			add(all, NOVITAS, NATURE, false, 9_000, 9_000, price + 3 + i % 6, at + 5 * HOUR);
		}
		add(all, NOVITAS, NATURE, true, 8_400, 8_400, 113, NOW - 90 * MIN);
		client.rt.engine().append(NOVITAS, all).join();
	}

	/** Appends a trade that ended {@code ago} before now, filled at once; returns its id. */
	public String trade(String account, int item, boolean buy, long total, long filled, long price, long ago)
	{
		List<LedgerRecord> out = new ArrayList<>();
		String id = add(out, account, item, buy, total, filled, price, NOW - ago);
		client.rt.engine().append(account, out).join();
		return id;
	}

	private String add(List<LedgerRecord> out, String account, int item, boolean buy, long total, long filled, long price, long at)
	{
		String id = "s" + ids++;
		out.add(TradeRecord.builder().id(id).account(account).itemId(item).buy(buy).slot(0).offerPrice(price).totalQty(total).filledQty(filled)
			.spent(filled * price).state(filled == total ? TradeState.COMPLETE : TradeState.CANCELLED).createdAt(at - 10 * MIN).updatedAt(at)
			.source("plugin").build());
		out.add(FillRecord.builder().tradeId(id).seq(0).account(account).itemId(item).buy(buy).qty(filled).spent(filled * price).atMin(at).atMax(at)
			.quality(Quality.LIVE).build());
		return id;
	}

	/** Stock that was there before the plugin, of a cost nobody typed. */
	public void unknown(String account, int item, long qty, long ago)
	{
		client.rt.engine().apply(account, MovementRecord.builder().id("m" + ids++).account(account).itemId(item).qty(qty)
			.type(MovementKind.OPENING).at(NOW - ago).build(), item).join();
	}

	/** Puts all of a trade that filled at once in a pool. */
	public void pool(String account, int item, String trade, long qty, Pool pool)
	{
		decide(account, item, d -> d.op(DecisionOp.MOVE).ref("f:" + trade + ":0").from(0L).to(qty).pool(pool));
	}

	void decide(String account, int item, UnaryOperator<DecisionRecord.DecisionRecordBuilder> what)
	{
		client.rt.engine().apply(account, what.apply(DecisionRecord.builder().id("d" + ids++).account(account).type(DecisionType.EDIT)
			.madeAt(NOW).origin(Origin.USER)).build(), item).join();
	}

	private Map<Integer, MarketPrices> market()
	{
		Map<Integer, MarketPrices> out = new HashMap<>();
		prices.forEach((id, p) -> out.put(id, new MarketPrices(id, p[1], (NOW - p[2]) / 1000, p[0], (NOW - p[2]) / 1000, null, null, null)));
		return out;
	}

	/** The wiki's quote as the item page gets it. */
	public MarketQuote quote(int itemId, long volume)
	{
		long[] p = prices.get(itemId);
		return p == null ? new MarketQuote(null, null, null, null, null)
			: new MarketQuote(p[1], p[0], (NOW - p[2]) / 1000, (NOW - p[2] - MIN) / 1000, volume);
	}

	// ---- Host

	@Override
	public Long hiddenBefore(String accountId)
	{
		return hidden.get(accountId);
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

	@Override
	public int buyLimit(int itemId)
	{
		return limits.containsKey(itemId) ? limits.get(itemId).getLimit() : 0;
	}

	@Override
	public List<CatalogRecipe> recipesFor(int itemId)
	{
		return RECIPES.producersOf(itemId);
	}

	@Override
	public Set<Integer> starred(Set<String> accounts)
	{
		return stars;
	}

	@Override
	public Runnable setStarred(Set<String> accounts, int itemId, String name, boolean starred)
	{
		boolean was = starred ? !stars.add(itemId) : stars.remove(itemId);
		return () -> setStarred(accounts, itemId, name, was);
	}
}
