package com.flippingutilities.flips;

import com.flippingutilities.model.Flip;
import com.flippingutilities.model.HistoryManager;
import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.sync.Trade;
import com.flippingutilities.sync.TradeMapper;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * Computes flips from trades with the versioned algorithms of the osrs.cloud player sync contract
 * (prices.osrs.cloud docs/player-sync.md, "Flip algorithms"). The exact semantics, which the site's TypeScript
 * implementation mirrors, are documented in {@code FlipFixturesTest} together with the shared golden fixtures.
 * <p>
 * Every algorithm runs per account + item over the full history it is given; trades that are deleted, excluded or
 * have nothing filled are ignored. Date filters are applied by callers on the results (by closedAt).
 */
public final class FlipCalculator
{
	/** Margin-check pairs: the sell must come within this many ms after the buy (same as legacy). */
	static final long MARGIN_PAIR_WINDOW_MS = 60_000;

	/** Canonical input order: updatedAt, then createdAt, then id. */
	static final Comparator<Trade> BY_TIME = Comparator.comparingLong(Trade::getUpdatedAt)
		.thenComparingLong(Trade::getCreatedAt)
		.thenComparing(Trade::getId);

	/** fifo_v2 replay order: updatedAt, buys before sells at the same instant, then the canonical order. */
	static final Comparator<Trade> REPLAY_ORDER = Comparator.comparingLong(Trade::getUpdatedAt)
		.thenComparing(t -> t.isBuy() ? 0 : 1)
		.thenComparing(BY_TIME);

	/** Output order of flips: closedAt, accountId, itemId, openedAt, qty, buyTotal, sellTotal (then tax, margin). */
	public static final Comparator<ComputedFlip> FLIP_ORDER = Comparator.comparingLong(ComputedFlip::getClosedAt)
		.thenComparing(f -> f.getAccountId() == null ? "" : f.getAccountId())
		.thenComparingInt(ComputedFlip::getItemId)
		.thenComparing(ComputedFlip::getOpenedAt, Comparator.nullsFirst(Comparator.naturalOrder()))
		.thenComparingLong(ComputedFlip::getQty)
		.thenComparingLong(ComputedFlip::getBuyTotal)
		.thenComparingLong(ComputedFlip::getSellTotal)
		.thenComparingLong(ComputedFlip::getTax)
		.thenComparing(ComputedFlip::isMarginCheck);

	private FlipCalculator()
	{
	}

	public static FlipReport compute(FlipAlgorithm algorithm, Long hybridCutoverAt, Collection<Trade> trades)
	{
		FlipReport report = new FlipReport();
		for (List<Trade> group : groupByAccountAndItem(trades).values())
		{
			switch (algorithm)
			{
				case LEGACY:
					report.addAll(legacy(group));
					break;
				case FIFO_V2:
					report.addAll(fifoV2(group));
					break;
				case HYBRID:
					//no cutover yet: everything is still "before" it, so all legacy
					report.addAll(hybrid(group, hybridCutoverAt == null ? Long.MAX_VALUE : hybridCutoverAt));
					break;
			}
		}
		report.getFlips().sort(FLIP_ORDER);
		List<UnmatchedSale> aggregated = aggregate(report.getUnmatched());
		report.getUnmatched().clear();
		report.getUnmatched().addAll(aggregated);
		return report;
	}

	/**
	 * Unmatched sells are reported as one entry per account + item (qty and revenue summed), ordered by accountId
	 * then itemId.
	 */
	static List<UnmatchedSale> aggregate(List<UnmatchedSale> sells)
	{
		Map<String, UnmatchedSale> byKey = new TreeMap<>();
		for (UnmatchedSale u : sells)
		{
			String account = u.getAccountId() == null ? "" : u.getAccountId();
			String key = account + "\u0000" + String.format("%011d", u.getItemId());
			UnmatchedSale entry = byKey.get(key);
			if (entry == null)
			{
				byKey.put(key, new UnmatchedSale(u.getAccountId(), u.getItemId(), u.getQty(), u.getRevenue(), u.getClosedAt()));
			}
			else
			{
				entry.setQty(entry.getQty() + u.getQty());
				entry.setRevenue(entry.getRevenue() + u.getRevenue());
				entry.setClosedAt(Math.max(entry.getClosedAt(), u.getClosedAt()));
			}
		}
		return new ArrayList<>(byKey.values());
	}

