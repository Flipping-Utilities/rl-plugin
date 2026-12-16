package com.flippingutilities.v2.settings;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * Review M28: the Plugin Hub replaces build.gradle ({@code build=standard}), so the committed build-info.properties is
 * what Hub users run. It must hold literal values, and the same version as the two build files.
 */
public class BuildInfoResourceTest
{
	private static final Path RESOURCE = Paths.get("src", "main", "resources", "com", "flippingutilities", "build-info.properties");

	private static Properties committed() throws Exception
	{
		Properties p = new Properties();
		try (InputStream in = Files.newInputStream(RESOURCE))
		{
			p.load(in);
		}
		return p;
	}

	@Test
	public void committedFileHasNoPlaceholder() throws Exception
	{
		String text = new String(Files.readAllBytes(RESOURCE), StandardCharsets.UTF_8);
		assertFalse("build-info.properties must not hold a placeholder: " + text, text.contains("${"));
		Properties p = committed();
		BuildInfo hub = BuildInfo.from(p.getProperty("version"), p.getProperty("channel"));
		assertEquals("a Hub build (the committed file as is) is a release", BuildInfo.Channel.RELEASE, hub.channel());
		assertNotEquals("dev", hub.version());
	}

	@Test
	public void committedVersionMatchesTheBuildFiles() throws Exception
	{
		String version = committed().getProperty("version");
		String gradle = new String(Files.readAllBytes(Paths.get("build.gradle")), StandardCharsets.UTF_8);
		Matcher m = Pattern.compile("(?m)^version\\s*=\\s*'([^']+)'").matcher(gradle);
		assertTrue(m.find());
		assertEquals("build.gradle version", m.group(1), version);
		Properties hub = new Properties();
		try (InputStream in = Files.newInputStream(Paths.get("runelite-plugin.properties")))
		{
			hub.load(in);
		}
		assertEquals("runelite-plugin.properties version", hub.getProperty("version"), version);
	}

	@Test
	public void gradleBuildStillSetsTheChannel()
	{
		// what processResources writes for ./gradlew jar -Pchannel=beta, and for a plain build
		assertEquals(BuildInfo.Channel.BETA, BuildInfo.from("1.4.1", "beta").channel());
		assertEquals(BuildInfo.Channel.RELEASE, BuildInfo.from("1.4.1", "").channel());
		assertEquals(BuildInfo.Channel.BETA, BuildInfo.from("2.0.0-beta.1", "").channel());
	}
}
