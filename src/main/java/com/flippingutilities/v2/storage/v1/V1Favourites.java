package com.flippingutilities.v2.storage.v1;

import com.flippingutilities.v2.storage.StarStore;
import com.flippingutilities.v2.storage.StarStore.Star;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The items 1.x marked as favourites (a star, and the code the GE search lists them under), read from a 1.x account
 * file without loading it: the file is streamed and every item's trade history skipped. Used once per account, to fill
 * its 2.0 stars ({@code StarStore}). Off the EDT and the client thread.
 */
public final class V1Favourites
{
	private V1Favourites()
	{
	}

	/** The favourites of one account file, by item id. */
	public static Map<Integer, Star> read(V1Source source) throws IOException
	{
		Map<Integer, Star> out = new LinkedHashMap<>();
		try (Reader r = new BufferedReader(new InputStreamReader(source.open(), StandardCharsets.UTF_8)))
		{
			read(r, out);
		}
		return out;
	}

	/** Adds the favourites of one 1.x account file ({@code {"trades": [{"id", "favorite", "favoriteCode", ...}]}}). */
	public static void read(Reader json, Map<Integer, Star> out) throws IOException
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

	private static void item(JsonReader in, Map<Integer, Star> out) throws IOException
	{
		int id = -1;
		boolean favourite = false;
		String code = null;
		String itemName = null;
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
			else if ("name".equals(name) && t == JsonToken.STRING)
			{
				itemName = in.nextString();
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
			out.putIfAbsent(id, new Star(itemName, code == null || code.isEmpty() ? StarStore.DEFAULT_CODE : code));
		}
	}
}
