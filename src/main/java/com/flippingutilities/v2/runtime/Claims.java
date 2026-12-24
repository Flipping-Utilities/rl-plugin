package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.storage.AccountState;
import com.flippingutilities.v2.storage.AccountStore;
import com.flippingutilities.v2.storage.AtomicFiles;
import com.flippingutilities.v2.storage.ProfileStore;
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
	/** {@code migration} key of an account that took a file over: {@code {file, at, was?, copy?}}. */
	static final String CLAIM = AccountState.CLAIM;
	/** The folder a claim replaced: {@code <hash>.before-claim-<ms>}. */
	static final String BEFORE = ".before-claim-";
	/** What an undone claim had, until the old folder is in its place. */
	static final String UNDONE = ".unclaimed-";
	/** In that folder while it isn't: the claim ({@link #CLAIM}), and how the file was kept ({@code linked, compressed}). */
	static final String UNDOING = "being-unclaimed.json";
	/** In the claim: osrs.cloud may have something of the file ({@link #isThere}). */
	static final String THERE = "there";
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
			&& (s.getState() == MigrationStatus.State.WAITING || s.getState() == MigrationStatus.State.QUEUED
			|| s.getState() == MigrationStatus.State.RUNNING); // it is being read
	}

	/** What an account took over, or null. */
	static JsonObject claim(AccountState state)
	{
		JsonElement e = state.section("migration").get(CLAIM);
		return e != null && e.isJsonObject() ? e.getAsJsonObject() : null;
	}

	/**
	 * Whether osrs.cloud may have something of the file: this PC put some of it in a push (whatever became of that), or a pull brought
	 * a history from 1.x. Kept with the claim, so a rebuild or a restore doesn't forget it.
	 */
	static boolean isThere(JsonObject claim)
	{
		return claim.has(THERE);
	}

	/** Before anything of the file leaves this PC, or once it came from there. Ledger thread. */
	static void there(AccountStore store) throws IOException
	{
		JsonObject c = claim(store.state());
		if (c != null && !isThere(c))
		{
			c.addProperty(THERE, true);
			store.saveState();
		}
	}

	static String onTheSite(JsonObject claim)
	{
		return "The history of " + claim.get("file").getAsString().replaceFirst("\\.json$", "")
			+ " is on osrs.cloud already, and can't be moved to another account yet";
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
