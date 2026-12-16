package com.flippingutilities.flips;

import com.flippingutilities.model.Flip;
import com.flippingutilities.model.HistoryManager;
import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.sync.Trade;
import com.flippingutilities.sync.TradeMapper;
import lombok.Getter;

import com.flippingutilities.utilities.TimeRange;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;

/**
 * The flip numbers the stats views show for one item over a time interval, computed with the selected
 * {@link FlipAlgorithm}.
 * <ul>
 *     <li>{@link FlipAlgorithm#LEGACY}: exactly the previous behaviour (legacy totals over the interval's offers).</li>
 *     <li>{@link FlipAlgorithm#FIFO_V2}: v2 over the item's whole history, keeping flips closed in the interval.</li>
 *     <li>{@link FlipAlgorithm#HYBRID}: the legacy numbers of the interval's offers from before the cutover, plus the
 *     v2 flips closed in the interval at or after the cutover.</li>
 * </ul>
 * Excluded offers are ignored by every algorithm.
 */
@Getter
public class ItemFlipStats
{
	private long profit;
	/** Cost of the flipped items. */
	private long expense;
	/** Post-tax proceeds of the flipped items. */
	private long revenue;
	private long quantity;
	private final List<Flip> flips = new ArrayList<>();

	/**
	 * @param history the item's whole history, already adjusted for recipe flips (partial offers)
	 */
	public static ItemFlipStats compute(FlipAlgorithm algorithm, Instant hybridCutover, List<OfferEvent> history, Instant startOfInterval)
	{
		return compute(algorithm, hybridCutover, history, TimeRange.from(startOfInterval));
	}

	/**
	 * @param history the item's whole history, already adjusted for recipe flips (partial offers)
	 * @param range   flips are counted when they close inside this range
	 */
	public static ItemFlipStats compute(FlipAlgorithm algorithm, Instant hybridCutover, List<OfferEvent> history, TimeRange range)
	{
		ItemFlipStats stats = new ItemFlipStats();
		List<OfferEvent> included = history.stream().filter(o -> o != null && !o.isExcluded()).collect(Collectors.toList());
		List<OfferEvent> inInterval = included.stream().filter(o -> range.contains(o.getTime())).collect(Collectors.toList());

		switch (algorithm)
		{
			case LEGACY:
				stats.addLegacy(inInterval);
				break;
			case FIFO_V2:
				stats.addV2(included, range, Long.MIN_VALUE);
				break;
			case HYBRID:
				//no cutover yet: everything is legacy
				long cutover = hybridCutover == null ? Long.MAX_VALUE : hybridCutover.toEpochMilli();
				stats.addLegacy(inInterval.stream().filter(o -> o.getTime().toEpochMilli() < cutover).collect(Collectors.toList()));
				stats.addV2(included, range, cutover);
				break;
		}
		stats.flips.sort(Comparator.comparing(Flip::getTime));
		return stats;
	}

	private void addLegacy(List<OfferEvent> offers)
	{
		if (offers.isEmpty())
		{
			return;
		}
		long legacyRevenue = HistoryManager.getValueOfMatchedOffers(offers, false);
		long legacyExpense = HistoryManager.getValueOfMatchedOffers(offers, true);
		profit += legacyRevenue - legacyExpense;
		revenue += legacyRevenue;
		expense += legacyExpense;
		quantity += HistoryManager.countFlipQuantity(offers);
		flips.addAll(HistoryManager.getFlips(offers));
	}

	private void addV2(List<OfferEvent> history, TimeRange range, long cutover)
	{
		List<Trade> trades = history.stream()
			.filter(o -> o.getCurrentQuantityInTrade() > 0)
			.map(o -> TradeMapper.toTrade(o, o.getMadeBy(), null))
			.collect(Collectors.toList());
		for (ComputedFlip f : FlipCalculator.compute(FlipAlgorithm.FIFO_V2, null, trades).getFlips())
		{
			if (!range.contains(Instant.ofEpochMilli(f.getClosedAt())) || f.getClosedAt() < cutover)
			{
				continue;
			}
			profit += f.getProfit();
			expense += f.getBuyTotal();
			revenue += f.getSellTotal() - f.getTax();
			quantity += f.getQty();
			flips.add(toDisplayFlip(f));
		}
	}

	static Flip toDisplayFlip(ComputedFlip f)
	{
		return new Flip((double) f.getBuyTotal() / f.getQty(), (double) (f.getSellTotal() - f.getTax()) / f.getQty(),
			f.getQty(), Instant.ofEpochMilli(f.getClosedAt()), f.isMarginCheck(), false);
	}
}
