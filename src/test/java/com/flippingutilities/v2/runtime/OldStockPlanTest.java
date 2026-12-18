package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.migration.MigrationPreview;
import com.flippingutilities.v2.migration.OldStock;
import java.util.Collections;
import org.junit.Test;
import static org.junit.Assert.assertEquals;

/** The wizard's old-stock answer as the runtime applies it: the dry run's recipe parts, never an out-of-scale used up. */
public class OldStockPlanTest
{
	private static MigrationPreview preview(long v2AllTime, long oldCost)
	{
		return new MigrationPreview(0, 1, 0, v2AllTime, Collections.emptyList(), Collections.emptyList(), 0, 0, 0,
			Collections.emptyList(), "sha", new OldStock.Summary(12, 100, oldCost, new long[0], new long[0], 1, 2, 3,
			Collections.singletonMap(12827, 2L)));
	}

	@Test
	public void usedUpOutOfScaleIsTakenAsDecideLater()
	{
		OldStock.Plan p = V2Runtime.oldStockPlan(preview(29_300_000_000L, 2_780_000_000_000L), OldStock.Answer.USED);
		assertEquals(OldStock.Answer.LATER, p.getAnswer());
		assertEquals(OldStock.Answer.USED, V2Runtime.oldStockPlan(preview(29_300_000_000L, 1_000_000_000L), OldStock.Answer.USED).getAnswer());
		OldStock.Plan close = V2Runtime.oldStockPlan(preview(29_300_000_000L, 2_780_000_000_000L), OldStock.Answer.CLOSE);
		assertEquals(OldStock.Answer.CLOSE, close.getAnswer());
		assertEquals("the dry run's recipe parts go with the answer", Long.valueOf(2), close.getReserved().get(12827));
		assertEquals(OldStock.Answer.LATER, V2Runtime.oldStockPlan(null, null).getAnswer());
	}
}
