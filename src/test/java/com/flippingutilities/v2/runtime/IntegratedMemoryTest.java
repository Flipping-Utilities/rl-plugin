package com.flippingutilities.v2.runtime;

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
 * past, the mode the setup window recommends for this history. A recalculation of it keeps ~23k open lots (sales whose
 * buys 1.x never saw) and ~9k backlog suggestions: the lots are kept in compact form since perf follow-up 2 (~8 MB
 * of engine instead of ~20); the backlog (~16 MB) is what keeps it over the budget, so it is held to
 * {@link #RECALC_CEILING_MB} (docs/v2/perf-followup.md). {@code MigrationMemoryTest} only measures the
 * migrator and the engine. Skipped without the corpus.
 */
public class IntegratedMemoryTest
{
	static final String HEAP = "-Xmx384m";
	static final double BUDGET_MB = 30;
	/** Measured 35.5 MB (48.1 MB before perf follow-up 2, 85.7 MB before the first); a ceiling so it can't creep back. */
	static final double RECALC_CEILING_MB = 38;
	private static final Pattern RETAINED = Pattern.compile("retained after login ([0-9.]+) MB");

	@Test
	public void novitasStaysWithinItsLimitsAfterTheUpgradeLoginAndW4() throws Exception
	{
		Path corpus = V2RuntimeTest.corpus();
		Assume.assumeTrue("corpus not found", Files.isRegularFile(corpus.resolve("Novitas.json")));
		for (MigrationMode mode : Arrays.asList(MigrationMode.RECALC, MigrationMode.HYBRID))
		{
			String line = probe(corpus, "Novitas", mode);
			System.out.println("[integrated memory] " + line);
			Matcher m = RETAINED.matcher(line);
			assertTrue(line, m.find());
			double mb = Double.parseDouble(m.group(1));
			double limit = mode == MigrationMode.HYBRID ? BUDGET_MB : RECALC_CEILING_MB;
			assertTrue("Novitas " + mode + " retains " + mb + " MB, limit " + limit + " MB", mb <= limit);
		}
	}

	static String probe(Path corpus, String name, MigrationMode mode) throws Exception
	{
		String java = System.getProperty("java.home") + File.separator + "bin" + File.separator + "java";
		List<String> cmd = new ArrayList<>(Arrays.asList(java, HEAP, "-cp", System.getProperty("java.class.path"),
			IntegratedProbe.class.getName(), corpus.toString(), name, mode.name()));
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
		return result;
	}
}
