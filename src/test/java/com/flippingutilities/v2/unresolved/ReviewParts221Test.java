package com.flippingutilities.v2.unresolved;

import com.flippingutilities.v2.ledger.LedgerPosition;
import com.flippingutilities.v2.ledger.PeriodTotals;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

import static com.flippingutilities.v2.unresolved.UnresolvedKit.A;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.D;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.H;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.T;
import static org.junit.Assert.assertEquals;

/** PR #221: an order recorded in parts has to be asked about, and answered, like the same order recorded in one go. */
public class ReviewParts221Test
{
	/** One order whose fills are recorded at {@code at}, 10 s, 1 min, 5 min and 20 min after each other. */
	private static String order(UnresolvedKit k, String id, int item, boolean buy, long unit, long at, long... parts)
	{
		long total = Arrays.stream(parts).sum();
		long filled = 0;
		long[] gaps = {0, 70_000, 370_000, 1_570_000, 5_170_000, 8_770_000};
		for (int i = 0; i < parts.length; i++)
		{
			filled += parts[i];
			long t = at + gaps[i];
			k.clock.set(Math.max(k.clock.get(), t));
			List<LedgerRecord> rs = Arrays.asList(
				TradeRecord.builder().id(id).account(A).itemId(item).buy(buy).totalQty(total).filledQty(filled).spent(filled * unit)
					.state(filled == total ? TradeState.COMPLETE : TradeState.ACTIVE).createdAt(at - 1_000).updatedAt(t).slot(1).build(),
				FillRecord.builder().tradeId(id).seq(i).account(A).itemId(item).buy(buy).qty(parts[i]).spent(parts[i] * unit).atMin(t).atMax(t)
					.quality(Quality.LIVE).build());
			k.engine.append(A, rs).join();
		}
		return id;
	}

	private static String sold100(long... rebuy)
	{
		UnresolvedKit k = new UnresolvedKit();
		k.buy(A, 4151, 100, 1_600_000L, T - 400 * D);
		k.sell(A, 4151, 100, 1_700_000L, T - 399 * D);
		k.sell(A, 4151, 100, 1_800_000L, T);
		order(k, "again", 4151, true, 1_650_000L, T + 9 * H, rebuy);
		k.scan();
		List<String> out = new ArrayList<>();
		k.service.view().getSuggestions().forEach(s -> out.add(s.getDetector() + " guess=" + s.getGuessChoice()));
		return out.toString();
	}

	/** Sold 100, then bought 100 back for less: "I sold first, then bought it back" is the guess. */
	@Test
	public void boughtBackInParts()
	{
		String once = sold100(100);
		System.out.println("REVIEW221 rebuy once: " + once + "; in parts: " + sold100(20, 20, 30, 30));
		assertEquals(once, sold100(20, 20, 30, 30));
	}

	/** Prayer-potion like: 4 x brew(3) make 3 x brew(4). */
	private static String decant(long bought, long... parts)
	{
		UnresolvedKit k = new UnresolvedKit();
		k.buy(A, 6687, bought, 6_000L, T);
		order(k, "sale", 6685, false, 9_000L, T + H, parts);
		k.scan();
		List<String> how = new ArrayList<>();
		for (int i = 0; i < 6 && !k.service.view().getSuggestions().isEmpty(); i++)
		{
			Suggestion s = k.service.view().getSuggestions().get(0);
			if (!s.getDetector().equals(Det.DECANT))
			{
				how.add("left " + s.getDetector() + " " + s.getQty());
				break;
			}
			how.add(s.getConfidence() + " " + s.getQty() + " about " + s.getRecord().getGp());
			k.service.accept(s.getKey(), s.getGuessChoice(), null, false, false);
			k.scan();
		}
		PeriodTotals.Row t = k.engine.totals(0, Long.MAX_VALUE, Collections.singleton(A)).join().getTotal();
		LedgerPosition three = k.engine.snapshot().position(A, 6687), four = k.engine.snapshot().position(A, 6685);
		return how + " profit=" + t.getProfit() + " tax=" + t.getTax() + " flips=" + t.flips() + " unknown=" + t.getUnknownCount() + " noBuy=" + k.unresolvedValue(A)
			+ " held(3)=" + (three == null ? 0 : three.getHeldQty()) + " held(4)=" + (four == null ? 0 : four.getHeldQty());
	}

	@Test
	public void aDecantSoldInParts()
	{
		String once = decant(100, 75);
		String parts = decant(100, 10, 13, 20, 32);
		System.out.println("REVIEW221 decant once:  " + once + "\nREVIEW221 decant parts: " + parts);
		assertEquals(once, parts);
	}

	/** Whole batches in every part. */
	@Test
	public void aDecantSoldInWholeBatches()
	{
		assertEquals(decant(100, 75), decant(100, 9, 12, 21, 33));
	}
}
