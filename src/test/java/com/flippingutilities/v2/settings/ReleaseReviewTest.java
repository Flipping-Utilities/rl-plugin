package com.flippingutilities.v2.settings;

import com.flippingutilities.FlippingConfig;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.Test;

import static org.junit.Assert.*;

/** Review M29 (host defaults persisted into profiles) and M30 (reflection in main). */
public class ReleaseReviewTest
{
	@Test
	public void hostSettingsDefaultToEmptyAndResolveInCode()
	{
		FlippingConfig c = new FlippingConfig()
		{
		};
		assertEquals("RuneLite persists defaults: an empty one can't freeze a host", "", c.siteUrl());
		assertEquals("", c.convexUrl());
		assertEquals(OsrsCloudHosts.SITE, OsrsCloudHosts.site(c.siteUrl()));
		assertEquals(OsrsCloudHosts.CONVEX, OsrsCloudHosts.convex(c.convexUrl()));
		assertEquals("a typed value wins", "http://localhost:3000", OsrsCloudHosts.site(" http://localhost:3000 "));
	}

	@Test
	public void migrationUnsetsTheOldPersistedHostDefaultsOnly()
	{
		ConfigMigrationTest.MapStore beta = new ConfigMigrationTest.MapStore();
		beta.values.put(ConfigMigration.VERSION_KEY, "1");
		beta.values.put("siteUrl", "https://beta.osrs.cloud");
		beta.values.put("convexUrl", "https://c.osrs.cloud/");
		assertTrue(ConfigMigration.migrate(beta).ran);
		assertNull(beta.get("siteUrl"));
		assertNull(beta.get("convexUrl"));

		ConfigMigrationTest.MapStore dev = new ConfigMigrationTest.MapStore();
		dev.values.put(ConfigMigration.VERSION_KEY, "1");
		dev.values.put("siteUrl", "http://localhost:3000");
		ConfigMigration.migrate(dev);
		assertEquals("a host the user typed is kept", "http://localhost:3000", dev.get("siteUrl"));
		assertEquals(String.valueOf(ConfigMigration.CURRENT_VERSION), dev.get(ConfigMigration.VERSION_KEY));
	}

	@Test
	public void syncFollowsItsSettingAndGroupsStayOff()
	{
		// sync v2's blockers (review L2, L3, M4) are fixed: it runs when the hidden setting asks for it, never otherwise
		assertTrue(com.flippingutilities.v2.sync.LatentFeatures.SYNC_V2_READY);
		assertTrue(com.flippingutilities.v2.sync.LatentFeatures.syncV2(true));
		assertFalse(com.flippingutilities.v2.sync.LatentFeatures.syncV2(false));
		// review L1: the hidden groups don't ship
		assertFalse(com.flippingutilities.v2.sync.LatentFeatures.GROUPS_READY);
	}

	@Test
	public void mainSourcesUseNoReflectionProxies() throws IOException
	{
		List<String> offenders = new ArrayList<>();
		Path main = Paths.get("src", "main", "java");
		try (Stream<Path> files = Files.walk(main))
		{
			for (Path p : (Iterable<Path>) files.filter(f -> f.toString().endsWith(".java"))::iterator)
			{
				String s = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
				if (s.contains("java.lang.reflect.Proxy") || s.contains("java.lang.reflect.InvocationHandler")
					|| s.contains("java.lang.reflect.Method") || s.contains(".setAccessible("))
				{
					offenders.add(main.relativize(p).toString());
				}
			}
		}
		assertTrue("Plugin Hub review: no reflection outside Gson types " + offenders, offenders.isEmpty());
	}
}
