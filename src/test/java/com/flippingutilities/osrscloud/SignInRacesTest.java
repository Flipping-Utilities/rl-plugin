package com.flippingutilities.osrscloud;

import com.google.gson.Gson;
import java.io.RandomAccessFile;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import net.runelite.client.util.Filepath;
import okhttp3.OkHttpClient;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/** A sign-in or a sign-out that crosses something else. */
public class SignInRacesTest
{
	private static final Gson GSON = new Gson();

	private final ScheduledExecutorService thread = Executors.newSingleThreadScheduledExecutor();
	private Path dir;

	@Before
	public void setUp() throws Exception
	{
		dir = Files.createTempDirectory("sign-in-races");
	}

	@After
	public void tearDown()
	{
		thread.shutdownNow();
	}

	private SessionFile file()
	{
		return new SessionFile(GSON, Filepath.Unchecked.getRooted(dir));
	}

	/** A site whose answers the test holds back. */
	private static final class Site extends SiteApi
	{
		final CountDownLatch asked = new CountDownLatch(1);
		final CountDownLatch approved = new CountDownLatch(1);
		final CountDownLatch exchanging = new CountDownLatch(1);
		final CountDownLatch exchanged = new CountDownLatch(1);

		Site()
		{
			super(new OkHttpClient(), GSON, () -> "http://localhost");
		}

		@Override
		public DeviceCode requestDeviceCode()
		{
			return GSON.fromJson("{\"device_code\":\"d\",\"user_code\":\"ABCD\",\"interval\":1,\"expires_in\":600}", DeviceCode.class);
		}

		@Override
		public DeviceToken pollDeviceToken(String code)
		{
			asked.countDown();
			hold(approved);
			return GSON.fromJson("{\"access_token\":\"token\"}", DeviceToken.class);
		}

		@Override
		public String fetchConvexToken(String session)
		{
			exchanging.countDown();
			hold(exchanged);
			return "a.b.c";
		}

		private static void hold(CountDownLatch until)
		{
			try
			{
				assertTrue(until.await(20, TimeUnit.SECONDS));
			}
			catch (InterruptedException e)
			{
				throw new IllegalStateException(e);
			}
		}
	}

	@Test
	public void cancelledWhileTheSiteIsAsked() throws Exception
	{
		Site site = new Site();
		SiteAuth auth = new SiteAuth(site, file(), System::currentTimeMillis);
		CompletableFuture<Void> login = auth.startDeviceLogin(thread, c -> { });
		assertTrue(site.asked.await(20, TimeUnit.SECONDS));
		auth.cancelDeviceLogin();
		site.approved.countDown();
		thread.submit(() -> { }).get(20, TimeUnit.SECONDS);
		assertTrue(login.isCancelled());
		assertFalse(auth.isLoggedIn());
		assertNull("nothing is stored", file().load());
	}

	/** Signed in, or not: a cancel that comes too late never leaves half of it. */
	@Test
	public void cancelledOnceItIsStored() throws Exception
	{
		Site site = new Site();
		site.approved.countDown();
		SiteAuth auth = new SiteAuth(site, file(), System::currentTimeMillis);
		CompletableFuture<Void> login = auth.startDeviceLogin(thread, c -> { });
		assertTrue(site.exchanging.await(20, TimeUnit.SECONDS));
		auth.cancelDeviceLogin();
		site.exchanged.countDown();
		login.get(20, TimeUnit.SECONDS);
		assertTrue(auth.isLoggedIn());
	}

	/** Windows: another program holds the session file at the first look after another window signed out. */
	@Test
	public void aSignOutElsewhereIsSeenOnceTheFileCanBeRead() throws Exception
	{
		assumeTrue(java.io.File.pathSeparator.equals(";"));
		SiteSession in = new SiteSession();
		in.setSessionToken("token");
		SessionFile mine = file();
		mine.save(in);
		SiteAuth here = new SiteAuth(new Site(), mine, System::currentTimeMillis);
		assertTrue(here.isLoggedIn());

		new SiteAuth(new Site(), file(), System::currentTimeMillis).logout();
		try (RandomAccessFile f = new RandomAccessFile(dir.resolve(SessionFile.NAME).toFile(), "rw"); FileLock held = f.getChannel().lock())
		{
			assertTrue(held.isValid());
			here.follow();
			assertTrue("not read yet", here.isLoggedIn());
		}
		here.follow();
		assertFalse(here.isLoggedIn());
		assertEquals(SiteAuth.SignedOut.ELSEWHERE, here.signedOut());
	}

	@Test
	public void aDamagedSessionFileIsReadOnce() throws Exception
	{
		Files.write(dir.resolve(SessionFile.NAME), "{\"sessionToken\":".getBytes());
		SessionFile mine = file();
		assertTrue(mine.changedElsewhere());
		assertNull(mine.load());
		assertFalse(mine.changedElsewhere());
	}
}
