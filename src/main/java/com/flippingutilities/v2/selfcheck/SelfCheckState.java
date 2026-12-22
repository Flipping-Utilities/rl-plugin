package com.flippingutilities.v2.selfcheck;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import net.runelite.client.util.Filepath;

/**
 * The self-check's local state in {@code .runelite/flipping/selfcheck.special.json}: the anonymous install id, when
 * the last report went out, and the storage totals it reported. A file rather than a config key, because RuneLite syncs
 * config between computers for RuneLite account users and the id must stay per install.
 *
 * <p>The name ends in {@code .special.json} because 1.x lists every other {@code *.json} in this folder as an account.
 * Builds before that wrote {@code selfcheck.json}, which showed up as a phantom "selfcheck" account; {@link #load}
 * moves it to the new name once, and only when its content is really this file's (a player can be called selfcheck).
 *
 * <p>The install id is a random UUID made on first use. It is never derived from the account hash or a name.
 */
public final class SelfCheckState
{
	public static final String FILE = "selfcheck.special.json";
	/** The name older builds used; 1.x reads it as an account. */
	static final String LEGACY_FILE = "selfcheck.json";
	/** Every key this file has ever held: a legacy file with any other key isn't ours. */
	private static final Set<String> KEYS = new HashSet<>(Arrays.asList("installId", "lastSentAt",
		"lastCorruptionSentAt", "corruptLines", "repairedTails", "failedLoads"));
	/** A self-check file is a few hundred bytes; anything much bigger is an account file. */
	private static final long LEGACY_MAX_BYTES = 64 << 10;
	private static final Pattern UUID_RE = Pattern.compile(
		"^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$");

	private final Filepath dir;
	private final Filepath file;
	private String installId;
	private long lastSentAt;
	private long lastCorruptionSentAt;
	private StorageCounters.Snapshot reportedStorage = new StorageCounters.Snapshot(0, 0, 0, 0);

	private SelfCheckState(Filepath dir)
	{
		this.dir = dir;
		this.file = dir.joinSegment(FILE);
	}

	/** Loads the state from {@code dir}, creating an install id (not yet saved) if there is none. */
	public static SelfCheckState load(Filepath dir)
	{
		SelfCheckState s = new SelfCheckState(dir);
		moveLegacy(dir, s.file);
		try
		{
			if (s.file.isFile())
			{
				JsonElement e;
				try (InputStream in = s.file.openInputStream(); Reader r = new InputStreamReader(in, StandardCharsets.UTF_8))
				{
					e = new JsonParser().parse(r);
				}
				if (e.isJsonObject())
				{
					JsonObject o = e.getAsJsonObject();
					s.installId = string(o, "installId");
					s.lastSentAt = number(o, "lastSentAt");
					s.lastCorruptionSentAt = number(o, "lastCorruptionSentAt");
					s.reportedStorage = new StorageCounters.Snapshot(number(o, "corruptLines"), number(o, "repairedTails"),
						number(o, "failedLoads"), 0);
				}
			}
		}
		catch (IOException | RuntimeException e)
		{
			// unreadable: start over with a new id (nothing in it is worth more than that)
		}
		if (!validInstallId(s.installId))
		{
			s.installId = UUID.randomUUID().toString();
		}
		return s;
	}

	/**
	 * Moves an older build's {@code selfcheck.json} to {@link #FILE} once (or deletes it when the new file already
	 * exists, as an older build run again recreates it). A file that isn't a self-check state is left alone.
	 */
	private static void moveLegacy(Filepath dir, Filepath file)
	{
		Filepath legacy = dir.joinSegment(LEGACY_FILE);
		try
		{
			if (!legacy.isFile() || legacy.size() > LEGACY_MAX_BYTES)
			{
				return;
			}
			JsonElement e;
			try (InputStream in = legacy.openInputStream(); Reader r = new InputStreamReader(in, StandardCharsets.UTF_8))
			{
				e = new JsonParser().parse(r);
			}
			if (!isSelfCheckState(e))
			{
				return;
			}
			if (file.exists())
			{
				legacy.delete();
			}
			else
			{
				legacy.moveTo(file);
			}
		}
		catch (IOException | RuntimeException e)
		{
			// left in place: the next start tries again, and a new id costs nothing
		}
	}

	/** A JSON object with a valid install id and only this file's keys. */
	static boolean isSelfCheckState(JsonElement e)
	{
		if (e == null || !e.isJsonObject())
		{
			return false;
		}
		JsonObject o = e.getAsJsonObject();
		for (String k : o.keySet())
		{
			if (!KEYS.contains(k))
			{
				return false;
			}
		}
		return validInstallId(string(o, "installId"));
	}

	public static boolean validInstallId(String id)
	{
		return id != null && UUID_RE.matcher(id).matches();
	}

	public synchronized void save() throws IOException
	{
		JsonObject o = new JsonObject();
		o.addProperty("installId", installId);
		o.addProperty("lastSentAt", lastSentAt);
		o.addProperty("lastCorruptionSentAt", lastCorruptionSentAt);
		o.addProperty("corruptLines", reportedStorage.corruptLines);
		o.addProperty("repairedTails", reportedStorage.repairedTails);
		o.addProperty("failedLoads", reportedStorage.failedLoads);
		dir.createDirectories();
		Filepath tmp = dir.joinSegment(FILE + ".tmp");
		tmp.write(o.toString().getBytes(StandardCharsets.UTF_8));
		tmp.moveTo(file, StandardCopyOption.REPLACE_EXISTING);
	}

	public synchronized String installId()
	{
		return installId;
	}

	public synchronized long lastSentAt()
	{
		return lastSentAt;
	}

	public synchronized long lastCorruptionSentAt()
	{
		return lastCorruptionSentAt;
	}

	public synchronized StorageCounters.Snapshot reportedStorage()
	{
		return reportedStorage;
	}

	synchronized void markSent(long at, boolean corruption, StorageCounters.Snapshot storage)
	{
		lastSentAt = at;
		if (corruption)
		{
			lastCorruptionSentAt = at;
		}
		reportedStorage = storage;
	}

	private static String string(JsonObject o, String k)
	{
		return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : null;
	}

	private static long number(JsonObject o, String k)
	{
		try
		{
			return o.has(k) && o.get(k).isJsonPrimitive() ? Math.max(0, o.get(k).getAsLong()) : 0;
		}
		catch (NumberFormatException e)
		{
			return 0;
		}
	}
}
