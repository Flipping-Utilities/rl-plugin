package com.flippingutilities.v2.storage.v1;

import com.flippingutilities.v2.storage.AccountState;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import net.runelite.client.util.Filepath;

/**
 * Orders in a 1.x file that aren't the account's: another account of the profile had them when this one took the file over ({@link
 * #IDS}), or the account gave them back, and a 1.x client had saved the file on since ({@link AccountState#GAVE_BACK}). An import, a
 * rebuild and a review read the file without them.
 */
public final class LeftOutTrades
{
	/** In a claim: the ids. */
	public static final String IDS = "leftOut";
	/** In a file given back: the orders of it that stayed with the account, by the id the file has. */
	public static final String KEPT = "kept";
	/** Of those, the ones that have the site's ids here ({@link V1Sync#takenIds}): the file's -> the site's. Another PC can give them back later. */
	public static final String UNDER = "under";
	/** The file waits for its name, or for the copy that stood in for it to go ({@code runtime.GivenBack}). */
	public static final String OPEN = "open";
	/** The name the claim gave the file: the account's. */
	public static final String NAMED = "named";
	/** The name it has since it was given back. */
	public static final String AS = "as";

	private LeftOutTrades()
	{
	}

	/** Reads the files given back, so only when there is something to import or to read. */
	public static Set<String> of(AccountState state, Filepath gameRoot) throws IOException
	{
		JsonObject claim = state.claim();
		return of(state, gameRoot, claim == null ? null : claim.get("file").getAsString());
	}

	/** @param has the file the account took over, or takes over now; null: none */
	public static Set<String> of(AccountState state, Filepath gameRoot, String has) throws IOException
	{
		Set<String> out = new HashSet<>();
		JsonObject claim = state.claim();
		if (claim != null && claim.has(IDS))
		{
			out.addAll(ids(claim.getAsJsonArray(IDS)));
		}
		for (JsonElement e : state.gaveBack())
		{
			JsonObject g = e.getAsJsonObject();
			if (g.get("file").getAsString().equals(has))
			{
				continue; // it has the file again
			}
			V1Source file = V1Archive.originalSource(gameRoot, g.get("file").getAsString(), g.get("original").getAsString());
			if (!file.getFile().exists())
			{
				continue; // somebody removed the copy
			}
			Set<String> back = new HashSet<>(file.orders().keySet());
			back.removeAll(ids(g.getAsJsonArray(KEPT)));
			out.addAll(back);
		}
		return out;
	}

	/** The names of files given back that aren't in their place yet: nobody else gets them before. */
	static Set<String> heldNames(AccountState state)
	{
		Set<String> out = new HashSet<>();
		for (JsonElement e : state.gaveBack())
		{
			JsonObject g = e.getAsJsonObject();
			for (String name : g.has(OPEN) ? new String[]{"file", NAMED, AS} : new String[0])
			{
				if (g.has(name))
				{
					out.add(g.get(name).getAsString());
				}
			}
		}
		return out;
	}

	public static Set<String> ids(JsonArray a)
	{
		Set<String> out = new HashSet<>();
		a.forEach(e -> out.add(e.getAsString()));
		return out;
	}

	public static JsonArray json(Iterable<String> ids)
	{
		JsonArray out = new JsonArray();
		ids.forEach(out::add);
		return out;
	}
}