	static Map<String, List<Trade>> groupByAccountAndItem(Collection<Trade> trades)
	{
		return trades.stream()
			.filter(t -> !t.isDeleted() && !t.isExcluded() && t.getFilledQty() > 0)
			.sorted(BY_TIME)
			.collect(Collectors.groupingBy(t -> accountKey(t) + "\u0000" + t.getItemId(), TreeMap::new, Collectors.toList()));
	}

	private static String accountKey(Trade t)
	{
		return t.getAccountId() == null ? "" : t.getAccountId();
	}

	// ---------------------------------------------------------------- legacy

	/**
	 * The plugin's historical {@link HistoryManager#getFlips} on the trades (one account + item, chronological),
	 * converted to the normalized form.
	 */
	static FlipReport legacy(List<Trade> group)
	{
		FlipReport report = new FlipReport();
		if (group.isEmpty())
		{
			return report;
		}
		String accountId = group.get(0).getAccountId();
		int itemId = group.get(0).getItemId();
		List<OfferEvent> offers = group.stream()
			.map(t -> TradeMapper.toOfferEvent(t, accountKey(t)))
			.collect(Collectors.toList());
		List<HistoryManager.UnmatchedSell> unmatched = new ArrayList<>();
		for (Flip flip : HistoryManager.getFlips(offers, unmatched))
		{
			report.getFlips().add(normalizeLegacy(flip, accountId, itemId));
		}
		for (HistoryManager.UnmatchedSell u : unmatched)
		{
			//legacy values units at the exact average price, rounded half up
			report.getUnmatched().add(new UnmatchedSale(accountId, itemId, u.quantity,
				Math.round(u.sell.getExactPreTaxPrice() * u.quantity), u.sell.getTime().toEpochMilli()));
		}
		return report;
	}

	/**
	 * Legacy flips carry average prices (doubles, the sell one post-tax). They are turned into totals by rounding
	 * (half up) average * quantity; the tax is the sell's per-item tax * quantity.
	 */
	public static ComputedFlip normalizeLegacy(Flip flip, String accountId, int itemId)
	{
		long qty = flip.getQuantity();
		long buyTotal = Math.round(flip.getBuyPrice() * qty);
		long netSell = Math.round(flip.getSellPrice() * qty);
		long tax = flip.getSellTaxPerItem() * qty;
		Long openedAt = flip.getOpenedAt() == null ? null : flip.getOpenedAt().toEpochMilli();
		return new ComputedFlip(accountId, itemId, qty, buyTotal, netSell + tax, tax, netSell - buyTotal,
			openedAt, flip.getTime().toEpochMilli(), flip.isMarginCheck());
	}

	// ---------------------------------------------------------------- fifo_v2

	private static final class Lot
	{
		final Trade trade;
		long used;

		Lot(Trade trade)
		{
			this.trade = trade;
		}
	}

