package com.flippingutilities.jobs;

import com.flippingutilities.utilities.AccountSlotsUpdate;
import com.flippingutilities.utilities.SlotState;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;

import static org.junit.Assert.*;

/** When the slots go to osrs.cloud, and what each push says about the game being open. */
public class OsrsCloudSlotsTest
{
	private static final long MIN = 60_000;

	private final List<String> pushes = new ArrayList<>();
	private boolean online = true;
	private String kept;
	private long now = 1_800_000_000_000L;
	private final OsrsCloudSlots slots = new OsrsCloudSlots((update, accountId, playing) -> {
		pushes.add(update.getRsn() + " " + accountId + " " + update.getSlots().get(0).getFilledQty() + " playing=" + playing);
		return online;
	}, id -> id.equals(kept), () -> now, new SlotSenderJob.Backoff(10_000, 300_000));

	private static AccountSlotsUpdate offer(String rsn, int filled)
	{
		return new AccountSlotsUpdate(rsn, Collections.singletonList(
			new SlotState(true, 4151, filled, new Date(0), 0, "ACTIVE", 10, 1_500_000L, 0L, new Date(0))));
	}

	/** The job's runs over a time, one every 10 s. */
	private void play(int filled, long ms, boolean tradesSync)
	{
		for (long t = 0; t < ms; t += 10_000)
		{
			if (slots.ready())
			{
				slots.send(offer("Zezima", filled), "1", tradesSync);
			}
			now += 10_000;
		}
	}

	@Test
	public void whileTradesSyncOnlyChangesAreSentAndNothingAtLogout()
	{
		slots.onAccountLogin();
		play(1, 60 * MIN, true);
		assertEquals(Collections.singletonList("Zezima 1 1 playing=null"), pushes);
		play(2, 10 * MIN, true);
		assertEquals("a fill", 2, pushes.size());

		slots.loggedOut(true);
		assertEquals("the lease says it", 2, pushes.size());
	}

	/** Switched off while its offers were read, or while it plays: nothing more of it goes, the logout neither. */
	@Test
	public void nothingOfAnAccountThatWasSwitchedOff()
	{
		slots.onAccountLogin();
		play(1, MIN, false);
		assertEquals(1, pushes.size());
		kept = "1";
		play(2, 60 * MIN, false);
		slots.loggedOut(true);
		assertEquals(1, pushes.size());

		slots.onAccountLogin();
		play(2, MIN, true);
		assertEquals(1, pushes.size());
		kept = null;
		play(2, MIN, true);
		assertEquals("on again", Arrays.asList("Zezima 1 1 playing=true", "Zezima 1 2 playing=null"), pushes);
	}

	/** Another account that is kept here logs in: the one before it isn't played any more. */
	@Test
	public void theLogoutOfTheOneBeforeIsStillTold()
	{
		slots.onAccountLogin();
		play(1, MIN, false);
		kept = "2";
		slots.loggedOut(true);
		assertEquals(Arrays.asList("Zezima 1 1 playing=true", "Zezima 1 1 playing=false"), pushes);
	}

	@Test
	public void withoutTradeSyncUnchangedSlotsAreRepeatedEveryFiveMinutesAndTheLogoutIsTold()
	{
		slots.onAccountLogin();
		play(1, 60 * MIN, false);
		assertEquals("12 an hour", 12, pushes.size());
		assertEquals(Collections.nCopies(12, "Zezima 1 1 playing=true"), pushes);

		pushes.clear();
		slots.loggedOut(true);
		slots.loggedOut(true);
		assertEquals("once", Collections.singletonList("Zezima 1 1 playing=false"), pushes);

		pushes.clear();
		slots.onAccountLogin();
		play(1, MIN, false);
		assertEquals("open again", Collections.singletonList("Zezima 1 1 playing=true"), pushes);
	}

	@Test
	public void nothingIsSentAtLogoutOnceSlotsAreNotSharedAnyMore()
	{
		play(1, MIN, false);
		pushes.clear();
		slots.loggedOut(false);
		slots.loggedOut(true);
		assertTrue(pushes.toString(), pushes.isEmpty());
	}

	@Test
	public void tradeSyncTurnedOffLaterStartsTheRepeats()
	{
		play(1, 10 * MIN, true);
		play(1, 10 * MIN, false);
		assertEquals(Arrays.asList("Zezima 1 1 playing=null", "Zezima 1 1 playing=true", "Zezima 1 1 playing=true"), pushes);
		// and back on: the lease takes over, no logout is told by a push
		play(1, 10 * MIN, true);
		slots.loggedOut(true);
		assertEquals(3, pushes.size());
	}

	@Test
	public void anotherAccountClosesTheOneBefore()
	{
		play(1, MIN, false);
		slots.onAccountLogin();
		slots.send(offer("Alt", 5), "2", false);
		assertEquals(Arrays.asList("Zezima 1 1 playing=true", "Zezima 1 1 playing=false", "Alt 2 5 playing=true"), pushes);
	}

	@Test
	public void aFailedPushIsTriedAgainLater()
	{
		online = false;
		slots.send(offer("Zezima", 1), "1", false);
		assertFalse(slots.ready());
		slots.loggedOut(true);
		assertEquals("the site was never told the game is open", 1, pushes.size());

		online = true;
		now += 20_000;
		assertTrue(slots.ready());
		slots.send(offer("Zezima", 1), "1", false);
		assertEquals(2, pushes.size());
		slots.send(offer("Zezima", 1), null, false);
		assertEquals("no account id, nothing to key the slots on", 2, pushes.size());
	}
}
