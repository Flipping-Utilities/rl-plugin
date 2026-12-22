package com.flippingutilities.v2.storage;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import org.junit.rules.ExternalResource;

/**
 * The temp folders storage tests create ({@link TestRecords#tempRoot}, corpus copies), deleted after each test:
 * {@code @Rule public final TempDirs temp = new TempDirs();}. Best effort: a file another process still has open
 * (Windows) stays behind rather than failing the test.
 */
public final class TempDirs extends ExternalResource
{
	private static final List<Path> CREATED = new ArrayList<>();

	/** A new temp folder, registered for deletion by the rule of the running test. */
	static Path create(String prefix) throws IOException
	{
		Path p = Files.createTempDirectory(prefix);
		synchronized (CREATED)
		{
			CREATED.add(p);
		}
		return p;
	}

	@Override
	protected void after()
	{
		List<Path> dirs;
		synchronized (CREATED)
		{
			dirs = new ArrayList<>(CREATED);
			CREATED.clear();
		}
		for (Path p : dirs)
		{
			deleteQuietly(p);
		}
	}

	static void deleteQuietly(Path root)
	{
		if (!Files.exists(root))
		{
			return;
		}
		try
		{
			Files.walkFileTree(root, new SimpleFileVisitor<Path>()
			{
				@Override
				public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
				{
					try
					{
						Files.deleteIfExists(file);
					}
					catch (IOException e)
					{
						// still open somewhere: left behind
					}
					return FileVisitResult.CONTINUE;
				}

				@Override
				public FileVisitResult visitFileFailed(Path file, IOException exc)
				{
					return FileVisitResult.CONTINUE;
				}

				@Override
				public FileVisitResult postVisitDirectory(Path dir, IOException exc)
				{
					try
					{
						Files.deleteIfExists(dir);
					}
					catch (IOException e)
					{
						// not empty: something in it is still open
					}
					return FileVisitResult.CONTINUE;
				}
			});
		}
		catch (IOException e)
		{
			// best effort
		}
	}
}
