package com.flippingutilities.v2.storage.v1;

import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.flippingutilities.v2.storage.Dirs;
import java.io.IOException;
import java.io.Reader;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import net.runelite.client.util.Filepath;
import lombok.extern.slf4j.Slf4j;

/**
 * The items 1.x marked as favourites (a star, and the code the GE search lists them under), read from the 1.x account
 * files of a game folder without loading them: each file is streamed and every item's trade history skipped. Used
 * once, to seed the 2.0 stars ({@code SidebarViewState.starred}).
 * <p>
 * Off the EDT and the client thread (it reads every account file).
 */
@Slf4j
public final class V1Favourites
{
	/** The code 1.x gives a favourite when none was set. */
	public static final String DEFAULT_CODE = "1";

	private V1Favourites()
	{
	}

	/**
	 * Item id -> GE search code of every favourite in the account files of {@code gameRoot} (any account), or null when
	 * the folder couldn't be listed (try again later). A file that can't be read is skipped.
	 */
	public static Map<Integer, String> read(Filepath gameRoot)
	{
		Map<Integer, String> out = new LinkedHashMap<>();
		List<Filepath> files;
		try (Stream<Filepath> s = Dirs.listing(gameRoot))
		{
			files = s.collect(Collectors.toList());
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("couldn't list the 1.x files for favourites", e);
			return null;
		}
		for (Filepath f : files)
		{
			String name = f.getFileName().toString();
			if (!V1Files.isAccountFile(f, name))
			{
				continue;
			}
			try (Reader r = f.openBufferedReader())
			{
				read(r, out);
			}
			catch (IOException | RuntimeException e)
			{
				// a file that doesn't parse never will (a parse error is an IOException too): its favourites are skipped
				log.warn("couldn't read the favourites of {}", name, e);
			}
		}
		return out;
	}

	/** Adds the favourites of one 1.x account file ({@code {"trades": [{"id", "favorite", "favoriteCode", ...}]}}). */
	public static void read(Reader json, Map<Integer, String> out) throws IOException
	{
		JsonReader in = new JsonReader(json);
		in.setLenient(true);
		if (in.peek() != JsonToken.BEGIN_OBJECT)
		{
			return;
		}
		in.beginObject();
		while (in.hasNext())
		{
			if (!"trades".equals(in.nextName()) || in.peek() != JsonToken.BEGIN_ARRAY)
			{
				in.skipValue();
				continue;
			}
			in.beginArray();
			while (in.hasNext())
			{
				if (in.peek() != JsonToken.BEGIN_OBJECT)
				{
					in.skipValue();
					continue;
				}
				item(in, out);
			}
			in.endArray();
		}
		in.endObject();
	}

	private static void item(JsonReader in, Map<Integer, String> out) throws IOException
	{
		int id = -1;
		boolean favourite = false;
		String code = null;
		in.beginObject();
		while (in.hasNext())
		{
			String name = in.nextName();
			JsonToken t = in.peek();
			if ("id".equals(name) && t == JsonToken.NUMBER)
			{
				id = in.nextInt();
			}
			else if ("favorite".equals(name) && t == JsonToken.BOOLEAN)
			{
				favourite = in.nextBoolean();
			}
			else if ("favoriteCode".equals(name) && t == JsonToken.STRING)
			{
				code = in.nextString();
			}
			else
			{
				in.skipValue();
			}
		}
		in.endObject();
		if (favourite && id > 0)
		{
			String c = code == null || code.isEmpty() ? DEFAULT_CODE : code;
			// the same item starred on two accounts under different codes: the first code read wins
			out.putIfAbsent(id, c);
		}
	}
}
