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
import java.util.UUID;
import java.util.regex.Pattern;
import net.runelite.client.util.Filepath;

/**
 * The self-check's local state in {@code .runelite/flipping/selfcheck.json}: the anonymous install id, when the last
 * report went out, and the storage totals it reported. A file rather than a config key, because RuneLite syncs config
 * between computers for RuneLite account users and the id must stay per install.
 *
 * <p>The install id is a random UUID made on first use. It is never derived from the account hash or a name.
 */
public final class SelfCheckState
{
	static final String FILE = "selfcheck.json";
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
