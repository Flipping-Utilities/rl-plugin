package com.flippingutilities.v2.live;

import com.flippingutilities.flips.ComputedFlip;
import com.flippingutilities.flips.FlipAlgorithm;
import com.flippingutilities.flips.FlipCalculator;
import com.flippingutilities.flips.FlipReport;
import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.FlippingItem;
import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.sync.Trade;
import com.flippingutilities.sync.TradeMapper;
import net.runelite.http.api.RuneLiteAPI;
import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Runs the v1 adapter on real account files from the v2 PoC corpus (read-only, never committed). Skipped when the
 * corpus isn't next to the checkout. Checks conservation against fifo_v2 and prints timings for the threading budget.
 */
public class RealFileSnapshotTest
{
	static File corpus(String name)
	{
		String override = System.getProperty("fu.corpus");
		String[] roots = {override, "../../../scratch/v2-poc/data", "../scratch/v2-poc/data"};
		for (String root : roots)
		{
			if (root == null)
			{
				continue;
			}
			File f = new File(root, name);
			if (f.isFile())
			{
				return f;
			}
		}
		return null;
	}

	static AccountData load(File f) throws Exception
	{
		try (Reader r = new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))
		{
			AccountData data = RuneLiteAPI.GSON.fromJson(r, AccountData.class);
			for (FlippingItem item : data.getTrades())
			{
				item.hydrate(item.getTotalGELimit());
			}
			return data;
		}
	}

	@Test
	public void smallAccount() throws Exception
	{
		check("A big flip.json");
	}

	@Test
	public void largeAccount() throws Exception
	{
		check("Novitas.json");
	}

	private void check(String name) throws Exception
	{
		File f = corpus(name);
		Assume.assumeTrue("corpus file " + name + " not available", f != null);
		AccountData data = load(f);
		String acc = name.replace(".json", "");

		// what the client thread does: copy references per item
		long t0 = System.nanoTime();
		List<V1LiveSnapshotAdapter.ItemHistory> histories = new ArrayList<>();
		int offers = 0;
		for (FlippingItem item : data.getTrades())
		{
			List<OfferEvent> copy = new ArrayList<>(item.getHistory().getCompressedOfferEvents());
			offers += copy.size();
			histories.add(new V1LiveSnapshotAdapter.ItemHistory(acc, item.getItemId(), item.getItemName(), copy,
				Collections.emptyMap()));
		}
		long copyMs = (System.nanoTime() - t0) / 1_000_000;

		long t1 = System.nanoTime();
		V1LiveSnapshotAdapter adapter = new V1LiveSnapshotAdapter("osrs", Runnable::run, () -> LiveMathTest.NOW);
		adapter.setAccount(acc, 0, () -> 0L);
		adapter.replaceAll(histories);
		long buildMs = (System.nanoTime() - t1) / 1_000_000;
		LiveSnapshot snap = adapter.current();
		System.out.printf("%s: %d items, %d offers, client-thread copy %d ms, off-thread replay+snapshot %d ms%n",
			name, histories.size(), offers, copyMs, buildMs);

		// one incremental update (what an offer event costs off-thread)
		FlippingItem biggest = data.getTrades().stream()
			.max((a, b) -> Integer.compare(a.getHistory().getCompressedOfferEvents().size(), b.getHistory().getCompressedOfferEvents().size()))
			.orElse(null);
		if (biggest != null)
		{
			long t2 = System.nanoTime();
			adapter.updateItem(new V1LiveSnapshotAdapter.ItemHistory(acc, biggest.getItemId(), biggest.getItemName(),
				new ArrayList<>(biggest.getHistory().getCompressedOfferEvents()), Collections.emptyMap()), true);
			System.out.printf("%s: one update of the largest item (%d offers) %d ms%n", name,
				biggest.getHistory().getCompressedOfferEvents().size(), (System.nanoTime() - t2) / 1_000_000);
		}

		// conservation against fifo_v2 per item, on items without margin-check pairs
		int checked = 0;
		for (FlippingItem item : data.getTrades())
		{
			List<Trade> trades = new ArrayList<>();
			for (OfferEvent o : item.getHistory().getCompressedOfferEvents())
			{
				trades.add(TradeMapper.toTrade(o, acc, "osrs"));
			}
			if (trades.stream().anyMatch(Trade::isMarginCheck))
			{
				continue;
			}
			FlipReport ref = FlipCalculator.compute(FlipAlgorithm.FIFO_V2, null, trades);
			Position p = snap.position(acc, item.getItemId());
			long bought = trades.stream().filter(t -> t.isBuy() && !t.isDeleted() && !t.isExcluded()).mapToLong(Trade::getFilledQty).sum();
			long matched = ref.getFlips().stream().mapToLong(ComputedFlip::getQty).sum();
			assertEquals(item.getItemName(), bought - matched, p.getHeldQty());
			assertTrue(p.getHeldQty() >= 0 && p.getCostTotal() >= 0);
			if (p.holds())
			{
				assertTrue(p.getBreakEven() >= p.avgCost());
			}
			checked++;
		}
		Map<Integer, Position> mine = snap.getPositions().get(acc);
		long holding = mine.values().stream().filter(Position::holds).count();
		System.out.printf("%s: %d items checked against fifo_v2, %d held%n", name, checked, holding);
		assertTrue(checked > 0);
	}
}
