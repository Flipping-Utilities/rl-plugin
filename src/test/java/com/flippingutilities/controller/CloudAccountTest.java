package com.flippingutilities.controller;

import com.flippingutilities.osrscloud.FakeSiteServer;
import com.flippingutilities.osrscloud.OsrsCloudSession;
import com.flippingutilities.osrscloud.SessionFile;
import com.flippingutilities.osrscloud.SyncControl;
import com.flippingutilities.v2.runtime.V2Runtime;
import com.flippingutilities.v2.sync.SyncV2Status;
import com.flippingutilities.v2.ui.model.CloudSnapshot;
import com.flippingutilities.v2.ui.model.CloudSource.Option;
import com.google.gson.Gson;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import net.runelite.client.util.Filepath;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** Every state of the osrs.cloud page, over the real sign-in and a fake site. */
public class CloudAccountTest
{
	private final FakeSiteServer server = new FakeSiteServer();
	private final Map<Option, Boolean> settings = new EnumMap<>(Option.class);
	private final List<String> opened = new CopyOnWriteArrayList<>();
	private final List<OsrsCloudSession> sessions = new ArrayList<>();
	private volatile SyncV2Status status;
	private volatile int syncs;
	private Path dir;
	private long now = 1_800_000_000_000L;
	private OsrsCloudSession session;
	private CloudAccount cloud;

	private volatile boolean turnedOff;
	private final List<String> sentAgain = new CopyOnWriteArrayList<>();

	@Before
	public void setUp() throws Exception
	{
		dir = Files.createTempDirectory("cloud-account");
		session = client();
		session.attachSync(new SyncControl()
		{
			@Override
			public SyncV2Status status()
			{
				return status;
			}

			@Override
			public void syncNow()
			{
				syncs++;
			}

			@Override
			public void sendAgain(String account)
			{
				sentAgain.add(account);
			}

			@Override
			public void signingOut()
			{
			}
		});
		cloud = over(session);
	}

	@After
	public void tearDown()
	{
		sessions.forEach(OsrsCloudSession::shutdown);
	}

	/** A RuneLite window of this computer. */
	private OsrsCloudSession client()
	{
		OsrsCloudSession s = new OsrsCloudSession(server.client(), new Gson(), () -> FakeSiteServer.SITE,
			() -> "osrs", new SessionFile(new Gson(), Filepath.Unchecked.getRooted(dir)));
		sessions.add(s);
		return s;
	}

	private final List<V2Runtime.Synced> accounts = new CopyOnWriteArrayList<>();

	@Test
	public void theAccountsAreNamedBeforeTheSignInAndEachCanStayHere() throws Exception
	{
		accounts.add(new V2Runtime.Synced("11", "Main", false));
		accounts.add(new V2Runtime.Synced("22", "Alt", false));
		accounts.add(new V2Runtime.Synced(null, "Old name", false));
		assertEquals(CloudSnapshot.SignIn.SIGNED_OUT, cloud.cloud().getSignIn());
		assertEquals("[Main on, Alt on]", names());
		assertEquals(Collections.singletonList("Old name"), cloud.cloud().getUnknownFiles());
		long before = cloud.version();
		cloud.sync("22", false);
		assertEquals("[Main on, Alt off]", names());
		assertTrue("the page draws again", cloud.version() != before);
		assertEquals("nothing is synced for that while signed out", 0, syncs);
	}

	private String names()
	{
		return cloud.cloud().getAccounts().stream().map(a -> a.getName() + (a.isSynced() ? " on" : " off"))
			.collect(java.util.stream.Collectors.toList()).toString();
	}

	private CloudAccount over(OsrsCloudSession s)
	{
		return new CloudAccount(s, new CloudAccount.Settings()
		{
			@Override
			public boolean get(Option option)
			{
				return settings.getOrDefault(option, false);
			}

			@Override
			public void set(Option option, boolean on)
			{
				settings.put(option, on);
				turnedOff = option == Option.SYNC_TRADES ? !on : turnedOff;
			}

			@Override
			public boolean tradesTurnedOff()
			{
				return turnedOff;
			}
		}, new CloudAccount.Accounts()
		{
			@Override
			public List<V2Runtime.Synced> all()
			{
				return accounts;
			}

			@Override
			public void keepHere(String accountId, boolean here)
			{
				accounts.replaceAll(a -> accountId.equals(a.getHash()) ? new V2Runtime.Synced(accountId, a.getName(), here) : a);
			}
		}, id -> "7".equals(id) ? "Pak hem" : id, opened::add, () -> now);
	}

