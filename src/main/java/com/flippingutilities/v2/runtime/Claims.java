package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.storage.AccountState;
import com.flippingutilities.v2.storage.AtomicFiles;
import com.flippingutilities.v2.storage.ProfileStore;
import com.flippingutilities.v2.storage.v1.V1Files;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * 1.x files nobody logged in to under their name (the account was renamed since), and which account took one over ({@link
 * V2Runtime#claim}, {@link V2Runtime#unclaim}; docs/v2/w3-migration.md, "A file under an old name").
 */
@Slf4j
public final class Claims
{
	/** {@code migration} key of an account that took a file over: {@code {file, at, was?, copy?, picked?, shownAt?}}. */
	static final String CLAIM = AccountState.CLAIM;
	/** The folder a claim replaced: {@code <hash>.before-claim-<ms>}. */
	static final String BEFORE = ".before-claim-";
	/** What an undone claim had, until the old folder is in its place. */
	static final String UNDONE = ".unclaimed-";
	/** In that folder while it isn't: the claim ({@link #CLAIM}), and how the file was kept ({@code linked, compressed}). */
	static final String UNDOING = "being-unclaimed.json";
	/** {@code {"<file>": ["<hash>", ...]}}: accounts a file was taken from again. */
	private static final String NOT_OF = "not-of.json";

	/** A 1.x file that waits for its account. */
	@Value
	public static class Claimable
	{
		String file;
		/** The name 1.x saved it under. */
		String displayName;
		/** Offers in it, null while it isn't read yet. */
		Integer orders;
		/** Year of its first offer (UTC), null while that isn't known or there is none. */
		Integer firstYear;
		/** The all-time profit 1.x showed, null while it isn't read yet. */
		Long allTimeProfit;
		/** Accounts it was given to and taken from again: never offered to those without asking. */
		Set<String> notOf;
	}

	/** The history an account took over, and whether its player knows ({@link V2Runtime#takenOver}). */
	@Value
	public static class Taken
	{
		String file;
		/** The name 1.x saved it under. */
		String oldName;
		/** The player picked it (false: 2.0 matched it by itself). */
		boolean picked;
		/** When the player first had the old name on the screen, 0: not yet. */
		long shownAt;
		/** The player pressed "Got it" since. */
		boolean confirmed;

		/** The player knows whose history it is: picked, or confirmed. */
		public boolean isSettled()
		{
			return picked || confirmed;
		}
	}

	/** Keys in {@link #CLAIM}, gone with it when the claim is undone. */
	static final String PICKED = "picked";
	static final String SHOWN_AT = "shownAt";

	static Taken taken(AccountState state, boolean confirmed)
	{
		JsonObject c = claim(state);
		if (c == null)
		{
			return null;
		}
		String file = c.get("file").getAsString();
		return new Taken(file, nameOf(file), c.has(PICKED), c.has(SHOWN_AT) ? c.get(SHOWN_AT).getAsLong() : 0, confirmed);
	}

	static String nameOf(String file)
	{
		return V1Files.withoutEarlier(file.replaceFirst("\\.json$", ""));
	}

	private Claims()
	{
	}

	/** Of the 1.x files known here, those that say nothing about whose they are and that no login has taken. */
	static List<Claimable> of(ProfileStore profile, Collection<MigrationStatus> statuses)
	{
		JsonObject notOf = null;
		List<Claimable> out = new ArrayList<>();
		for (MigrationStatus s : statuses)
		{
			if (!waits(s))
			{
				continue;
			}
			notOf = notOf == null ? read(profile) : notOf;
			MigrationStatus.Found f = s.getFound();
			out.add(new Claimable(s.getV1File(), s.getDisplayName(), f == null ? null : (Integer) f.getOffers(),
				f == null || f.getSince() <= 0 ? null : (Integer) Instant.ofEpochMilli(f.getSince()).atOffset(ZoneOffset.UTC).getYear(),
				f == null ? null : (Long) f.getV1AllTime(), notOf(notOf, s.getV1File())));
		}
		return Collections.unmodifiableList(out);
	}

	/** The file waits for its account's login. (One of a name that has a new holder is a linked account's: never here.) */
	static boolean waits(MigrationStatus s)
	{
		return s.getV1File() != null && s.getAccountHash() == null
			&& (s.getState() == MigrationStatus.State.WAITING || s.getState() == MigrationStatus.State.QUEUED);
	}

	/** What an account took over, or null. */
	static JsonObject claim(AccountState state)
	{
		JsonElement e = state.section("migration").get(CLAIM);
		return e != null && e.isJsonObject() ? e.getAsJsonObject() : null;
	}

	private static Set<String> notOf(JsonObject all, String file)
	{
		Set<String> out = new LinkedHashSet<>();
		if (all.has(file) && all.get(file).isJsonArray())
		{
			all.getAsJsonArray(file).forEach(e -> out.add(e.getAsString()));
		}
		return Collections.unmodifiableSet(out);
	}

	static void remember(ProfileStore profile, String file, String hash, boolean notOf)
	{
		JsonObject all = read(profile);
		Set<String> of = new LinkedHashSet<>(notOf(all, file));
		if (!(notOf ? of.add(hash) : of.remove(hash)))
		{
			return;
		}
		JsonArray a = new JsonArray();
		of.forEach(h -> a.add(new JsonPrimitive(h)));
		all.add(file, a);
		try
		{
			AtomicFiles.write(profile.accountsDir(), NOT_OF, all.toString().getBytes(StandardCharsets.UTF_8));
		}
		catch (IOException e)
		{
			log.warn("couldn't write {}", NOT_OF, e);
		}
	}

	@SuppressWarnings("deprecation")
	static JsonObject parse(Filepath f) throws IOException
	{
		return new JsonParser().parse(new String(AtomicFiles.read(f), StandardCharsets.UTF_8)).getAsJsonObject();
	}

	private static JsonObject read(ProfileStore profile)
	{
		Filepath f = profile.accountsDir().joinSegment(NOT_OF);
		try
		{
			return f.exists() ? parse(f) : new JsonObject();
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("{} is unreadable", NOT_OF, e);
			return new JsonObject();
		}
	}
}
