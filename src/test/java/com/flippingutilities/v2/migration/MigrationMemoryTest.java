package com.flippingutilities.v2.migration;

import com.flippingutilities.SlowTests;
import org.junit.experimental.categories.Category;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * W3 acceptance, memory: the largest corpus history (Novitas, 47 MB of 1.x JSON, ~179k orders) converts and opens in
 * a child JVM capped at {@link #HEAP}. 1.x itself holds that whole file in memory, so the cap is the plugin's own
 * footprint for this account plus the engine's 80 MB replay budget, not a fresh allowance. Skipped without the corpus.
 */
@Category(SlowTests.class)
public class MigrationMemoryTest
{
	static final String HEAP = "-Xmx384m";

	@Test
	public void theLargestHistoryConvertsInABoundedHeap() throws Exception
	{
		MigrationCorpus.assumePresent();
		for (MigrationMode mode : Arrays.asList(MigrationMode.RECALC, MigrationMode.HYBRID))
		{
			String line = probe("Novitas", mode);
			assertTrue(line, line != null && line.startsWith("PROBE Novitas"));
			System.out.println("[memory] " + line);
		}
		// the old-stock answer is written as the first derivation goes, its lines held until every component is derived
		String line = probe("Novitas", MigrationMode.RECALC, OldStock.Answer.USED);
		assertTrue(line, line != null && line.startsWith("PROBE Novitas"));
		System.out.println("[memory] " + line);
	}

	static String probe(String name, MigrationMode mode) throws Exception
	{
		return probe(name, mode, OldStock.Answer.LATER);
	}

	static String probe(String name, MigrationMode mode, OldStock.Answer oldStock) throws Exception
	{
		String java = System.getProperty("java.home") + File.separator + "bin" + File.separator + "java";
		List<String> cmd = new ArrayList<>(Arrays.asList(java, HEAP, "-cp", System.getProperty("java.class.path"),
			MigrationProbe.class.getName(), MigrationCorpus.dir().toString(), name, mode.name(), oldStock.name()));
		Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
		StringBuilder out = new StringBuilder();
		String result = null;
		try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8)))
		{
			String line;
			while ((line = r.readLine()) != null)
			{
				out.append(line).append('\n');
				if (line.startsWith("PROBE "))
				{
					result = line;
				}
			}
		}
		assertTrue("probe timed out", p.waitFor(15, TimeUnit.MINUTES));
		String tail = out.length() > 4000 ? out.substring(out.length() - 4000) : out.toString();
		assertEquals("probe " + name + " " + mode + " " + oldStock + " " + HEAP + " failed:\n" + tail, 0, p.exitValue());
		return result;
	}
}
