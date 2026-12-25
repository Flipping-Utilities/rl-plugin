package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.storage.AccountState;
import com.flippingutilities.v2.storage.AccountStore;
import com.flippingutilities.v2.storage.AtomicFiles;
import com.flippingutilities.v2.storage.Dirs;
import com.flippingutilities.v2.storage.ProfileStore;
import com.flippingutilities.v2.storage.v1.V1Archive;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * The accounts "Delete" moved to {@code accounts/.deleted} ({@link V2Runtime#deleteAccount}): {@code <hash>-<ms>} folders,
 * with the 1.x file and its compressed copies inside when they went along, and {@code <name>-<ms>.json.deleted} 1.x files of
 * accounts deleted before their upgrade. Nothing here deletes or overwrites: what can't go back stays where it is.
 */
@Slf4j
public final class DeletedAccounts
{
	static final String V1_SUFFIX = ".json.deleted";
	/** Ends the name of one the player didn't delete: another account has its history too ({@link TwiceUpgraded}). */
	static final String TWICE = "-twice";
	private static final Pattern FOLDER = Pattern.compile("([A-Za-z0-9_]{1,64})-(\\d{10,})(" + TWICE + ")?");
	private static final Pattern V1_FILE = Pattern.compile("(.+)-(\\d{10,})" + Pattern.quote(V1_SUFFIX));

	/** A deleted account that can come back. */
	@Value
	public static class Deleted
	{
		/** Its name in {@code .deleted}. */
		String key;
		/** Null: it was deleted before its upgrade, only its 1.x file is kept. */
		String hash;
		String name;
		long at;
		/** The 1.x file it was made from, or that is all there is; null without one. */
		String v1File;
		/** The player didn't delete it: the account that has the same history. Else null. */
		String twiceOf;
	}

	private DeletedAccounts()
	{
	}

	private static Filepath dir(ProfileStore profile)
	{
		return profile.accountsDir().joinSegment(V2Runtime.DELETED_DIR);
	}

	/** Newest first. */
	static List<Deleted> list(ProfileStore profile) throws IOException
	{
		List<Deleted> out = new ArrayList<>();
		if (!dir(profile).exists())
		{
			return out;
		}
		for (Filepath f : listing(dir(profile)))
		{
			String key = f.getFileName();
			Matcher folder = FOLDER.matcher(key);
			Matcher v1 = V1_FILE.matcher(key);
			if (folder.matches() && f.isDirectory())
			{
				out.add(ofFolder(f, folder.group(1), Long.parseLong(folder.group(2))));
			}
			else if (v1.matches() && f.isFile())
			{
				out.add(new Deleted(key, null, v1.group(1), Long.parseLong(v1.group(2)), v1.group(1) + ".json", null));
			}
		}
		out.sort(Comparator.comparingLong(Deleted::getAt).reversed());
		return out;
	}

	/**
	 * Whether the player deleted an account that has no folder any more (and isn't being rebuilt). One that was set aside isn't: what is
	 * played as that account elsewhere can come here.
	 */
	static boolean isDeleted(ProfileStore profile, String hash) throws IOException
	{
		return isKept(profile, hash, false);
	}

	/** The same, or it was set aside. */
	static boolean isKept(ProfileStore profile, String hash) throws IOException
	{
		return isKept(profile, hash, true);
	}

	private static boolean isKept(ProfileStore profile, String hash, boolean alsoTwice) throws IOException
	{
		if (!dir(profile).exists())
		{
			return false;
		}
		// by the names alone: a pull asks this for every page
		for (Filepath f : listing(dir(profile)))
		{
			Matcher m = FOLDER.matcher(f.getFileName());
			if (m.matches() && m.group(1).equals(hash) && (alsoTwice || m.group(3) == null) && f.isDirectory())
			{
				return true;
			}
		}
		return false;
	}

	/** In a deleted account's folder: the folders that stood beside it then, one per line. */
	private static final String BESIDE = "beside-at-delete";

	/** Before the account goes: what rebuilds and restores left beside it is no history to put back in its place any more. */
	static void noteAside(ProfileStore profile, String hash, List<String> beside, boolean fsync) throws IOException
	{
		Filepath dir = profile.accountsDir().joinSegment(hash);
		if (dir.exists())
		{
			AtomicFiles.write(dir, BESIDE, String.join("\n", beside).getBytes(java.nio.charset.StandardCharsets.UTF_8), fsync);
		}
	}

	/**
	 * Whether a folder stood beside the account when it was deleted. (Told by the folder's name, not by when: clocks are set back.) Not
	 * once the account came back.
	 */
	static boolean wasDeletedWith(ProfileStore profile, String hash, String folder) throws IOException
	{
		for (Deleted d : list(profile))
		{
			Filepath f = dir(profile).joinSegment(d.getKey()).joinSegment(BESIDE);
			if (hash.equals(d.getHash()) && f.exists()
				&& java.util.Arrays.asList(new String(AtomicFiles.read(f), java.nio.charset.StandardCharsets.UTF_8).split("\n")).contains(folder))
			{
				return true;
			}
		}
		return false;
	}

	private static Deleted ofFolder(Filepath f, String hash, long at)
	{
		String name = null;
		String v1File = null;
		String twiceOf = null;
		try
		{
			AccountState s = AccountState.parse(AtomicFiles.read(f.joinSegment(AccountStore.STATE_FILE)));
			AccountRecord r = s.account();
			if (r != null && r.getNames() != null && !r.getNames().isEmpty())
			{
				name = r.getNames().get(r.getNames().size() - 1).getName();
			}
			JsonObject v1 = s.v1();
			v1File = v1 != null && v1.has("file") ? v1.get("file").getAsString() : null;
			JsonObject m = s.section("migration");
			twiceOf = f.getFileName().endsWith(TWICE) && m.has(TwiceUpgraded.MARK) ? m.getAsJsonObject(TwiceUpgraded.MARK).get("of").getAsString() : null;
		}
		catch (IOException | RuntimeException e)
		{
			log.debug("the state of the deleted account {} can't be read", f.getFileName(), e);
		}
		if (name == null)
		{
			name = v1File == null ? "Account " + hash : v1File.replaceFirst("\\.json$", "");
		}
		return new Deleted(f.getFileName(), hash, name, at, v1File, twiceOf);
	}

	/** Before the folder of an account that was set aside goes back: it isn't set aside again. */
	static void noteBack(ProfileStore profile, Deleted d) throws IOException
	{
		Filepath f = dir(profile).joinSegment(d.getKey());
		AccountState s = AccountState.parse(AtomicFiles.read(f.joinSegment(AccountStore.STATE_FILE)));
		s.section("migration").getAsJsonObject(TwiceUpgraded.MARK).addProperty(TwiceUpgraded.BACK, true);
		AtomicFiles.write(f, AccountStore.STATE_FILE, s.toBytes());
	}

	/** The folder of a deleted account is its account folder again. The caller made sure there is none. */
	static void folderBack(ProfileStore profile, Deleted d) throws IOException
	{
		Dirs.move(dir(profile).joinSegment(d.getKey()), profile.accountsDir().joinSegment(d.getHash()));
	}

	/** The 1.x file of an account that was deleted before its upgrade goes back; the upgrade then finds it. */
	static void v1Back(ProfileStore profile, Deleted d) throws IOException
	{
		Filepath to = profile.gameRoot().joinSegment(d.getV1File());
		if (to.exists())
		{
			throw new IllegalStateException(d.getName() + " has a 1.x file here again; the deleted one stays aside");
		}
		dir(profile).joinSegment(d.getKey()).moveTo(to);
	}

	/**
	 * What went along inside the folder of an account that is back (its 1.x file, its compressed copies) goes where it was.
	 * Safe to run again, and does nothing for any other account.
	 */
	static void finish(ProfileStore profile, String hash) throws IOException
	{
		Filepath from = profile.accountsDir().joinSegment(hash);
		V1Archive.moveAllBack(profile.gameRoot(), from);
		from.joinSegment(BESIDE).deleteIfExists();
		for (Filepath f : listing(from))
		{
			String name = f.getFileName();
			if (!name.endsWith(V1_SUFFIX))
			{
				continue;
			}
			Filepath to = profile.gameRoot().joinSegment(name.substring(0, name.length() - ".deleted".length()));
			if (to.exists())
			{
				// a 1.x client started a new one since: that one stays, this one is kept with the account
				log.info("account {}: {} exists again, the deleted one stays in the account's folder", hash, to.getFileName());
				continue;
			}
			f.moveTo(to);
		}
	}

	private static List<Filepath> listing(Filepath dir) throws IOException
	{
		try (Stream<Filepath> s = Dirs.listing(dir))
		{
			return s.collect(Collectors.toList());
		}
	}
}
