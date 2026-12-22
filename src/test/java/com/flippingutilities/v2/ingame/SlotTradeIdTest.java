package com.flippingutilities.v2.ingame;

import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.FlippingItem;
import com.flippingutilities.model.OfferEvent;
import net.runelite.api.GrandExchangeOfferState;
import org.junit.Test;

import java.time.Instant;
import java.util.UUID;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

/** Which history trade a live GE slot belongs to (the id the live snapshot uses for "profit so far"). */
public class SlotTradeIdTest
{
	static final int WHIP = 4151;
	static final int SLOT = 2;
	static final Instant T1 = Instant.parse("2026-12-01T10:00:00Z");
	static final Instant T2 = Instant.parse("2026-12-01T11:00:00Z");

	/** A screened sell event as the 1.x pipeline makes it (listed price kept, as in a live session). */
	static OfferEvent sell(GrandExchangeOfferState state, int filled, int total, long listed, Instant startedAt, Instant at)
	{
		OfferEvent o = new OfferEvent(UUID.randomUUID().toString(), false, WHIP, filled, filled == 0 ? 0 : listed, at, SLOT,
			state, 0, 0, total, startedAt, false, "acc", "Abyssal whip", listed, listed * filled, null);
		return o;
	}

	static AccountData account(FlippingItem item)
	{
		AccountData a = new AccountData();
		a.getTrades().add(item);
		return a;
	}

	static FlippingItem whip()
	{
		return new FlippingItem(WHIP, "Abyssal whip", 70, "acc");
	}

	@Test
	public void relistedOrderWithoutFillsDoesNotTakeTheCancelledOrdersId()
	{
		FlippingItem item = whip();
		AccountData account = account(item);
		// order 1: 10 listed at 1.7M, 4 sold, then cancelled
		item.updateHistory(sell(GrandExchangeOfferState.SELLING, 4, 10, 1_700_000, T1, T1.plusSeconds(60)));
		item.updateHistory(sell(GrandExchangeOfferState.CANCELLED_SELL, 4, 10, 1_700_000, T1, T1.plusSeconds(120)));
		String cancelledId = item.getHistory().getCompressedOfferEvents().get(0).getUuid();
		assertEquals(1, item.getHistory().getCompressedOfferEvents().size());

		// order 2 in the same slot: re-listed (same size and price), no fill yet. 1.x stores nothing for it, the slot's
		// last event is its zero-fill start
		account.getLastOffers().put(SLOT, sell(GrandExchangeOfferState.SELLING, 0, 10, 1_700_000, T2, T2));
		assertNull("a fresh order must not show the cancelled order's profit",
			GeClient.tradeIdOf(account, item, SLOT, false, true, 10, 0, 1_700_000));

		// the cancelled order itself, still sitting in the slot until collected, keeps its id
		account.getLastOffers().put(SLOT, sell(GrandExchangeOfferState.CANCELLED_SELL, 4, 10, 1_700_000, T1, T1.plusSeconds(120)));
		assertEquals(cancelledId, GeClient.tradeIdOf(account, item, SLOT, false, false, 10, 4, 1_700_000));
	}

	@Test
	public void runningOrderKeepsItsIdAcrossFills()
	{
		FlippingItem item = whip();
		AccountData account = account(item);
		OfferEvent first = sell(GrandExchangeOfferState.SELLING, 2, 10, 1_700_000, T2, T2.plusSeconds(30));
		item.updateHistory(first);
		account.getLastOffers().put(SLOT, sell(GrandExchangeOfferState.SELLING, 2, 10, 1_700_000, T2, T2.plusSeconds(30)));
		assertEquals(first.getUuid(), GeClient.tradeIdOf(account, item, SLOT, false, true, 10, 2, 1_700_000));
		// a fill the history hasn't seen yet (same tick) still maps to the order
		assertEquals(first.getUuid(), GeClient.tradeIdOf(account, item, SLOT, false, true, 10, 3, 1_700_000));
		// loaded from disk: no listed price in memory, still the same order
		first.setListedPrice(0);
		assertEquals(first.getUuid(), GeClient.tradeIdOf(account, item, SLOT, false, true, 10, 2, 1_700_000));
	}

	@Test
	public void anEarlierOrderIsToldApartByItsFacts()
	{
		FlippingItem item = whip();
		AccountData account = account(item);
		OfferEvent sold = sell(GrandExchangeOfferState.SOLD, 10, 10, 1_700_000, T1, T1.plusSeconds(60));
		item.updateHistory(sold);

		// a finished order can't be one still selling
		assertNull(GeClient.tradeIdOf(account, item, SLOT, false, true, 10, 10, 1_700_000));
		// different size, different price
		assertNull(GeClient.tradeIdOf(account, item, SLOT, false, false, 12, 10, 1_700_000));
		assertNull(GeClient.tradeIdOf(account, item, SLOT, false, false, 10, 10, 1_650_000));
		// the slot's order was placed at another time than the stored one
		account.getLastOffers().put(SLOT, sell(GrandExchangeOfferState.SOLD, 10, 10, 1_700_000, T2, T2.plusSeconds(60)));
		assertNull(GeClient.tradeIdOf(account, item, SLOT, false, false, 10, 10, 1_700_000));
		// same start: the same order
		account.getLastOffers().put(SLOT, sell(GrandExchangeOfferState.SOLD, 10, 10, 1_700_000, T1, T1.plusSeconds(60)));
		assertEquals(sold.getUuid(), GeClient.tradeIdOf(account, item, SLOT, false, false, 10, 10, 1_700_000));
		// other side or slot: never
		assertNull(GeClient.tradeIdOf(account, item, SLOT, true, false, 10, 10, 1_700_000));
		assertNull(GeClient.tradeIdOf(account, item, SLOT + 1, false, false, 10, 10, 1_700_000));
	}
}
