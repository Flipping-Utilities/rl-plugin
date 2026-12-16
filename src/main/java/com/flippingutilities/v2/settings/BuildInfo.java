package com.flippingutilities.v2.settings;

import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;
import java.util.Properties;
import java.util.regex.Pattern;

/**
 * The plugin version and build channel, from {@code build-info.properties}, which Gradle fills in at build time
 * ({@code processResources} in build.gradle). See docs/v2/w9-settings.md "Build channel".
 *
 * <ul>
 *     <li>{@code release}: the Plugin Hub build. Default for any version without a suffix.</li>
 *     <li>{@code beta}: sideloaded tester builds, {@code ./gradlew jar -Pchannel=beta}, or a version containing
 *     {@code -beta} (e.g. {@code 2.0.0-beta.3}). The self-check report is on by default only here.</li>
 *     <li>{@code dev}: a version containing {@code -dev} or {@code SNAPSHOT}, or a classpath without the expanded
 *     file (running from an IDE that skips Gradle).</li>
 * </ul>
 */
public final class BuildInfo
{
	public enum Channel
	{
		RELEASE, BETA, DEV;

		/** As sent in the self-check report ("release" / "beta" / "dev"). */
		public String wire()
		{
			return name().toLowerCase(Locale.ROOT);
		}
	}

	static final String RESOURCE = "/com/flippingutilities/build-info.properties";
	private static final Pattern VERSION = Pattern.compile("[0-9A-Za-z.+_-]{1,32}");
	private static volatile BuildInfo current;

	private final String version;
	private final Channel channel;

	public BuildInfo(String version, Channel channel)
	{
		this.version = version;
		this.channel = channel;
	}

	/** The running build, read once. */
	public static BuildInfo get()
	{
		BuildInfo b = current;
		if (b == null)
		{
			Properties p = new Properties();
			try (InputStream in = BuildInfo.class.getResourceAsStream(RESOURCE))
			{
				if (in != null)
				{
					p.load(in);
				}
			}
			catch (IOException e)
			{
				// unreadable resource: falls through to a dev build
			}
			b = current = from(p.getProperty("version"), p.getProperty("channel"));
		}
		return b;
	}

	/** Derives the build from the (possibly unexpanded or missing) properties. */
	static BuildInfo from(String version, String channel)
	{
		boolean expanded = version != null && !version.contains("${") && VERSION.matcher(version.trim()).matches();
		String v = expanded ? version.trim() : "dev";
		return new BuildInfo(v, channelOf(v, expanded ? channel : null, expanded));
	}

	static Channel channelOf(String version, String channel, boolean expanded)
	{
		if (!expanded)
		{
			return Channel.DEV;
		}
		if (channel != null && !channel.trim().isEmpty() && !channel.contains("${"))
		{
			switch (channel.trim().toLowerCase(Locale.ROOT))
			{
				case "beta":
					return Channel.BETA;
				case "dev":
					return Channel.DEV;
				case "release":
					return Channel.RELEASE;
				default:
					// an unknown value falls back to the version suffix
			}
		}
		String lower = version.toLowerCase(Locale.ROOT);
		if (lower.contains("-beta"))
		{
			return Channel.BETA;
		}
		if (lower.contains("-dev") || lower.contains("snapshot"))
		{
			return Channel.DEV;
		}
		return Channel.RELEASE;
	}

	public String version()
	{
		return version;
	}

	public Channel channel()
	{
		return channel;
	}

	public boolean isBeta()
	{
		return channel == Channel.BETA;
	}

	@Override
	public String toString()
	{
		return version + " (" + channel.wire() + ")";
	}
}