	private static void until(String what, BooleanSupplier done) throws InterruptedException
	{
		long end = System.currentTimeMillis() + 20_000;
		while (!done.getAsBoolean())
		{
			assertTrue("waited for " + what, System.currentTimeMillis() < end);
			Thread.sleep(5);
		}
	}

	private void signIn() throws InterruptedException
	{
		cloud.signIn();
		until("the sign-in", () -> cloud.cloud().signedIn() && settings.getOrDefault(Option.SYNC_TRADES, false));
	}

	private CloudSnapshot.Sync sync(SyncV2Status.State state, SyncV2Status.Reason reason)
	{
		status = SyncV2Status.builder().state(state).reason(reason).syncedAt(reason == null ? now - 60_000 : 0).nextAttemptAt(now + 5).build();
		return cloud.cloud().getSync();
	}

	@Test
	public void signingInShowsTheCodeOpensThePageAndTurnsSyncOnOnceApproved() throws Exception
	{
		server.pendingPolls = 1;
		assertEquals(CloudSnapshot.SignIn.SIGNED_OUT, cloud.cloud().getSignIn());
		long version = cloud.version();

		cloud.signIn();
		until("a code", () -> cloud.cloud().getCode() != null);
		CloudSnapshot c = cloud.cloud();
		assertEquals(CloudSnapshot.SignIn.CODE, c.getSignIn());
		assertEquals("ABCD-1234", c.getCode());
		assertTrue(c.getCodeExpiresAt() > System.currentTimeMillis() + 500_000);
		assertFalse("nothing is sent before the approval", settings.getOrDefault(Option.SYNC_TRADES, false));
		until("the page", () -> opened.size() == 1);
		assertEquals(FakeSiteServer.SITE + "/plugin-login?code=ABCD-1234", opened.get(0));
		cloud.openSignInPage();
		assertEquals(2, opened.size());
		assertTrue(cloud.version() > version);

		until("the approval", () -> cloud.cloud().signedIn() && settings.getOrDefault(Option.SYNC_TRADES, false));
		assertNull(cloud.cloud().getCode());
	}

	@Test
	public void signingInAgainLeavesTradesOffForWhoSwitchedThemOff() throws Exception
	{
		signIn();
		cloud.set(Option.SYNC_TRADES, false);
		cloud.signOut();
		until("the sign-out", () -> !cloud.cloud().signedIn());
		assertTrue(cloud.cloud().isTradesTurnedOff());
		int before = syncs;
		cloud.signIn();
		until("the sign-in", () -> cloud.cloud().signedIn() && syncs > before);
		assertFalse(settings.get(Option.SYNC_TRADES));
		assertEquals(CloudSnapshot.Sync.OFF, cloud.cloud().getSync());
	}

	@Test
	public void aFailedSignInSaysWhy() throws Exception
	{
		server.offline = true;
		cloud.signIn();
		until("no connection", () -> cloud.cloud().getProblem() == CloudSnapshot.Problem.NO_CONNECTION);

		server.offline = false;
		server.broken = 500;
		cloud.signIn();
		assertNull("trying again", cloud.cloud().getProblem());
		until("the site's error", () -> cloud.cloud().getProblem() == CloudSnapshot.Problem.SITE_ERROR);

		server.broken = 0;
		server.deviceError = "access_denied";
		cloud.signIn();
		until("the refusal", () -> cloud.cloud().getProblem() == CloudSnapshot.Problem.DENIED);

		server.deviceError = "expired_token";
		cloud.signIn();
		until("the old code", () -> cloud.cloud().getProblem() == CloudSnapshot.Problem.CODE_EXPIRED);
		assertEquals(CloudSnapshot.SignIn.SIGNED_OUT, cloud.cloud().getSignIn());
		assertFalse(settings.getOrDefault(Option.SYNC_TRADES, false));
	}

