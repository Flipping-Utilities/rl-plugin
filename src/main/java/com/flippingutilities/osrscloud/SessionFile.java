package com.flippingutilities.osrscloud;

import com.flippingutilities.v2.storage.AtomicFiles;
import com.google.gson.Gson;
import java.io.BufferedReader;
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

	public SessionFile(Gson gson, Filepath dir)
	{
		this.gson = gson;
		this.dir = dir;
	}

	@Override
	public SiteSession load()
	{
		try
		{
			Filepath file = dir.joinSegment(NAME);
			if (!file.exists())
			{
				return null;
			}
			try (BufferedReader reader = file.openBufferedReader())
			{
				return gson.fromJson(reader, SiteSession.class);
			}
		}
		catch (Exception e)
		{
			log.warn("couldn't read the osrs.cloud session", e);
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
		}
		catch (Exception e)
		{
			log.warn("couldn't save the osrs.cloud session", e);
		}
	}
}
