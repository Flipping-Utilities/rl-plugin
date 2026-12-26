package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.storage.AccountState;
import com.flippingutilities.v2.storage.v1.LeftOutTrades;
import com.flippingutilities.v2.storage.v1.V1Archive;
import com.flippingutilities.v2.storage.v1.V1BackupFile;
import com.flippingutilities.v2.storage.v1.V1Files;
import com.flippingutilities.v2.storage.v1.V1Source;
import com.flippingutilities.v2.storage.v1.V1Sync;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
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
		/** Of its last one. */
		Integer lastYear;
		/** The all-time profit 1.x showed, null while it isn't read yet. */
		Long allTimeProfit;
		/** Another client reads the files and writes the accounts: here nothing more is known of it. */
		boolean elsewhere;
		/** The file is damaged: 1.x's backup of it, which has to take its place before it can be claimed. Else null. */
		String backup;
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
		/** Of those it keeps, the file's that another PC had sent before: they leave when that one gives the file back. */
		int sentBefore;
	}

	/** The history an account took over ({@link V2Runtime#takenOver}). */
	@Value
	public static class Taken
	{
		String file;
		/** The name 1.x saved it under. */
		String oldName;
	}

	/** Null: the account took none over. */
	static Taken taken(AccountState state)
	{
		JsonObject c = state.claim();
		String file = c == null ? null : c.get("file").getAsString();
		return file == null ? null : new Taken(file, V1Files.withoutEarlier(file.replaceFirst("\\.json$", "")));
	}

	/** In {@link #claim}: the copy of the file the account had already. */
	static final String OWN = "own";
	/** In {@link #claim}: the account had a file of its own, but nothing readable says any more what 1.x made of it. */
	static final String WITHOUT_OWN = "withoutOwn";
	/** In {@link #claim}: the all-time profit of the file it took over alone, calculated the 2.0 way. Once it was needed. */
	static final String RECALCULATED = "recalculated";

	/**
	 * Where a review or a rebuild reads the account's 1.x history: {@link V1Archive#fullSource}, and with it the file the account had
	 * already when it took that one over. 1.x's results from before the upgrade are those of both.
	 *
	 * @param claim   what the account has of that ({@link #claim}), or null
	 * @param leftOut orders of either that aren't the account's ({@link LeftOutTrades#of})
	 */
	static V1Source history(Filepath gameRoot, String hash, String file, Map<String, String> orderIds, JsonObject claim, Set<String> leftOut)
		throws IOException
	{
		V1Source s = V1Archive.fullSource(gameRoot, hash, file).withOrderIds(orderIds).without(leftOut);
		return claim == null || !claim.has(OWN) ? s
			: s.withOwn(new V1Source(file, V1Archive.ownCopy(gameRoot, claim.get(OWN).getAsString())).withOrderIds(orderIds).without(leftOut));
	}

	/** The ids {@link #history}'s orders have in those files, and the ones they have here. */
	static Set<String> orders(Filepath gameRoot, String hash, String file, Map<String, String> orderIds, JsonObject claim) throws IOException
	{
		Set<String> in = new HashSet<>(V1Archive.fullSource(gameRoot, hash, file).orders().keySet());
		if (claim.has(OWN))
		{
			in.addAll(new V1Source(file, V1Archive.ownCopy(gameRoot, claim.get(OWN).getAsString())).orders().keySet());
		}
		Set<String> out = new HashSet<>(in);
		in.forEach(id -> out.add(orderIds.getOrDefault(id, id)));
		return out;
	}

	/** The same claim, with another copy of the account's own file. Null: there is none ({@link #WITHOUT_OWN}). */
	static JsonObject withOwn(JsonObject claim, String copy)
	{
		JsonObject c = claim.deepCopy();
		c.remove(OWN);
		c.remove(WITHOUT_OWN);
		if (copy == null)
		{
			c.addProperty(WITHOUT_OWN, true);
		}
		else
		{
			c.addProperty(OWN, copy);
		}
		return c;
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
				f == null ? null : year(f.getSince()), f == null ? null : year(f.getUntil()),
				f == null ? null : (Long) f.getV1AllTime(), s.isElsewhere(),
				s.getBackupAt() > 0 ? V1BackupFile.nameOf(s.getV1File()) : null,
				notOf.getOrDefault(s.getV1File(), Collections.emptySet())));
		}
		return Collections.unmodifiableList(out);
	}

	private static Integer year(long at)
	{
		return at <= 0 ? null : (Integer) Instant.ofEpochMilli(at).atOffset(ZoneOffset.UTC).getYear();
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
	 * @param own      the account had a 1.x file of its own: a compressed copy of that ({@code V1Archive.own}), or null
	 * @param leftOut  its orders that another account has ({@link LeftOutTrades})
	 */
	static JsonObject claim(Filepath file, long now, String original, Filepath before, boolean copy, String own, Set<String> leftOut)
		throws IOException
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
			c.addProperty(V1Sync.CLAIMED_COPY, true);
		}
		if (own != null)
		{
			c.addProperty(OWN, own);
		}
		if (!leftOut.isEmpty())
		{
			c.add(LeftOutTrades.IDS, LeftOutTrades.json(leftOut));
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
