package com.flippingutilities.sync;

import com.flippingutilities.controller.OsrsCloudHandler;
import com.flippingutilities.utilities.SlotState;
import com.google.gson.Gson;
import okhttp3.OkHttpClient;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertNotNull;

/**
 * Opt-in live check of the osrs.cloud sign-in and the live slot push against a REAL site. Skipped unless
 * OSRSCLOUD_E2E_SITE and OSRSCLOUD_E2E_SESSION are set:
 * <pre>
 * OSRSCLOUD_E2E_SITE=https://beta.osrs.cloud OSRSCLOUD_E2E_SESSION=&lt;better-auth session token&gt; ./gradlew e2eTest
 * </pre>
 * Optional: OSRSCLOUD_E2E_ACCOUNT (synthetic account id, default 999000000000000001), OSRSCLOUD_E2E_CONVEX (default
 * https://c.osrs.cloud). OSRSCLOUD_E2E_SITE=fake OSRSCLOUD_E2E_SESSION=session-1 runs it against the in-memory
 * {@link FakeSiteServer} instead (checks the test itself, no network).
 * <p>
 * It uses the plugin's own classes: {@link SiteAuth} (session token to Convex JWT), {@link SiteApi}, and
 * {@link OsrsCloudHandler#slotArgs} + {@code slots:pushFromPlugin} (the body of the live slot push). The ledger sync (v2)
 * has its own live check, {@code BetaSyncCheckTest} ({@code ./gradlew betaSyncCheck}).
 */
public class OsrsCloudLiveE2ETest
{
	private static final String RSN = "E2E Tester";
	private static final String GAME = "osrs";

	private String site;
	private String convex;
	private String accountId;
	private SiteApi api;
	private SiteAuth auth;
	private SiteSession session;

	@Before
	public void setUp()
	{
		site = System.getenv("OSRSCLOUD_E2E_SITE");
		String token = System.getenv("OSRSCLOUD_E2E_SESSION");
		Assume.assumeTrue("set OSRSCLOUD_E2E_SITE and OSRSCLOUD_E2E_SESSION to run the live e2e test",
			site != null && !site.isEmpty() && token != null && !token.isEmpty());
		convex = envOr("OSRSCLOUD_E2E_CONVEX", "https://c.osrs.cloud");
		accountId = envOr("OSRSCLOUD_E2E_ACCOUNT", "999000000000000001");

		OkHttpClient http = new OkHttpClient.Builder()
			.connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).writeTimeout(60, TimeUnit.SECONDS)
			.build();
		if ("fake".equals(site))
		{
			//self-check of this test against the in-memory server (OSRSCLOUD_E2E_SESSION=session-1)
			FakeSiteServer fake = new FakeSiteServer();
			fake.now = System.currentTimeMillis();
			http = fake.client();
			site = FakeSiteServer.SITE;
			convex = FakeSiteServer.CONVEX;
		}
		api = new SiteApi(http, new Gson(), () -> site, () -> convex);
		session = new SiteSession();
		session.setSessionToken(token);
		auth = new SiteAuth(api, new SiteAuth.SessionStore()
		{
			@Override
			public SiteSession load()
			{
				return session;
			}

			@Override
			public void save(SiteSession s)
			{
				session = s;
			}
		}, System::currentTimeMillis);
	}

	private static String envOr(String name, String fallback)
	{
		String v = System.getenv(name);
		return v == null || v.isEmpty() ? fallback : v;
	}

	@Test
	public void signInAndLiveSlots() throws Exception
	{
		// session -> convex jwt
		String userId = auth.getUserId();
		assertNotNull(userId);
		log("logged in as site user " + userId);

		// live slots to convex
		List<SlotState> slots = new ArrayList<>();
		slots.add(new SlotState(true, 4151, 40, new Date(), 0, "ACTIVE", 100, 1000L, 40_000L, new Date()));
		for (int i = 1; i < 8; i++)
		{
			slots.add(SlotState.createEmptySlot(i));
		}
		Map<String, Object> args = OsrsCloudHandler.slotArgs(RSN, accountId, GAME, slots);
		auth.withJwt(jwt -> api.convexMutation(jwt, "slots:pushFromPlugin", args));
		log("slots:pushFromPlugin succeeded");
	}

	private static void log(String message)
	{
		System.out.println("[osrs.cloud e2e] " + message);
	}
}
