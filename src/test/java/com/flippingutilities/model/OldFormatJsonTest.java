package com.flippingutilities.model;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import net.runelite.api.GrandExchangeOfferState;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * Files written before trade syncing existed must load unchanged, and offers that never use the new fields must
 * not grow when saved again.
 */
public class OldFormatJsonTest
{
	/** An account file as written by 1.4.x, before the sync fields (pE from PR #123 is optional). */
	static final String OLD_ACCOUNT = "{"
		+ "\"version\":1,"
		+ "\"lastOffers\":{},"
		+ "\"trades\":[{\"id\":4151,\"name\":\"Abyssal whip\",\"tGL\":70,\"fB\":\"Zezima\",\"vFPI\":true,"
		+ "\"favorite\":false,\"favoriteCode\":\"1\",\"h\":{\"sO\":["
		+ "{\"uuid\":\"6f1c1a52-2b8e-4c56-9d0a-1d7f3b0b9a01\",\"b\":true,\"id\":4151,\"cQIT\":2,\"p\":1500000,"
		+ "\"t\":{\"seconds\":1700000000,\"nanos\":0},\"s\":3,\"st\":\"BOUGHT\",\"tAA\":100,\"tSFO\":5,\"tQIT\":2,"
		+ "\"beforeLogin\":false},"
		+ "{\"b\":false,\"id\":4151,\"cQIT\":2,\"p\":1600000,\"pE\":1600000.5,"
		+ "\"t\":{\"seconds\":1700000600,\"nanos\":0},\"s\":4,\"st\":\"SOLD\",\"tAA\":300,\"tSFO\":9,\"tQIT\":2,"
		+ "\"tradeStartedAt\":{\"seconds\":1700000500,\"nanos\":0},\"beforeLogin\":false}"
		+ "],\"nGLR\":{\"seconds\":1700014400,\"nanos\":0},\"iBTLW\":2,\"pIB\":2}}],"
		+ "\"recipeFlipGroups\":[],"
		+ "\"accumulatedSessionTimeMillis\":0"
		+ "}";

	@Test
	public void oldAccountFilesLoadUnchanged()
	{
		Gson gson = new Gson();
		AccountData data = gson.fromJson(OLD_ACCOUNT, AccountData.class);
		assertNull(data.getAccountId());

		FlippingItem item = data.getTrades().get(0);
		item.addMissingIds();
		OfferEvent buy = item.getHistory().getCompressedOfferEvents().get(0);
		OfferEvent sell = item.getHistory().getCompressedOfferEvents().get(1);

		assertEquals("existing ids are kept", "6f1c1a52-2b8e-4c56-9d0a-1d7f3b0b9a01", buy.getUuid());
		assertNotNull("offers saved without an id get one", sell.getUuid());
		assertEquals(GrandExchangeOfferState.BOUGHT, buy.getState());
		assertEquals(3_000_000, buy.getExactSpent());
		assertEquals(3_200_001, sell.getExactSpent());
		assertFalse(buy.isExcluded());
		assertFalse(buy.isDeleted());
		assertNull(buy.getNote());
		assertNull(buy.getRev());
		assertNull(buy.getSource());
		assertEquals(5, buy.getTicksToFirstFill());
		assertEquals(buy.getTime(), buy.getCreatedAt());
		assertEquals(1700000500L, sell.getCreatedAt().getEpochSecond());
	}

	@Test
	public void unusedSyncFieldsAreNotWritten()
	{
		Gson gson = new Gson();
		AccountData data = gson.fromJson(OLD_ACCOUNT, AccountData.class);
		JsonObject offer = gson.toJsonTree(data).getAsJsonObject()
			.getAsJsonArray("trades").get(0).getAsJsonObject()
			.getAsJsonObject("h").getAsJsonArray("sO").get(0).getAsJsonObject();
		for (String key : new String[]{"cA", "tTFF", "n", "x", "del", "mA", "src", "r"})
		{
			assertFalse(key + " should not be written when unset", offer.has(key));
		}
	}

	@Test
	public void syncFieldsRoundTrip()
	{
		Gson gson = new Gson();
		AccountData data = gson.fromJson(OLD_ACCOUNT, AccountData.class);
		data.setAccountId("18446744073709551615");
		OfferEvent offer = data.getTrades().get(0).getHistory().getCompressedOfferEvents().get(0);
		offer.setNote("gift");
		offer.setExcluded(true);
		offer.setModifiedAt(1L);
		offer.setRev(42L);
		offer.setSource("site");

		AccountData back = gson.fromJson(gson.toJson(data), AccountData.class);
		OfferEvent read = back.getTrades().get(0).getHistory().getCompressedOfferEvents().get(0);
		assertEquals("18446744073709551615", back.getAccountId());
		assertEquals("gift", read.getNote());
		assertTrue(read.isExcluded());
		assertEquals(Long.valueOf(42L), read.getRev());
		assertEquals("site", read.getSource());
	}

	/** What 2.0 has no use for (1.x's slot timers, its sync outbox) is written back as it was read. */
	@Test
	public void whatOnly1xUsesIsKept()
	{
		String timers = "[{\"slotIndex\":0,\"lastUpdate\":{\"seconds\":1700000000,\"nanos\":0}}]";
		String sync = "{\"d\":[\"a\",\"b\"],\"t\":[],\"b\":\"user-1\"}";
		Gson gson = new Gson();
		AccountData data = gson.fromJson(OLD_ACCOUNT.replace("\"version\":1,",
			"\"version\":1,\"slotTimers\":" + timers + ",\"sync\":" + sync + ","), AccountData.class);
		JsonObject back = gson.toJsonTree(data).getAsJsonObject();
		assertEquals(gson.fromJson(timers, com.google.gson.JsonElement.class), back.get("slotTimers"));
		assertEquals(gson.fromJson(sync, com.google.gson.JsonElement.class), back.get("sync"));
	}
}