	/**
	 * margin_then_fifo_v2 on one account + item.
	 */
	static FlipReport fifoV2(List<Trade> group)
	{
		FlipReport report = new FlipReport();
		List<Trade> trades = new ArrayList<>(group);
		trades.sort(BY_TIME);

		List<Trade> marginBuys = new ArrayList<>();
		List<Trade> marginSells = new ArrayList<>();
		List<Trade> pool = new ArrayList<>();
		for (Trade t : trades)
		{
			if (t.isMarginCheck())
			{
				(t.isBuy() ? marginBuys : marginSells).add(t);
			}
			else
			{
				pool.add(t);
			}
		}

		//1. margin checks are paired first, exactly like legacy pairMarginChecks
		int sellIdx = 0;
		int buyIdx;
		for (buyIdx = 0; buyIdx < marginBuys.size(); buyIdx++)
		{
			if (sellIdx == marginSells.size())
			{
				break;
			}
			Trade buy = marginBuys.get(buyIdx);
			Trade sell = marginSells.get(sellIdx);
			long gap = sell.getUpdatedAt() - buy.getUpdatedAt();
			if (gap >= 0 && gap < MARGIN_PAIR_WINDOW_MS)
			{
				long tax = GeTaxPolicy.tradeTax(sell);
				report.getFlips().add(new ComputedFlip(sell.getAccountId(), sell.getItemId(), 1, buy.getSpent(),
					sell.getSpent(), tax, sell.getSpent() - tax - buy.getSpent(), buy.getUpdatedAt(),
					sell.getUpdatedAt(), true));
				sellIdx++;
			}
			else if (gap >= 0)
			{
				pool.add(buy);
			}
			else
			{
				pool.add(sell);
				sellIdx++;
				buyIdx--;
			}
		}
		pool.addAll(marginSells.subList(sellIdx, marginSells.size()));
		pool.addAll(marginBuys.subList(Math.min(buyIdx, marginBuys.size()), marginBuys.size()));

		//2. chronological fifo: a sell can only be funded by buys that came before it
		pool.sort(REPLAY_ORDER);
		Deque<Lot> lots = new ArrayDeque<>();
		for (Trade t : pool)
		{
			if (t.isBuy())
			{
				lots.addLast(new Lot(t));
				continue;
			}
			long q = t.getFilledQty();
			long matched = 0;
			long buyTotal = 0;
			Long openedAt = null;
			while (matched < q && !lots.isEmpty())
			{
				Lot lot = lots.peekFirst();
				long lotQty = lot.trade.getFilledQty();
				long take = Math.min(lotQty - lot.used, q - matched);
				buyTotal += share(lot.trade.getSpent(), lot.used, lot.used + take, lotQty);
				lot.used += take;
				matched += take;
				if (openedAt == null)
				{
					openedAt = lot.trade.getUpdatedAt();
				}
				if (lot.used == lotQty)
				{
					lots.pollFirst();
				}
			}
			long tradeTax = GeTaxPolicy.tradeTax(t);
			if (matched > 0)
			{
				long sellTotal = share(t.getSpent(), 0, matched, q);
				long tax = share(tradeTax, 0, matched, q);
				report.getFlips().add(new ComputedFlip(t.getAccountId(), t.getItemId(), matched, buyTotal, sellTotal,
					tax, sellTotal - tax - buyTotal, openedAt, t.getUpdatedAt(), false));
			}
			if (matched < q)
			{
				report.getUnmatched().add(new UnmatchedSale(t.getAccountId(), t.getItemId(), q - matched,
					share(t.getSpent(), matched, q, q), t.getUpdatedAt()));
			}
		}
		return report;
	}

	/**
	 * The part of a batch total T of Q units that belongs to units [a, b): floor(T*b/Q) - floor(T*a/Q). The parts
	 * of consecutive ranges always add up to T.
	 */
	public static long share(long total, long a, long b, long q)
	{
		return floorMulDiv(total, b, q) - floorMulDiv(total, a, q);
	}

	static long floorMulDiv(long x, long y, long d)
	{
		try
		{
			return Math.floorDiv(Math.multiplyExact(x, y), d);
		}
		catch (ArithmeticException overflow)
		{
			BigInteger[] qr = BigInteger.valueOf(x).multiply(BigInteger.valueOf(y)).divideAndRemainder(BigInteger.valueOf(d));
			BigInteger q = qr[0];
			if (qr[1].signum() != 0 && (qr[1].signum() < 0) != (d < 0))
			{
				q = q.subtract(BigInteger.ONE);
			}
			return q.longValueExact();
		}
	}

	// ---------------------------------------------------------------- hybrid

	/**
	 * Legacy on the trades last updated before the cutover (so those numbers never change), plus fifo_v2 over the
	 * whole history keeping only the flips and unmatched sales closed at or after the cutover. Replaying v2 over the
	 * pre-cutover trades is what rebuilds the v2 open lots at the cutover.
	 */
	static FlipReport hybrid(List<Trade> group, long cutover)
	{
		FlipReport report = new FlipReport();
		List<Trade> beforeCutover = group.stream().filter(t -> t.getUpdatedAt() < cutover).collect(Collectors.toList());
		report.addAll(legacy(beforeCutover));
		FlipReport v2 = fifoV2(group);
		v2.getFlips().stream().filter(f -> f.getClosedAt() >= cutover).forEach(report.getFlips()::add);
		v2.getUnmatched().stream().filter(u -> u.getClosedAt() >= cutover).forEach(report.getUnmatched()::add);
		return report;
	}
}
