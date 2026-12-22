package com.flippingutilities.v2.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.List;
import net.runelite.client.util.Filepath;
import org.junit.Assume;

/**
 * The real v1 files (read-only copies kept outside the repo). Tests using them are skipped unless the folder is
 * given explicitly with -Dv2.corpus=<dir> or V2_CORPUS: no relative fallback, so a run's cost never depends on where
 * the checkout sits.
 */
final class Corpus
{
	static final List<String> ACCOUNTS = Arrays.asList("Novitas", "TakinaInoue", "Pak hem", "A big flip");

	private Corpus()
	{
	}

	static Path dir()
	{
		String p = System.getProperty("v2.corpus", System.getenv("V2_CORPUS"));
		Path d = p != null ? Paths.get(p) : Paths.get("corpus-not-set");
		return d.toAbsolutePath().normalize();
	}

	static void assumePresent()
	{
		Assume.assumeTrue("corpus not found at " + dir(), Files.isRegularFile(dir().resolve("Novitas.json")));
	}

	/** Copies one corpus file into a fresh game root and returns the root. */
	static Filepath gameRootWith(String account) throws IOException
	{
		Path root = Files.createTempDirectory("w1-corpus-");
		Files.copy(dir().resolve(account + ".json"), root.resolve(account + ".json"), StandardCopyOption.COPY_ATTRIBUTES);
		return Filepath.Unchecked.getRooted(root);
	}

	static String hashOf(String account)
	{
		// stable fake account hash per corpus account
		return Long.toUnsignedString(LongIntMap.hash("corpus:" + account));
	}
}
