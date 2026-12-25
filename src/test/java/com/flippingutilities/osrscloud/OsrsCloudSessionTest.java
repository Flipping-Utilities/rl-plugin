package com.flippingutilities.osrscloud;

import com.flippingutilities.Logged;
import com.flippingutilities.utilities.SlotState;
import com.flippingutilities.v2.sync.SyncV2Status;
import com.google.gson.Gson;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.runelite.client.util.Filepath;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class OsrsCloudSessionTest
{
	private final FakeSiteServer server = new FakeSiteServer();
	private Path dir;
	private OsrsCloudSession cloud;
	private String game = "osrs";

	@Before
	public void setUp() throws Exception
	{
		dir = Files.createTempDirectory("osrscloud-session");
		cloud = open();
	}

	@After
	public void tearDown()
	{
		cloud.shutdown();
	}

	private OsrsCloudSession open()
	{
		return new OsrsCloudSession(server.client(), new Gson(), () -> FakeSiteServer.SITE,
			() -> game, new SessionFile(new Gson(), Filepath.Unchecked.getRooted(dir)));
	}

	private void signIn() throws Exception
	{
		cloud.startDeviceLogin(code -> {}).get(20, TimeUnit.SECONDS);
	}

	@Test
	public void deviceLoginSignsInSavesTheSessionAndAsksForASync() throws Exception
	{
		AtomicInteger changes = new AtomicInteger();
		cloud.addStatusListener(changes::incrementAndGet);
		Sync sync = new Sync(cloud);
		cloud.attachSync(sync);
		assertFalse(cloud.isLoggedIn());

		signIn();

		assertTrue(cloud.isLoggedIn());
		assertEquals("Tester", cloud.userName());
		assertTrue("listeners hear the sign-in", changes.get() > 0);
		// asked for by the sign-in itself, on its thread: get() above can be a moment ahead of it
		long end = System.currentTimeMillis() + 10_000;
		while (sync.syncNow.get() == 0 && System.currentTimeMillis() < end)
		{
			Thread.sleep(5);
		}
		assertEquals("a sign-in syncs at once", 1, sync.syncNow.get());
		assertTrue(Files.exists(dir.resolve(SessionFile.NAME)));
		// the next start reads it
		OsrsCloudSession again = open();
		try
		{
			assertTrue(again.isLoggedIn());
		}
		finally
		{
			again.shutdown();
		}
	}

	@Test
	public void signOutLetsSyncPushAndReleaseWhileTheSessionIsValid() throws Exception
	{
		signIn();
		Sync sync = new Sync(cloud);
		cloud.attachSync(sync);

		cloud.logout().get(20, TimeUnit.SECONDS);

		assertEquals(Collections.singletonList("signingOut, signed in: true"), sync.calls);
		assertFalse(cloud.isLoggedIn());
		assertNull(cloud.userName());
		assertEquals(SiteAuth.SignedOut.BY_USER, cloud.signedOut());
		assertFalse("the saved session is gone too", open().isLoggedIn());
	}

	@Test
	public void signOutWithoutSyncAndATroubledStopStillSignsOut() throws Exception
	{
		signIn();
		cloud.logout().get(20, TimeUnit.SECONDS);
		assertFalse(cloud.isLoggedIn());

		signIn();
		Sync failing = new Sync(cloud);
		failing.fail = true;
		cloud.attachSync(failing);
		cloud.logout().get(20, TimeUnit.SECONDS);
		assertFalse("a failed last push doesn't keep the user signed in", cloud.isLoggedIn());
	}

	@Test
	public void statusAndSyncNowGoToTheAttachedSync()
	{
		assertNull("no sync runs", cloud.syncStatus());
		cloud.syncNow(); // nothing attached: a no-op

		Sync first = new Sync(cloud);
		Sync second = new Sync(cloud);
		cloud.attachSync(first);
		assertSame(first.status, cloud.syncStatus());
		cloud.attachSync(second);
		cloud.detachSync(first); // an older one stopping late doesn't detach the newer one
		assertSame(second.status, cloud.syncStatus());
		cloud.syncNow();
		assertEquals(1, second.syncNow.get());
		cloud.detachSync(second);
		assertNull(cloud.syncStatus());
	}

	@Test
	public void slotsArePushedOnlyWhenSignedIn() throws Exception
	{
		List<SlotState> slots = new ArrayList<>();
		for (int i = 0; i < 8; i++)
		{
			slots.add(SlotState.createEmptySlot(i));
		}
		assertFalse(cloud.pushSlots("Zezima", "123", slots, true));
		assertTrue(server.slotPushes.isEmpty());

		signIn();
		assertFalse("no account id, nothing to key the slots on", cloud.pushSlots("Zezima", null, slots, true));
		assertTrue(cloud.pushSlots("Zezima", "123", slots, true));
		assertTrue(cloud.pushSlots("Zezima", "123", slots, false));
		assertTrue(cloud.pushSlots("Zezima", "123", slots, null));
		assertEquals(3, server.slotPushes.size());
		assertEquals("osrs", server.slotPushes.get(0).get("game").getAsString());
		assertTrue(server.slotPushes.get(0).get("playing").getAsBoolean());
		assertFalse(server.slotPushes.get(1).get("playing").getAsBoolean());
		assertFalse("left to trades sync", server.slotPushes.get(2).has("playing"));

		server.slotsFail = true;
		assertFalse(cloud.pushSlots("Zezima", "123", slots, true));
		game = "osrs-hc";
		int before = server.requests.size();
		assertFalse("the site doesn't take hardcore slots", cloud.takesSlots());
		assertFalse(cloud.pushSlots("Zezima", "123", slots, true));
		assertEquals("so nothing is asked", before, server.requests.size());
	}

	@Test
	public void tradesSyncOnlyWhileALeaseIsAskedFor() throws Exception
	{
		assertFalse(cloud.syncsTrades());
		for (SyncV2Status.State state : SyncV2Status.State.values())
		{
			Sync sync = new Sync(cloud);
			sync.status = SyncV2Status.builder().state(state).build();
			cloud.attachSync(sync);
			assertEquals(state.name(), state == SyncV2Status.State.WRITER || state == SyncV2Status.State.FOLLOWER,
				cloud.syncsTrades());
		}
	}

	private static final class Sync implements SyncControl
	{
		final OsrsCloudSession cloud;
		SyncV2Status status = SyncV2Status.builder().state(SyncV2Status.State.IDLE).build();
		final AtomicInteger syncNow = new AtomicInteger();
		final List<String> calls = new CopyOnWriteArrayList<>();
		boolean fail;

		Sync(OsrsCloudSession cloud)
		{
			this.cloud = cloud;
		}

		@Override
		public SyncV2Status status()
		{
			return status;
		}

		@Override
		public void syncNow()
		{
			syncNow.incrementAndGet();
		}

		@Override
		public void sendAgain(String account)
		{
		}

		@Override
		public void signingOut()
		{
			calls.add("signingOut, signed in: " + cloud.isLoggedIn());
			assertTrue(Thread.currentThread().getName().equals(OsrsCloudSession.THREAD_NAME));
			if (fail)
			{
				throw new IllegalStateException("offline");
			}
		}
	}

	/** Sync, and following the sign-in, repeat on this thread: an Error ended them for the session, unseen. */
	@Test
	public void theThreadSurvivesAnError() throws Exception
	{
		java.util.concurrent.CountDownLatch runs = new java.util.concurrent.CountDownLatch(3);
		try (Logged log = new Logged())
		{
			cloud.scheduleOnSyncThread(() ->
			{
				runs.countDown();
				if (runs.getCount() == 2)
				{
					throw new AssertionError("sync thread boom");
				}
			}, 5);
			assertTrue(runs.await(20, TimeUnit.SECONDS));
			assertEquals(1, log.count("sync thread boom"));
		}
	}

	/** The page says "waiting for you to approve" until it is told. */
	@Test
	public void aSignInThatFailsWithAnErrorIsOver() throws Exception
	{
		try (Logged log = new Logged())
		{
			server.failPolls = new AssertionError("sign-in boom");
			try
			{
				cloud.startDeviceLogin(code -> {}).get(20, TimeUnit.SECONDS);
				org.junit.Assert.fail("signed in");
			}
			catch (java.util.concurrent.ExecutionException e)
			{
				assertEquals("sign-in boom", e.getCause().getMessage());
			}
			assertEquals(1, log.count("sign-in boom"));
		}
		server.failPolls = null;
		signIn();
		assertTrue(cloud.isLoggedIn());
	}
}
