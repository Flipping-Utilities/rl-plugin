package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.storage.v1.LeftOut;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.Value;
import net.runelite.client.util.Filepath;

/**
 * 1.x files nobody logged in to under their name (the account was renamed since), and which account took one over ({@link
 * V2Runtime#claim}; docs/v2/w3-migration.md, "A file under an old name").
 */
public final class Claims
{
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
		/** The accounts (hashes) that took it over and gave it back: it isn't theirs. */
		Set<String> notOf;
	}

	/** What an account loses when it gives back what it took over ({@link V2Runtime#unclaimPreview}). */
	@Value
	public static class Back
	{
		/** The name 1.x saved it under. */
		String displayName;
		/** Trades that leave the account. */
		int trades;
		/** Trades it keeps. */
		int staying;
		/** The player's own choices about trades that leave: they are lost with it. */
		int choices;
	}

	private Claims()
	{
	}

	/** Of the 1.x files known here, those that say nothing about whose they are and that no login has taken. */
	static List<Claimable> of(Collection<MigrationStatus> statuses, Map<String, Set<String>> notOf)
	{
		List<Claimable> out = new ArrayList<>();
		for (MigrationStatus s : statuses)
		{
			if (!waits(s))
			{
				continue;
			}
			MigrationStatus.Found f = s.getFound();
			out.add(new Claimable(s.getV1File(), s.getDisplayName(), f == null ? null : (Integer) f.getOffers(),
				f == null || f.getSince() <= 0 ? null : (Integer) Instant.ofEpochMilli(f.getSince()).atOffset(ZoneOffset.UTC).getYear(),
				f == null ? null : (Long) f.getV1AllTime(), notOf.getOrDefault(s.getV1File(), Collections.emptySet())));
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

	/**
	 * What an account keeps of a claim ({@code AccountState.claim}), and with it everything it takes to undo it: the file and its
	 * bytes, when, the account's folder from before.
	 *
	 * @param original the compressed copy of the file as it was ({@code V1Archive.original})
	 * @param before   the folder, or null: the account had nothing here
	 * @param copy     the file stays under its name, and a compressed copy of it is the account's ({@code V1Archive.standFor})
	 * @param leftOut  its orders that another account has ({@link LeftOut})
	 */
	static JsonObject claim(Filepath file, long now, String original, Filepath before, boolean copy, Set<String> leftOut) throws IOException
	{
		JsonObject c = new JsonObject();
		c.addProperty("file", file.getFileName());
		c.addProperty("at", now);
		c.addProperty("original", original);
		if (before != null)
		{
			c.addProperty("was", before.getFileName());
		}
		if (copy)
		{
			c.addProperty("copy", true);
		}
		if (!leftOut.isEmpty())
		{
			c.add(LeftOut.IDS, LeftOut.json(leftOut));
		}
		read(c, file);
		return c;
	}

	/** The account has all that is in the file now: under its old name it is offered to nobody ({@code V1Files.Candidate}). */
	static void read(JsonObject claim, Filepath file) throws IOException
	{
		claim.addProperty("size", file.size());
		claim.addProperty("mtime", file.getLastModifiedTime().toMillis());
	}
}
