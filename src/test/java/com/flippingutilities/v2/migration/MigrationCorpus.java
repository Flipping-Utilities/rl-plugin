package com.flippingutilities.v2.migration;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.List;
import net.runelite.client.util.Filepath;
import org.junit.Assume;

/** The real v1 files (read-only copies in scratch/v2-poc/data, never in the repo); skipped when absent (CI). */
final class MigrationCorpus
{
	static final List<String> ACCOUNTS = Arrays.asList("Novitas", "TakinaInoue", "Pak hem", "A big flip");

	private MigrationCorpus()
	{
	}

	static Path dir()
	{
		String p = System.getProperty("v2.corpus", System.getenv("V2_CORPUS"));
		Path d = p != null ? Paths.get(p) : Paths.get("..", "..", "..", "scratch", "v2-poc", "data");
		return d.toAbsolutePath().normalize();
	}

	static boolean present()
	{
		return Files.isRegularFile(dir().resolve("Novitas.json"));
	}

	static void assumePresent()
	{
		Assume.assumeTrue("corpus not found at " + dir(), present());
	}

	/** Copies corpus files into a fresh game root (attributes kept) and returns it. */
	static Path rootWith(String... accounts) throws IOException
	{
		Path root = Files.createTempDirectory("w3-corpus-");
		for (String a : accounts)
		{
			Files.copy(dir().resolve(a + ".json"), root.resolve(a + ".json"), StandardCopyOption.COPY_ATTRIBUTES);
		}
		return root;
	}

	static Filepath fp(Path p)
	{
		return Filepath.Unchecked.getRooted(p);
	}
}
