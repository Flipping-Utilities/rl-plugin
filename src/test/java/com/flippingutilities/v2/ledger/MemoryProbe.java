package com.flippingutilities.v2.ledger;

import java.nio.file.Paths;

/**
 * Child-JVM probe for {@link MemoryBudgetTest}: runs one engine operation over a {@link FileTestStore} inside a hard
 * heap limit ({@code -Xmx}); finishing at all proves the operation's live set fits. Prints one result line.
 * <pre>MemoryProbe rebuild|login &lt;dir&gt; &lt;nowMs&gt;</pre>
 */
public final class MemoryProbe
{
	private MemoryProbe()
	{
	}

	public static void main(String[] args) throws Exception
	{
		String mode = args[0];
		FileTestStore files = new FileTestStore(Paths.get(args[1]));
		long now = Long.parseLong(args[2]);
		LedgerStore store = mode.equals("rebuild") ? EngineKit.withoutDerived(files) : files;
		LedgerEngine e = new LedgerEngine(store, LedgerEngine.Options.builder().inline(true).clock(() -> now)
			.ids(IdSource.sequential("probe")).build());
		long t0 = System.nanoTime();
		LedgerSnapshot s = e.open().join();
		long ms = (System.nanoTime() - t0) / 1_000_000;
		long profit = 0;
		long rows = 0;
		for (String a : files.accounts())
		{
			for (DerivedState.MonthItemTotals r : e.indexRows(a))
			{
				profit += r.getProfit();
				rows++;
			}
		}
		int positions = s.getPositions().values().stream().mapToInt(java.util.Map::size).sum();
		System.out.println("PROBE " + mode + " ms=" + ms + " repairs=" + e.stats.repairs + " components=" + e.stats.componentBuilds
			+ " rows=" + rows + " profit=" + profit + " positions=" + positions + " maxHeapMb="
			+ Runtime.getRuntime().maxMemory() / (1024 * 1024));
	}
}