	@Test
	public void aCancelledSignInLeavesNothing() throws Exception
	{
		server.pendingPolls = 1_000;
		cloud.signIn();
		until("a code", () -> cloud.cloud().getCode() != null);
		cloud.cancelSignIn();
		assertEquals(CloudSnapshot.SignIn.SIGNED_OUT, cloud.cloud().getSignIn());
		assertNull(cloud.cloud().getProblem());
	}

	@Test
	public void aSessionTheSiteEndedAsksForASignInAgain() throws Exception
	{
		signIn();
		server.validSession = "session-2";
		session.getAuth().invalidateJwt();
		assertFalse(session.pushSlots("Zezima", "123", Collections.emptyList(), null));
		assertFalse(cloud.cloud().signedIn());
		assertEquals(CloudSnapshot.Problem.SESSION_EXPIRED, cloud.cloud().getProblem());

		signIn();
		assertNull(cloud.cloud().getProblem());
		cloud.signOut();
		until("the sign-out", () -> !cloud.cloud().signedIn());
		assertNull("the player's own sign-out is no problem", cloud.cloud().getProblem());
	}

	@Test
	public void anotherWindowsSignInAndSignOutCountHere() throws Exception
	{
		OsrsCloudSession otherSession = client();
		CloudAccount other = over(otherSession);
		signIn();
		until("the other window", () -> other.cloud().signedIn());
		assertEquals(cloud.cloud().getUserName(), other.cloud().getUserName());

		other.signOut();
		until("the sign-out here", () -> !cloud.cloud().signedIn());
		assertEquals(CloudSnapshot.Problem.SIGNED_OUT_ELSEWHERE, cloud.cloud().getProblem());
		assertNull(other.cloud().getProblem());
	}

	@Test
	public void theSyncStateSaysWhatHappens() throws Exception
	{
		signIn();
		status = null;
		assertEquals("no history loaded yet", CloudSnapshot.Sync.STARTING, cloud.cloud().getSync());
		assertEquals(CloudSnapshot.Sync.STARTING, sync(SyncV2Status.State.IDLE, null));
		assertEquals(CloudSnapshot.Sync.SYNCED, sync(SyncV2Status.State.WRITER, null));
		assertEquals(now - 60_000, cloud.cloud().getSyncedAt());
		assertEquals(CloudSnapshot.Sync.SYNCED, sync(SyncV2Status.State.FOLLOWER, null));
		assertEquals(CloudSnapshot.Sync.SYNCED, sync(SyncV2Status.State.SYNCED, null));
		status = SyncV2Status.builder().state(SyncV2Status.State.WRITER).syncedAt(now).sending(Collections.singleton("7")).build();
		assertEquals("something that is due didn't go yet", CloudSnapshot.Sync.STARTING, cloud.cloud().getSync());
		assertEquals(CloudSnapshot.Sync.OTHER_WINDOW, sync(SyncV2Status.State.IDLE, SyncV2Status.Reason.OTHER_CLIENT));
		assertEquals(CloudSnapshot.Sync.LATER, sync(SyncV2Status.State.IDLE, SyncV2Status.Reason.FIRST_SYNC_LATER));
		assertEquals(CloudSnapshot.Sync.OFFLINE, sync(SyncV2Status.State.OFFLINE, SyncV2Status.Reason.NO_CONNECTION));
		assertEquals(CloudSnapshot.Sync.SITE_ERROR, sync(SyncV2Status.State.OFFLINE, SyncV2Status.Reason.SITE_ERROR));
		assertEquals(CloudSnapshot.Sync.PLUGIN_TOO_OLD, sync(SyncV2Status.State.INCOMPATIBLE, SyncV2Status.Reason.PLUGIN_TOO_OLD));

		status = SyncV2Status.builder().state(SyncV2Status.State.WRITER).syncedAt(now).shares(Collections.singletonMap("8",
			new SyncV2Status.Shared("7", SyncV2Status.Shared.Why.ASK))).build();
		assertEquals(Collections.singletonMap("8", new CloudSnapshot.Shared("Pak hem", SyncV2Status.Shared.Why.ASK)), cloud.cloud().getSharedWith());
		status = status.toBuilder().shares(Collections.singletonMap("8", new SyncV2Status.Shared("Old name.json", SyncV2Status.Shared.Why.FILE))).build();
		assertEquals("Old name", cloud.cloud().getSharedWith().get("8").getName());
		assertEquals(CloudSnapshot.Sync.SYNCED, cloud.cloud().getSync());

		status = SyncV2Status.builder().state(SyncV2Status.State.WRITER).syncedAt(now)
			.accounts(Collections.singletonMap("7", SyncV2Status.AccountState.OTHER_USER)).build();
		assertEquals(Collections.singletonList("Pak hem"), cloud.cloud().getOthersAccounts());
		status = status.toBuilder().accounts(Collections.singletonMap("7", SyncV2Status.AccountState.REMOVED)).build();
		assertEquals(Collections.emptyList(), cloud.cloud().getOthersAccounts());
		assertEquals("listed, though only another computer plays it", "[Pak hem REMOVED]", gone());
		status = status.toBuilder().accounts(Collections.singletonMap("7", SyncV2Status.AccountState.VANISHED)).build();
		assertEquals("[Pak hem VANISHED]", gone());

		cloud.set(Option.SYNC_TRADES, false);
		assertEquals(CloudSnapshot.Sync.OFF, cloud.cloud().getSync());
	}

