package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.PolicyType;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.FillRecord;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import static org.junit.Assert.assertEquals;
import org.junit.Test;

public class InMemoryLedgerStoreTest
{
	private static final long JAN = 1767225600000L; // 2026-01-01T00:00Z
	private static final long MAR = 1772323200000L; // 2026-03-01T00:00Z

	@Test
	public void hotWindowKeepsRecentMonthsAndAllChoices()
	{
		InMemoryLedgerStore s = new InMemoryLedgerStore();
		FillRecord f = FillRecord.builder().tradeId("b1").seq(0).itemId(4151).buy(true).qty(1).spent(100)
			.atMin(JAN).atMax(JAN).quality(Quality.LIVE).build();
		PolicyRecord p = PolicyRecord.builder().id("p1").type(PolicyType.POOL).pool(Pool.MERCH).since(JAN).build();
		List<StoredRecord> put = s.append("1", Arrays.asList(
			StoredRecord.of(JAN, new int[]{4151}, f),
			StoredRecord.of(JAN, new int[0], p),
			StoredRecord.of(MAR, new int[]{4151}, f.toBuilder().seq(1).build())));
		assertEquals(Arrays.asList(1L, 2L, 3L), Arrays.asList(put.get(0).getPosition(), put.get(1).getPosition(), put.get(2).getPosition()));

		List<Long> hot = new ArrayList<>();
		s.loadHot("1", YearMonth.of(2026, 2), r -> hot.add(r.getPosition()));
		assertEquals(Arrays.asList(2L, 3L), hot);

		List<Long> item = new ArrayList<>();
		s.loadItem("1", 4151, r -> item.add(r.getPosition()));
		assertEquals(Arrays.asList(1L, 3L), item);
	}
}
