package com.flippingutilities.v2.runtime;

import com.flippingutilities.SlowTests;
import org.junit.experimental.categories.Category;
import com.flippingutilities.v2.migration.MigrationMode;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.Assume;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * M1 memory budget on the path a user takes (perf follow-up): the largest corpus history (Novitas) goes through
 * {@link V2Runtime} in a child JVM ({@link IntegratedProbe}): upgrade, login, login slots, the W4 first pass, the
 * sidebar's Profit tab and an item page. What stays reachable after that must fit in {@link #BUDGET_MB} (M1) for keep
 * past, the mode the setup window recommends for this history, and for a recalculation, which keeps ~23k open lots
 * (sales whose buys 1.x never saw) and ~9k backlog suggestions. Both are held to ceilings just over what they measure
 * ({@link #KEEP_PAST_CEILING_MB}, {@link #RECALC_CEILING_MB}, docs/v2/perf-followup.md) so they can't creep back: the
 * lots are kept in compact form (perf follow-up 2) and W4's backlog rows are lean, held to {@link #W4_BACKLOG_MB}. Then
 * a second start (same profile, new runtime) must take W4's phase 1 from the pass cache and show the same view.
 * What is only held softly isn't counted ({@link #NOTHING_SOFT}): the JVM drops it when it isn't read for a while or memory runs short.
 * {@code MigrationMemoryTest} only measures the migrator and the engine. Skipped without the corpus.
 */
@Category(SlowTests.class)
public class IntegratedMemoryTest
{
	static final String HEAP = "-Xmx384m";
	/**
	 * Every GC clears what only soft references hold: the open lots the sidebar and the detectors read last ({@code StubLots}) and the last
	 * item page ({@code ItemPages}). On this history they are 13 MB right after they are read.
	 */
	static final String NOTHING_SOFT = "-XX:SoftRefLRUPolicyMSPerMB=0";
	static final double BUDGET_MB = 30;
	/** Measured 23.4 MB (36.9 MB with lean backlog rows only, 48.1 MB before both, 85.7 MB before the first follow-up). */
	static final double RECALC_CEILING_MB = 26;
	/** Measured 19.2 MB (20.8–21.7 MB with lean backlog rows only, 25.8 MB before both). */
	static final double KEEP_PAST_CEILING_MB = 22;
	/** What W4's first pass adds on a recalculated Novitas (9,412 backlog rows): measured 3.5 to 4.0 MB, 14.8 MB before lean rows. */
	static final double W4_BACKLOG_MB = 4.5;
	private static final Pattern RETAINED = Pattern.compile("retained after login ([0-9.]+) MB");
	private static final Pattern BEFORE_W4 = Pattern.compile("PROBE stage: after upgrade \\+ login ([0-9.]+) MB");
	private static final Pattern AFTER_W4 = Pattern.compile("PROBE stage: after the W4 first pass ([0-9.]+) MB");
	private static final Pattern RESTART = Pattern.compile("PROBE restart: .* same view (true|false), .*items=([0-9]+), cached=([0-9]+), .*removals=([0-9]+),");

	@Test
	public void novitasStaysWithinItsLimitsAfterTheUpgradeLoginAndW4() throws Exception
	{
		Path corpus = V2RuntimeTest.corpus();
		Assume.assumeTrue("corpus not found", Files.isRegularFile(corpus.resolve("Novitas.json")));
		for (MigrationMode mode : Arrays.asList(MigrationMode.RECALC, MigrationMode.HYBRID))
		{
			String out = probe(corpus, "Novitas", mode, "restart");
			String line = find(out, Pattern.compile("(PROBE Novitas .*)"));
			System.out.println("[integrated memory] " + line);
			double mb = Double.parseDouble(find(out, RETAINED));
			double limit = Math.min(BUDGET_MB, mode == MigrationMode.HYBRID ? KEEP_PAST_CEILING_MB : RECALC_CEILING_MB);
			assertTrue("Novitas " + mode + " retains " + mb + " MB, limit " + limit + " MB", mb <= limit);
			double w4 = Double.parseDouble(find(out, AFTER_W4)) - Double.parseDouble(find(out, BEFORE_W4));
			System.out.printf("[integrated memory] Novitas %s: W4 first pass retains %.1f MB%n", mode, w4);
			assertTrue("Novitas " + mode + ": W4's first pass retains " + w4 + " MB, limit " + W4_BACKLOG_MB + " MB", w4 <= W4_BACKLOG_MB);
			// the next start takes phase 1 from the pass cache and shows the same view
			Matcher r = RESTART.matcher(out);
			assertTrue(out, r.find());
			System.out.println("[integrated memory] " + find(out, Pattern.compile("(PROBE restart: .*)")));
			assertEquals("the restart shows the same view", "true", r.group(1));
			int items = Integer.parseInt(r.group(2)), cached = Integer.parseInt(r.group(3));
			assertTrue("the restart takes most items from the cache: " + cached + " of " + items, cached >= items * 0.95);
			assertEquals("the restart's broken-order removal previews come from the cache", "0", r.group(4));
		}
	}

	private static String find(String out, Pattern p)
	{
		Matcher m = p.matcher(out);
		assertTrue("no " + p + " in:\n" + (out.length() > 4000 ? out.substring(out.length() - 4000) : out), m.find());
		return m.group(1);
	}

	/** Runs the probe and returns its whole output. */
	static String probe(Path corpus, String name, MigrationMode mode, String... flags) throws Exception
	{
		String java = System.getProperty("java.home") + File.separator + "bin" + File.separator + "java";
		List<String> cmd = new ArrayList<>(Arrays.asList(java, HEAP, NOTHING_SOFT, "-cp", System.getProperty("java.class.path"),
			IntegratedProbe.class.getName(), corpus.toString(), name, mode.name()));
		cmd.addAll(Arrays.asList(flags));
		Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
		StringBuilder out = new StringBuilder();
		String result = null;
		try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8)))
		{
			String line;
			while ((line = r.readLine()) != null)
			{
				out.append(line).append('\n');
				if (line.startsWith("PROBE " + name + " "))
				{
					result = line;
				}
			}
		}
		assertTrue("probe timed out", p.waitFor(20, TimeUnit.MINUTES));
		String tail = out.length() > 4000 ? out.substring(out.length() - 4000) : out.toString();
		assertEquals("probe " + name + " " + mode + " " + HEAP + " failed:\n" + tail, 0, p.exitValue());
		assertNotNull("no result line:\n" + tail, result);
		return out.toString();
	}
}
