package com.flippingutilities.sync;

import com.flippingutilities.Utils;
import com.flippingutilities.model.OfferEvent;
import net.runelite.api.GrandExchangeOfferState;
import org.junit.Test;

import java.time.Instant;

import static org.junit.Assert.*;

/**
 * The trade record the plugin syncs for offers whose timing or price wasn't fully observed.
 */
public class TradeMapperAuditTest
{
	private static final Instant T = Instant.parse("2026-11-01T12:00:00Z");

	@Test
	public void unknownTickConstantsAgree()
	{
		assertEquals(OfferEvent.UNKNOWN_TICKS, TradeMapper.UNKNOWN_TICKS);
	}

	@Test
	public void anOrderFirstFilledWhileLoggedOutHasNoTicksAndIsNoMarginCheck()
	{
		OfferEvent offline = Utils.offer(true, 1, 100, T, 2, GrandExchangeOfferState.BOUGHT, 500, 1, 1);
		offline.setBeforeLogin(true);
		Trade trade = TradeMapper.toTrade(offline, "1", "osrs");

		assertNull(trade.getTicksToFirstFill());
		assertFalse(trade.isMarginCheck());

		//and back: the unknown ticks survive a pull
		assertEquals(OfferEvent.UNKNOWN_TICKS, TradeMapper.toOfferEvent(trade, "me").getTicksToFirstFill());
	}

	@Test
	public void aLiveMarginCheckIsOne()
	{
		OfferEvent live = Utils.offer(true, 1, 100, T, 2, GrandExchangeOfferState.BOUGHT, 500, 1, 1);
		Trade trade = TradeMapper.toTrade(live, "1", "osrs");
		assertEquals(Integer.valueOf(1), trade.getTicksToFirstFill());
		assertTrue(trade.isMarginCheck());
	}

	@Test
	public void spentIsTheExactGrossSpend()
	{
		//3 @ 4gp + 2 @ 5gp: RuneLite reports spent = 22 (before tax), the stored price is the truncated 4gp
		OfferEvent sell = Utils.offer(false, 5, 4, T, 2, GrandExchangeOfferState.SOLD, 5);
		sell.setExactPreTaxPrice(OfferEvent.exactAveragePrice(22, 5));
		Trade trade = TradeMapper.toTrade(sell, "1", "osrs");
		assertEquals(22, trade.getSpent());
		assertEquals(22, TradeMapper.toOfferEvent(trade, "me").getExactSpent());
	}

	/**
	 * The listed price is not saved in account files (OfferEvent.listedPrice is transient), so an order loaded
	 * from disk syncs without its offer price. v2 should persist it: it is also the best evidence that two
	 * snapshots belong to the same order.
	 */
	@Test
	public void knownLimitation_theOfferPriceIsLostAfterARestart()
	{
		OfferEvent live = Utils.offer(true, 3, 100, T, 2, GrandExchangeOfferState.BUYING, 10);
		live.setListedPrice(105);
		assertEquals(Long.valueOf(105), TradeMapper.toTrade(live, "1", "osrs").getOfferPrice());

		com.google.gson.Gson gson = new com.google.gson.Gson();
		OfferEvent loaded = gson.fromJson(gson.toJson(live), OfferEvent.class);
		assertNull(TradeMapper.toTrade(loaded, "1", "osrs").getOfferPrice());
	}
}
