package com.flippingutilities.osrscloud;

import com.flippingutilities.v2.storage.AtomicFiles;
import com.google.gson.Gson;
import com.google.gson.JsonSyntaxException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * Where the osrs.cloud session lives: {@code osrscloud.special.json} in the plugin's root folder, shared by the regular
 * and hardcore histories. The {@code .special.json} suffix keeps 1.x from taking it for an account file.
 */
@Slf4j
public final class SessionFile implements SiteAuth.SessionStore
{
	public static final String NAME = SiteSession.FILE_NAME + ".json";

	private final Gson gson;
	private final Filepath dir;
	/** Size and time of the file as this client last read or wrote it. */
	private volatile String seen;
	private boolean unread;

	public SessionFile(Gson gson, Filepath dir)
	{
		this.gson = gson;
		this.dir = dir;
	}

	@Override
	public synchronized SiteSession load()
	{
		try
		{
			Filepath file = dir.joinSegment(NAME);
			if (!file.exists())
			{
				return null;
			}
			// taken before the read: a write in between is seen as a change once more
			String read = stamp(file);
			// apart from the parsing: Gson makes a syntax error of a file that is held as well
			String json = new String(AtomicFiles.read(file), StandardCharsets.UTF_8);
			SiteSession session = null;
			try
			{
				session = gson.fromJson(json, SiteSession.class);
			}
			catch (JsonSyntaxException damaged)
			{
				log.warn("the osrs.cloud session is damaged ({})", damaged.getClass().getSimpleName());
			}
			// only now: a file another program holds for a moment is read at the next look
			seen = read;
			unread = false;
			return session;
		}
		catch (Exception e)
		{
			if (!unread)
			{
				log.warn("couldn't read the osrs.cloud session; tried again", e);
			}
			unread = true;
			return null;
		}
	}

	@Override
	public void save(SiteSession session)
	{
		try
		{
			dir.createDirectories();
			AtomicFiles.writeString(dir, NAME, gson.toJson(session));
			seen = stamp(dir.joinSegment(NAME));
		}
		catch (Exception e)
		{
			log.warn("couldn't save the osrs.cloud session", e);
		}
	}

	@Override
	public boolean changedElsewhere()
	{
		try
		{
			Filepath file = dir.joinSegment(NAME);
			return file.exists() && !stamp(file).equals(seen);
		}
		catch (IOException e)
		{
			log.debug("couldn't look at the osrs.cloud session", e);
			return false;
		}
	}

	private static String stamp(Filepath file) throws IOException
	{
		return file.size() + " " + file.getLastModifiedTime().toMillis();
	}
}
