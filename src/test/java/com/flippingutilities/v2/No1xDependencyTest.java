package com.flippingutilities.v2;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * 1.x's data classes are only a file format now: what reads 1.x files (the upgrade, the re-import) and writes them (the
 * escape hatch) may use them, nothing else. Everything that shows or records trades works on 2.0's records, so no 1.x
 * account is ever loaded to run the plugin.
 */
public class No1xDependencyTest
{
	private static final Path MAIN = Paths.get("src/main/java/com/flippingutilities");
	private static final Pattern IN_1X = Pattern.compile(
		"\\b(AccountData|FlippingItem|OfferEvent|HistoryManager|PartialOffer|RecipeFlip|RecipeFlipGroup|TradePersister)\\b");
	private static final List<String> ALLOWED = Arrays.asList("model/", "db/", "v2/storage/v1/", "v2/migration/",
		"v2/data/AnonymisedHistoryExport.java", "v2/recipes/V1Recipes.java");

	@Test
	public void only1xFileReadersUseThe1xModel() throws IOException
	{
		List<String> found = new ArrayList<>();
		int files = 0;
		List<Path> sources;
		try (Stream<Path> s = Files.walk(MAIN))
		{
			sources = s.filter(p -> p.toString().endsWith(".java")).collect(Collectors.toList());
		}
		for (Path p : sources)
		{
			files++;
			String name = MAIN.relativize(p).toString().replace('\\', '/');
			if (ALLOWED.stream().anyMatch(name::startsWith))
			{
				continue;
			}
			String code = new String(Files.readAllBytes(p), StandardCharsets.UTF_8)
				.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("//[^\n]*", "");
			if (IN_1X.matcher(code).find())
			{
				found.add(name);
			}
		}
		assertTrue("the sources were read", files > 300);
		assertEquals("use 2.0's records (v2.model), or move the 1.x file handling to v2.storage.v1", new ArrayList<>(), found);
	}
}