	private String gone()
	{
		return cloud.cloud().getAccounts().stream().map(a -> a.getName() + (a.getGone() == null ? "" : " " + a.getGone()))
			.collect(java.util.stream.Collectors.toList()).toString();
	}

	@Test
	public void aGoneAccountIsSentAgainOnce() throws Exception
	{
		signIn();
		accounts.add(new V2Runtime.Synced("11", "Main", false));
		accounts.add(new V2Runtime.Synced("22", "Alt", false));
		sync(SyncV2Status.State.WRITER, null);
		Map<String, SyncV2Status.AccountState> states = new java.util.TreeMap<>();
		states.put("11", SyncV2Status.AccountState.WRITER);
		states.put("22", SyncV2Status.AccountState.VANISHED);
		status = status.toBuilder().accounts(states).build();
		assertEquals("[Main, Alt VANISHED]", gone());
		cloud.sendAgain("22");
		assertEquals(Collections.singletonList("22"), sentAgain);
		assertEquals("until the next round", "[Main, Alt]", gone());
		assertEquals(CloudSnapshot.Sync.STARTING, cloud.cloud().getSync());
		now += 1_000;
		status = status.toBuilder().syncedAt(now).build();
		assertEquals("the site still doesn't take it", "[Main, Alt VANISHED]", gone());
		cloud.sync("22", false);
		assertEquals("one that stays here isn't sent, so nothing is wrong with it", "[Main, Alt]", gone());
	}

	@Test
	public void syncNowShowsUntilARoundAnswers() throws Exception
	{
		signIn();
		assertEquals(CloudSnapshot.Sync.SYNCED, sync(SyncV2Status.State.WRITER, null));
		int before = syncs;
		cloud.syncNow();
		assertEquals(before + 1, syncs);
		assertEquals(CloudSnapshot.Sync.STARTING, cloud.cloud().getSync());
		now += 1_000;
		status = status.toBuilder().syncedAt(now).build();
		assertEquals(CloudSnapshot.Sync.SYNCED, cloud.cloud().getSync());
	}

	@Test
	public void aRoundThatWentWellIsNotAChange() throws Exception
	{
		signIn();
		sync(SyncV2Status.State.WRITER, null);
		long version = cloud.version();
		status = status.toBuilder().syncedAt(now).nextAttemptAt(now + 30_000).cursor(99).build();
		assertEquals("every page would reload every 30 s", version, cloud.version());
		sync(SyncV2Status.State.OFFLINE, SyncV2Status.Reason.NO_CONNECTION);
		assertEquals(version + 1, cloud.version());
	}
}
