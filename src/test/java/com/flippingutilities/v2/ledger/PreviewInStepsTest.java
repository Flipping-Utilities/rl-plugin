package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletionException;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** {@link LedgerEngine#previewInSteps} gives what {@link LedgerEngine#previewAll} gives, whatever is recorded meanwhile. */
public class PreviewInStepsTest
{
	/** A store that lists its months, so a preview reads them one by one, and runs something after each. */
	private static final class Monthly extends InMemoryLedgerStore
	{
		private int steps;
		private Runnable between;

		@Override
		public List<YearMonth> months(String account)
		{
			Set<YearMonth> out = new TreeSet<>();
			loadAll(account, s -> out.add(YearMonth.from(Instant.ofEpochMilli(s.getArrivedAt()).atOffset(ZoneOffset.UTC))));
			return new ArrayList<>(out);
		}

		@Override
		public void loadItemsMonth(String account, YearMonth month, Set<Integer> itemIds, RecordSink sink) throws java.io.IOException
		{
			super.loadItemsMonth(account, month, itemIds, sink);
			steps++;
			Runnable r = between;
			if (r != null)
			{
				between = null;
				r.run();
			}
		}
	}

	/** Everything a preview says but its timings; transactions by content, as their ids are new each time. */
	private static String text(Preview p)
	{
		StringBuilder b = new StringBuilder();
		b.append(p.getProfitDelta()).append(' ').append(p.getUnresolvedQtyDelta()).append(' ').append(p.getUnresolvedValueDelta()).append(' ')
			.append(p.getLots()).append(' ').append(p.getItems()).append(' ').append(p.getAccounts()).append('\n');
		for (List<TransactionRecord> l : java.util.Arrays.asList(p.getAdded(), p.getRemoved()))
		{
			b.append(EngineKit.signatures(l)).append('\n');
		}
		return b.append(p.getRecords().size()).toString();
	}

	private static String inSteps(PreparedGroupsTest.Engine e, List<DecisionRecord> g)
	{
		try
		{
			return text(e.e.previewInSteps(PreparedGroupsTest.A, g, PreparedGroupsTest.item(g)));
		}
		catch (CompletionException x)
		{
			assertTrue(String.valueOf(x.getCause()), x.getCause() instanceof LedgerException);
			return "refused";
		}
	}

	private static String atOnce(PreparedGroupsTest.Engine e, List<DecisionRecord> g)
	{
		Preview p = e.previewAll(g);
		return p == null ? "refused" : text(p);
	}

	@Test
	public void theSameAsAtOnce()
	{
		int refused = 0;
		int previews = 0;
		for (long seed = 1; seed <= 30; seed++)
		{
			PreparedGroupsTest.World w = new PreparedGroupsTest.World(seed);
			Monthly store = new Monthly();
			PreparedGroupsTest.Engine e = new PreparedGroupsTest.Engine(store);
			e.feed(w.history);
			List<List<DecisionRecord>> groups = w.groups(e.e);
			e.at(w.now);
			for (List<DecisionRecord> g : groups)
			{
				store.steps = 0;
				String got = inSteps(e, g);
				assertTrue("read by the month", store.steps > 0);
				assertEquals("seed " + seed, atOnce(e, g), got);
				refused += got.equals("refused") ? 1 : 0;
				previews++;
			}
			assertEquals("nothing is written", null, e.replayCheck());
		}
		assertTrue(refused > 0 && previews > refused);
	}

	/** Trades come in while the months are read: on the same items (it starts over) or on others (it goes on). */
	@Test
	public void tradesMeanwhile()
	{
		for (long seed = 1; seed <= 30; seed++)
		{
			PreparedGroupsTest.World w = new PreparedGroupsTest.World(seed);
			Monthly store = new Monthly();
			PreparedGroupsTest.Engine e = new PreparedGroupsTest.Engine(store);
			e.feed(w.history);
			List<List<DecisionRecord>> groups = w.groups(e.e);
			e.at(w.now);
			int base = 1;
			for (List<DecisionRecord> g : groups)
			{
				List<Object[]> more = w.trades(3, base++);
				store.between = () ->
				{
					for (Object[] o : more)
					{
						e.e.append((String) o[0], Collections.singletonList((LedgerRecord) o[1])).join();
					}
				};
				String got = inSteps(e, g);
				assertEquals("all recorded", null, store.between);
				assertEquals("seed " + seed, atOnce(e, g), got);
			}
		}
	}
}
