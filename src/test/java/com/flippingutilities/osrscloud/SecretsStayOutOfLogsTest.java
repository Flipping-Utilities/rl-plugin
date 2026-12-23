package com.flippingutilities.osrscloud;

import com.flippingutilities.utilities.TokenResponse;
import com.google.gson.Gson;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.util.Collections;
import java.util.concurrent.TimeUnit;
import net.runelite.client.util.Filepath;
import org.junit.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.spi.LocationAwareLogger;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** Players paste their RuneLite log on Discord: a token may never be in it, whatever goes wrong. */
public class SecretsStayOutOfLogsTest
{
	private static final String SECRET = "sess-very-secret";

	@Test
	public void tokensAreNotInTheTextOfWhatHoldsThem()
	{
		Gson gson = new Gson();
		for (Object o : new Object[]{
			gson.fromJson("{\"sessionToken\":\"" + SECRET + "\"}", SiteSession.class),
			gson.fromJson("{\"device_code\":\"" + SECRET + "\",\"user_code\":\"ABCD\"}", SiteApi.DeviceCode.class),
			gson.fromJson("{\"access_token\":\"" + SECRET + "\"}", SiteApi.DeviceToken.class),
			gson.fromJson("{\"access_token\":\"" + SECRET + "\"}", TokenResponse.class)})
		{
			assertTrue("the test sets it", gson.toJson(o).contains(SECRET));
			assertFalse(o.getClass() + " shows it", o.toString().contains(SECRET));
		}
	}

	/** Everything the class logs goes to System.err (slf4j-simple). */
	private static void logAll(Class<?> c) throws ReflectiveOperationException
	{
		Object logger = LoggerFactory.getLogger(c);
		Field level = logger.getClass().getDeclaredField("currentLogLevel");
		level.setAccessible(true);
		level.set(logger, LocationAwareLogger.TRACE_INT);
	}

	@Test
	public void aSignInAndEverythingThatCanGoWrongLogsNoToken() throws Exception
	{
		for (Class<?> c : new Class<?>[]{SiteAuth.class, SiteApi.class, OsrsCloudSession.class, SessionFile.class})
		{
			logAll(c);
		}
		PrintStream err = System.err;
		ByteArrayOutputStream log = new ByteArrayOutputStream();
		System.setErr(new PrintStream(log, true, "UTF-8"));
		FakeSiteServer server = new FakeSiteServer();
		server.validSession = SECRET;
		OsrsCloudSession cloud = new OsrsCloudSession(server.client(), new Gson(), () -> FakeSiteServer.SITE, () -> FakeSiteServer.CONVEX,
			() -> "osrs", new SessionFile(new Gson(), Filepath.Unchecked.getRooted(Files.createTempDirectory("secrets"))));
		String jwt;
		try
		{
			cloud.startDeviceLogin(url -> { }).get(20, TimeUnit.SECONDS);
			jwt = cloud.getAuth().getJwt();
			server.offline = true;
			cloud.pushSlots("Zezima", "1", Collections.emptyList());
			server.offline = false;
			server.broken = 500;
			cloud.pushSlots("Zezima", "1", Collections.emptyList());
			server.broken = 0;
			server.validSession = "another";
			server.userId = "another";
			cloud.pushSlots("Zezima", "1", Collections.emptyList());
			assertFalse("the site refused it", cloud.isLoggedIn());
		}
		finally
		{
			System.setErr(err);
			cloud.shutdown();
		}
		String text = log.toString("UTF-8");
		assertTrue("it is logged that it went wrong: " + text, text.contains("couldn't push slots"));
		assertFalse(text, text.contains(SECRET) || text.contains(jwt) || text.contains("dev-1"));
	}
}
