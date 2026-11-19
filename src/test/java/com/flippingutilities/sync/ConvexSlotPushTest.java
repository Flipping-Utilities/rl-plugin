package com.flippingutilities.sync;

import com.flippingutilities.controller.OsrsCloudHandler;
import com.flippingutilities.utilities.SlotState;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class ConvexSlotPushTest
{
	@Test
	public void slotsArePushedToConvexWithTheContractArgs() throws Exception
	{
		FakeSiteServer server = new FakeSiteServer();
		SiteApi api = new SiteApi(server.client(), new Gson(), () -> FakeSiteServer.SITE, () -> FakeSiteServer.CONVEX);
		SiteSession session = new SiteSession();
		session.setSessionToken(server.validSession);
		SiteAuth auth = new SiteAuth(api, new SiteAuth.SessionStore()
		{
			@Override
			public SiteSession load()
			{
				return session;
			}

			@Override
			public void save(SiteSession s)
			{
			}
		}, () -> server.now);

		List<SlotState> slots = new ArrayList<>();
		slots.add(new SlotState(true, 4151, 3, new Date(1_767_225_600_000L), 0, "ACTIVE", 10, 1_500_000L, 4_500_000L,
			new Date(1_767_225_500_000L)));
		for (int i = 1; i < 8; i++)
		{
			slots.add(SlotState.createEmptySlot(i));
		}
		Map<String, Object> args = OsrsCloudHandler.slotArgs("Zezima", "18446744073709551615", "osrs", slots);
		auth.withJwt(jwt -> api.convexMutation(jwt, "slots:pushFromPlugin", args));

		assertEquals(1, server.convexMutations.size());
		JsonObject call = server.convexMutations.get(0);
		assertEquals("slots:pushFromPlugin", call.get("path").getAsString());
		assertEquals("json", call.get("format").getAsString());
		JsonObject a = call.getAsJsonObject("args");
		assertEquals("18446744073709551615", a.get("runescapeId").getAsString());
		assertEquals("Zezima", a.get("rsn").getAsString());
		assertEquals("osrs", a.get("game").getAsString());
		assertEquals(8, a.getAsJsonArray("slots").size());

		JsonObject first = a.getAsJsonArray("slots").get(0).getAsJsonObject();
		assertEquals("18446744073709551615-0", first.get("slotUuid").getAsString());
		assertEquals(0, first.get("index").getAsInt());
		assertTrue(first.get("isBuyOffer").getAsBoolean());
		assertEquals(4151, first.get("itemId").getAsInt());
		assertEquals(10, first.get("offerQty").getAsInt());
		assertEquals(1_500_000L, first.get("offerPrice").getAsLong());
		assertEquals(3, first.get("filledQty").getAsInt());
		assertEquals(4_500_000L, first.get("filledPrice").getAsLong());
		assertEquals(1_767_225_600_000L, first.get("lastFilledTimestamp").getAsLong());
		assertEquals(1_767_225_500_000L, first.get("offerCreationTime").getAsLong());
		assertEquals("ACTIVE", first.get("state").getAsString());

		JsonObject empty = a.getAsJsonArray("slots").get(5).getAsJsonObject();
		assertEquals("EMPTY", empty.get("state").getAsString());
		assertFalse(empty.get("isBuyOffer").getAsBoolean());
		assertFalse("optional values are omitted, not null", empty.has("itemId"));
		assertFalse(empty.has("lastFilledTimestamp"));
		assertFalse(empty.has("offerCreationTime"));
	}
}
