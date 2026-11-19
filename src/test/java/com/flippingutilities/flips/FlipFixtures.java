package com.flippingutilities.flips;

import com.flippingutilities.sync.Trade;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.Map;

/**
 * Json shape of src/test/resources/flip-fixtures.json, shared with the site. See {@link FlipFixturesTest} for the
 * semantics.
 */
public class FlipFixtures
{
	public static class File
	{
		int version = 1;
		/** Informational: the tax constants the expectations were computed with (additive to the agreed format). */
		Map<String, Object> taxPolicy = new TreeMap<>();
		List<Case> cases = new ArrayList<>();
	}

	public static class Case
	{
		String name;
		String algorithm;
		Long hybridCutoverAt;
		List<FixtureTrade> trades = new ArrayList<>();
		Expected expected = new Expected();
	}

	public static class Expected
	{
		List<ComputedFlip> flips = new ArrayList<>();
		List<UnmatchedSale> unmatched = new ArrayList<>();
	}

	public static class FixtureTrade
	{
		String id;
		String accountId;
		int itemId;
		boolean isBuy;
		long filledQty;
		long spent;
		String state;
		long createdAt;
		long updatedAt;
		Integer ticksToFirstFill;
		boolean excluded;
		boolean deleted;

		public FixtureTrade()
		{
		}

		public FixtureTrade(String id, String accountId, int itemId, boolean isBuy, long filledQty, long spent, String state,
							long createdAt, long updatedAt, Integer ticksToFirstFill, boolean excluded, boolean deleted)
		{
			this.id = id;
			this.accountId = accountId;
			this.itemId = itemId;
			this.isBuy = isBuy;
			this.filledQty = filledQty;
			this.spent = spent;
			this.state = state;
			this.createdAt = createdAt;
			this.updatedAt = updatedAt;
			this.ticksToFirstFill = ticksToFirstFill;
			this.excluded = excluded;
			this.deleted = deleted;
		}

		public Trade toTrade()
		{
			Trade t = new Trade();
			t.setId(id);
			t.setAccountId(accountId);
			t.setGame("osrs");
			t.setItemId(itemId);
			t.setBuy(isBuy);
			t.setFilledQty(filledQty);
			t.setTotalQty(filledQty);
			t.setSpent(spent);
			t.setState(state);
			t.setCreatedAt(createdAt);
			t.setUpdatedAt(updatedAt);
			t.setTicksToFirstFill(ticksToFirstFill);
			t.setExcluded(excluded);
			t.setDeleted(deleted);
			t.setSource(Trade.SOURCE_PLUGIN);
			return t;
		}
	}
}
