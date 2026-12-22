package com.flippingutilities.v2.storage;

import com.google.gson.Gson;
import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * The plugin's own small files in a game folder (the plugin directory, or its hardcore folder): settings, sessions,
 * caches. 1.x lists every {@code *.json} there as an account except {@code accountwide.json}, {@code *.backup.json}
 * and {@code *.special.json}, so every file the plugin adds there must end in {@code .special.json} (or not in
 * {@code .json} at all). Moved here from 1.x's {@code TradePersister} (special-file helpers) so 2.0 code doesn't need
 * the 1.x persister.
 */
@Slf4j
public final class SpecialFiles
{
	/** Suffix of a plugin file in a game folder that 1.x must not load as an account. */
	public static final String SUFFIX = ".special.json";
	/** The profile options file (offer setup, custom recipes, 1.x UI settings); see {@code v2.settings.ProfileOptions}. */
	public static final String ACCOUNT_WIDE = "accountwide.json";

	private SpecialFiles()
	{
	}

	/** {@code <name>.special.json}; {@code name} may already end in {@code .special}. */
	public static String fileName(String name)
	{
		if (name.endsWith(SUFFIX))
		{
			return name;
		}
		return (name.endsWith(".special") ? name : name + ".special") + ".json";
	}

	/**
	 * Whether 1.x treats {@code fileName} as an account file ({@code <rsn>.json}). Same rule as 1.x's
	 * {@code TradePersister.loadAllAccounts} and the directory watcher.
	 */
	public static boolean looksLikeAccount(String fileName)
	{
		return fileName.endsWith(".json") && !fileName.equals(ACCOUNT_WIDE) && !fileName.endsWith(".backup.json")
			&& !fileName.endsWith(SUFFIX);
	}

	/**
	 * Reads a special file of {@code dir} ({@link #fileName}); null when it doesn't exist or can't be read (logged).
	 * Off the EDT and the client thread.
	 */
	public static <T> T read(Filepath dir, String name, Class<T> type, Gson gson)
	{
		try
		{
			Filepath file = dir.joinSegment(fileName(name));
			if (!file.exists())
			{
				return null;
			}
			try (BufferedReader reader = file.openBufferedReader())
			{
				return gson.fromJson(reader, type);
			}
		}
		catch (Exception e)
		{
			log.warn("couldn't read {}", fileName(name), e);
			return null;
		}
	}

	/** Writes a special file of {@code dir} atomically (temporary file, fsync, replace). */
	public static void write(Filepath dir, String name, Object value, Gson gson) throws IOException
	{
		AtomicFiles.write(dir, fileName(name), gson.toJson(value).getBytes(StandardCharsets.UTF_8));
	}

	public static void delete(Filepath dir, String name) throws IOException
	{
		dir.joinSegment(fileName(name)).deleteIfExists();
	}
}
