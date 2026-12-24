package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.PeriodTotals;
import com.flippingutilities.v2.ledger.RecipeCatalog;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.HistoryEntry;
import com.flippingutilities.v2.ui.model.HistoryKind;
import com.flippingutilities.v2.ui.model.ItemPageSnapshot;
import com.flippingutilities.v2.ui.model.ItemQuery;
import com.flippingutilities.v2.ui.model.Period;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import static com.flippingutilities.v2.runtime.ItemScenes.HOUR;
import static com.flippingutilities.v2.runtime.ItemScenes.NOVITAS;
import static com.flippingutilities.v2.runtime.ItemScenes.NOW;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

/**
 * A sale made from parts of which there are too few: the item page says the profit of what is known, as the Profit tab does,
 * however the order was recorded.
 */
public class ItemPageSplitsTest
{
	private static final AccountScope ONE = AccountScope.of(NOVITAS);
	private static ItemScenes scenes;
	private static LedgerSidebarSource source;
	private static int nextItem = 30_200;

	@BeforeClass
	public static void open() throws Exception
	{
		scenes = ItemScenes.bare();
		source = scenes.source();
	}

	@AfterClass
	public static void close()
	{
		scenes.close();
	}

	/** One order over some parts, 4 of one item making 3 of the other; the first part is made from it, the later ones follow. */
	private static final class Sale
	{
		final int item = nextItem++;
		final int part = nextItem++;
		final String id = "split-" + item;
		final long total;
		long filled;
		int seq;

		Sale(long total)
		{
			this.total = total;
		}

		void bought(long qty, long price, long ago)
		{
			scenes.trade(NOVITAS, part, true, qty, qty, price, ago);
		}

		void sells(long qty, long ago)
		{
			filled += qty;
			long at = NOW - ago;
			scenes.client.rt.engine().append(NOVITAS, Arrays.asList(
				TradeRecord.builder().id(id).account(NOVITAS).itemId(item).buy(false).slot(0).offerPrice(9_000L).totalQty(total).filledQty(filled)
					.spent(filled * 9_000).state(filled == total ? TradeState.COMPLETE : TradeState.ACTIVE).createdAt(NOW - 40 * HOUR).updatedAt(at)
					.source("plugin").build(),
				FillRecord.builder().tradeId(id).seq(seq++).account(NOVITAS).itemId(item).buy(false).qty(qty).spent(qty * 9_000).atMin(at).atMax(at)
					.quality(Quality.LIVE).build())).join();
			if (seq == 1)
			{
				RecipeCatalog.Template t = new RecipeCatalog.Template("r", item, 3, Collections.singletonList(new RecipeCatalog.Component(part, 4)), 0);
				scenes.client.rt.engine().apply(NOVITAS, RecipeCatalog.decision(UUID.randomUUID().toString(), NOVITAS, t, "f:" + id + ":0", 0, qty, NOW),
					item).join();
			}
		}

		ItemPageSnapshot page(int of)
		{
			return source.item(ONE, of, ItemQuery.all(Period.ALL), NOW);
		}

		PeriodTotals.Row totals()
		{
			return scenes.client.rt.engine().totals(0, Long.MAX_VALUE, Collections.singleton(NOVITAS)).join().getByItem().get(item);
		}

		/** The page's profit is the Profit tab's, its rows add up to it, and no unit sold is on none or two of them. */
		void check(String what)
		{
			ItemPageSnapshot s = page(item);
			PeriodTotals.Row all = totals();
			assertEquals(what + ": " + s.entries(), all.getProfit(), s.getMade() == null ? 0 : s.getMade());
			assertEquals(what, all.getProfit(), s.entries().stream().filter(e -> e.getProfit() != null).mapToLong(HistoryEntry::getProfit).sum());
			assertEquals(what, all.getProfit(), s.getSales().getProfit());
			assertEquals(what + ": " + s.entries(), filled, s.entries().stream()
				.filter(e -> e.getKind() != HistoryKind.HOLDING) // what the last batch made too many
				.mapToLong(HistoryEntry::getQty).sum());
		}
	}

	private static List<String> rows(ItemPageSnapshot s)
	{
		return s.entries().stream().map(e -> e.getKind() + " " + e.getQty() + " " + e.getProfit()).sorted().collect(Collectors.toList());
	}

	/** 75 made from 100, of which 90 were bought: 22 batches make 66, and 2 of the 4 for the next are no batch. */
	@Test
	public void enoughForSomeOfTheBatches()
	{
		Sale s = new Sale(75);
		s.bought(90, 6_000, 6 * HOUR);
		s.sells(75, 5 * HOUR);
		s.check("90 of 100");
		assertEquals(Arrays.asList("RECIPE 66 54120", "RECIPE 9 null"), rows(s.page(s.item)));
		// where they went is one row, as before
		HistoryEntry used = s.page(s.part).entries().stream().filter(e -> e.getKind() == HistoryKind.USED).findFirst().get();
		assertEquals(90, used.getQty());
		assertEquals(1, s.page(s.part).entries().stream().filter(e -> e.getKind() == HistoryKind.USED).count());
		assertNull(used.getProfit());
	}

	/** The row shows a profit; the parts that sell later run short: it stays the same row, with what else is known. */
	@Test
	public void aLaterPartRunsShort()
	{
		Sale s = new Sale(75);
		s.bought(90, 6_000, 6 * HOUR);
		s.sells(30, 5 * HOUR);
		s.check("enough");
		HistoryEntry first = s.page(s.item).entries().get(0);
		assertEquals(Long.valueOf(24_600), first.getProfit());
		s.sells(30, 4 * HOUR);
		s.check("still enough");
		s.sells(15, 3 * HOUR);
		s.check("not any more");
		assertEquals(Arrays.asList("RECIPE 66 54120", "RECIPE 9 null"), rows(s.page(s.item)));
		assertEquals(first.getKey(), s.page(s.item).entries().stream().filter(e -> e.getProfit() != null).findFirst().get().getKey());
	}

	/** Random orders in random parts, over midnight too, with parts bought before and between them: too few, enough, too many. */
	@Test
	public void thePageIsWhatTheProfitTabSays()
	{
		for (int seed = 0; seed < 25; seed++)
		{
			Random r = new Random(seed);
			int parts = 1 + r.nextInt(5);
			long[] qty = new long[parts];
			for (int i = 0; i < parts; i++)
			{
				qty[i] = 1 + r.nextInt(30);
			}
			Sale s = new Sale(Arrays.stream(qty).sum());
			long ago = 24 * HOUR;
			for (int i = 0; i < parts; i++)
			{
				if (i == 0 || r.nextInt(3) == 0)
				{
					s.bought(1 + r.nextInt(45), 5_000 + r.nextInt(2_000), ago);
				}
				ago -= HOUR + r.nextInt(3) * HOUR;
				s.sells(qty[i], ago);
				s.check("seed " + seed + ", part " + i);
			}
		}
	}
}
