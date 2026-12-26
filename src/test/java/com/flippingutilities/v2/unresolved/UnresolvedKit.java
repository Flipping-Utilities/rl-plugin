package com.flippingutilities.v2.unresolved;

import com.flippingutilities.v2.ledger.IdSource;
import com.flippingutilities.v2.ledger.InMemoryLedgerStore;
import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.ledger.LedgerStore;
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
import com.flippingutilities.v2.recipes.RecipeCatalog;
import com.flippingutilities.v2.recipes.RecipeCatalogService;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.runelite.http.api.RuneLiteAPI;

/** A small profile driven through the real engine and the Unresolved service (inline, in memory). */
final class UnresolvedKit
{
	static final RecipeCatalog CATALOG = RecipeCatalogService.loadBundled(RuneLiteAPI.GSON);
	static final String A = "1000000000000000001";
	static final String B = "1000000000000000002";
	static final long T = 1767225600000L; // 2026-01-01
	static final long H = 3_600_000L;
	static final long D = 24 * H;

	static final Map<Integer, String> NAMES = new HashMap<>();

	static
	{
		NAMES.put(26378, "Torva platebody (damaged)");
		NAMES.put(26394, "Bandosian components");
		NAMES.put(26384, "Torva platebody");
		NAMES.put(20997, "Twisted bow");
		NAMES.put(4151, "Abyssal whip");
		NAMES.put(11802, "Armadyl godsword");
		NAMES.put(6685, "Saradomin brew(4)");
		NAMES.put(6687, "Saradomin brew(3)");
		NAMES.put(561, "Nature rune");
		NAMES.put(22325, "Scythe of vitur");
		NAMES.put(554, "Fire rune");
		NAMES.put(12926, "Toxic blowpipe");
	}

	final LedgerStore store;
	final AtomicLong clock = new AtomicLong(T);
	final LedgerEngine engine;
	final UnresolvedService service;
	private final AtomicInteger seq = new AtomicInteger();
	final Map<Integer, Long> prices = new HashMap<>();
	/** In the ids of a kit that goes on with another one's store: the counts start again. */
	private final String session;

	UnresolvedKit()
	{
		this(new InMemoryLedgerStore());
	}

	UnresolvedKit(LedgerStore store)
	{
		this(store, false);
	}

	/** {@code threaded}: the engine on its ledger thread and the service on its own threads, as in the plugin. */
	UnresolvedKit(LedgerStore store, boolean threaded)
	{
		this(store, threaded, T);
	}

	/** Opened at this time: which trades are recent depends on it. */
	UnresolvedKit(LedgerStore store, boolean threaded, long now)
	{
		this.store = store;
		clock.set(now);
		session = now == T ? "" : Long.toString(now - T, 36) + "_";
		PriceSource ps = (item, at) -> prices.get(item);
		engine = new LedgerEngine(store, LedgerEngine.Options.builder().inline(!threaded).clock(clock::get)
			.ids(IdSource.sequential("x" + session)).prices(ps).build());
		engine.open().join();
		service = new UnresolvedService(engine, options().inline(!threaded).build());
	}

	/** The kit service's options (another service over the same ledger, e.g. with a pass cache). */
	UnresolvedService.Options.OptionsBuilder options()
	{
		AtomicInteger ids = new AtomicInteger();
		PriceSource ps = (item, at) -> prices.get(item);
		return UnresolvedService.Options.builder().recipes(RecipeIndex.of(CATALOG))
			.itemNames(i -> NAMES.getOrDefault(i, "Item " + i)).accountNames(a -> a.equals(A) ? "Main" : "Alt")
			.prices(ps).zone(ZoneOffset.UTC).clock(clock::get).ids(() -> "d" + session + ids.incrementAndGet()).inline(true);
	}

	/** One completed trade (trade line + one fill) at {@code at}. Returns the trade id. */
	String trade(String account, int item, boolean buy, long qty, long unit, long at, boolean legacy)
	{
		String id = (buy ? "b" : "s") + session + seq.incrementAndGet();
		clock.set(Math.max(clock.get(), at));
		List<LedgerRecord> rs = Arrays.asList(
			TradeRecord.builder().id(id).account(account).itemId(item).buy(buy).totalQty(qty).filledQty(qty).spent(qty * unit)
				.state(TradeState.COMPLETE).createdAt(at - 60_000).updatedAt(at).slot(1).build(),
			FillRecord.builder().tradeId(id).seq(0).account(account).itemId(item).buy(buy).qty(qty).spent(qty * unit).atMin(at)
				.atMax(at).quality(legacy ? Quality.LEGACY : Quality.LIVE).build());
		engine.append(account, rs).join();
		return id;
	}

	/**
	 * What one PC saw of a buy of {@code total} at {@code price} each in a GE slot.
	 *
	 * @param seen how many it had, at which time, and 1: while that PC watched, 0: found by a login
	 */
	void order(String account, int item, String id, int slot, long price, long total, long[]... seen)
	{
		List<LedgerRecord> rs = new java.util.ArrayList<>();
		long units = 0, at = 0;
		for (long[] s : seen)
		{
			rs.add(FillRecord.builder().tradeId(id).seq(rs.size()).account(account).itemId(item).buy(true).qty(s[0] - units)
				.spent((s[0] - units) * price).atMin(s[2] == 1 || at == 0 ? s[1] : at).atMax(s[1]).quality(s[2] == 1 ? Quality.LIVE : Quality.OFFLINE).build());
			units = s[0];
			at = s[1];
		}
		clock.set(Math.max(clock.get(), at));
		rs.add(0, TradeRecord.builder().id(id).account(account).itemId(item).buy(true).totalQty(total).filledQty(units).spent(units * price)
			.offerPrice(price).state(units == total ? TradeState.COMPLETE : TradeState.ACTIVE).createdAt(seen[0][1]).updatedAt(at).slot(slot).build());
		engine.append(account, rs).join();
	}

	String buy(String account, int item, long qty, long unit, long at)
	{
		return trade(account, item, true, qty, unit, at, false);
	}

	String sell(String account, int item, long qty, long unit, long at)
	{
		return trade(account, item, false, qty, unit, at, false);
	}

	/** Moves a whole buy to a pool (as the user would from Holdings). */
	void move(String account, int item, String buyTrade, long qty, Pool pool, long at)
	{
		clock.set(Math.max(clock.get(), at));
		engine.apply(account, DecisionRecord.builder().id("mv" + seq.incrementAndGet()).account(account).type(DecisionType.EDIT)
			.op(DecisionOp.MOVE).ref("f:" + buyTrade + ":0").from(0L).to(qty).pool(pool).itemId(item).madeAt(at)
			.origin(Origin.USER).pinned(true).build(), item).join();
	}

	void scan()
	{
		service.fullPass();
	}

	long unresolvedValue(String account)
	{
		long[] u = engine.snapshot().getUnresolved().get(account);
		return u == null ? 0 : u[1];
	}
}
