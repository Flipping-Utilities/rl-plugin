package com.flippingutilities.v2.storage.v1;

import com.flippingutilities.db.TradePersister;
import com.flippingutilities.v2.storage.Dirs;
import com.flippingutilities.v2.storage.AccountStore;
import com.flippingutilities.v2.storage.ProfileStore;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * The v1 account files at a profile's game root ({@code <rsn>.json}, listed exactly as 1.x lists them) and which
 * account each one is linked to. Unlinked files can be attached to an account: converted when the account has no
 * journal yet, otherwise imported into it (nothing deleted). Attaching never modifies the v1 file itself. The runtime
 * attaches a file 1.x saved under another name (a rename while 2.0 wasn't running): at the writer's file scan when the
 * file records the account id, at the account's login otherwise ({@code V2Runtime.attachUnclaimed}).
 */
@Slf4j
public final class V1Files
{
	/** Tail read to find {@code accountId} (written near the end of the file by Gson's field order). */
	private static final int TAIL = 256 * 1024;
	private static final Pattern ACCOUNT_ID = Pattern.compile("\"accountId\"\\s*:\\s*\"(\\d{1,20})\"");

	private V1Files()
	{
	}

	/** One v1 file. */
	@Value
	public static class Candidate
	{
		String file;
		String displayName;
		long size;
		long modifiedAt;
		/**
		 * Account hash recorded in the file (written by plugin versions that knew it), else that of the one character RuneLite
		 * knows by the file's name ({@link #byName}), or null.
		 */
		String accountId;
		/** The file doesn't say whose it is, its name does. */
		boolean byName;
		/** Account that has this file: its account.json links it, or it took it in and has all that is in it. Null: none. */
		String linkedTo;
		/** Account that took in a file of this name which was saved again since, and doesn't say that it is another's. Or null. */
		String takenBy;

		public boolean isClaimed()
		{
			return linkedTo != null;
		}
	}

	/** Every v1 account file at the game root, with its link (sorted by name). */
	public static List<Candidate> scan(ProfileStore profile) throws IOException
	{
		Map<String, String> links = new HashMap<>();
		Map<String, Map<String, JsonObject>> tookIn = new HashMap<>(); // (a name can have had several holders)
		for (String hash : profile.accounts())
		{
			LeftOutTrades.heldNames(profile.account(hash).state()).forEach(name -> links.put(name, hash));
			profile.account(hash).state().tookIn().forEach((file, was) -> tookIn.computeIfAbsent(file, x -> new HashMap<>()).put(hash, was));
			JsonObject v1 = profile.account(hash).state().v1();
			if (v1 != null && v1.has("file"))
			{
				links.put(v1.get("file").getAsString(), hash);
			}
		}
		List<Candidate> out = new ArrayList<>();
		try (Stream<Filepath> files = Dirs.listing(profile.gameRoot()))
		{
			Iterator<Filepath> it = files.iterator();
			while (it.hasNext())
			{
				Filepath f = it.next();
				String name = f.getFileName();
				if (!isAccountFile(f, name))
				{
					continue;
				}
				String displayName = name.substring(0, name.length() - ".json".length());
				String link = links.get(name);
				String accountId = accountIdOf(f);
				String taker = null;
				if (link == null)
				{
					long last = Long.MIN_VALUE;
					for (Map.Entry<String, JsonObject> e : tookIn.getOrDefault(name, Collections.emptyMap()).entrySet())
					{
						long at = e.getValue().has("at") ? e.getValue().get("at").getAsLong() : 0;
						link = isAsTaken(f, e.getValue()) ? e.getKey() : link;
						if (at > last && (accountId == null || accountId.equals(e.getKey())))
						{
							taker = e.getKey();
							last = at;
						}
					}
					taker = link != null ? null : taker;
				}
				String id = accountId != null || link != null ? accountId : profile.characterId(displayName);
				out.add(new Candidate(name, displayName, f.size(), f.getLastModifiedTime().toMillis(), id,
					accountId == null && id != null, link, taker));
			}
		}
		out.sort((a, b) -> a.getFile().compareToIgnoreCase(b.getFile()));
		return out;
	}

	/** The file is as it was when an account took it in ({@link AccountState#tookIn}). */
	public static boolean isAsTaken(Filepath f, JsonObject was) throws IOException
	{
		return was.has("size") && f.size() == was.get("size").getAsLong() && f.getLastModifiedTime().toMillis() == was.get("mtime").getAsLong();
	}

	/** The other account that is linked to this file name (its file may be kept compressed), or null. */
	public static String linkedToAnother(ProfileStore profile, String hash, String file) throws IOException
	{
		for (String other : profile.accounts())
		{
			JsonObject v1 = other.equals(hash) ? null : profile.account(other).state().v1();
			if (v1 != null && v1.has("file") && file.equalsIgnoreCase(v1.get("file").getAsString()))
			{
				return other;
			}
		}
		return null;
	}

	/** Whether the file at the game root under this name is another account's: that one is linked to it or took it in, or the file says so. */
	public static boolean isAnothers(ProfileStore profile, String hash, String file) throws IOException
	{
		if (linkedToAnother(profile, hash, file) != null)
		{
			return true;
		}
		Filepath f = profile.gameRoot().joinSegment(file);
		for (String other : f.exists() ? profile.accounts() : Collections.<String>emptyList())
		{
			if (other.equals(hash))
			{
				continue;
			}
			for (Map.Entry<String, JsonObject> e : profile.account(other).state().tookIn().entrySet())
			{
				if (file.equalsIgnoreCase(e.getKey()) && isAsTaken(f, e.getValue()))
				{
					return true;
				}
			}
		}
		String id = f.exists() ? accountIdOf(f) : null;
		return id != null && !id.equals(hash);
	}

	private static final String EARLIER = " (earlier";

	/**
	 * A file name for an account whose name is another one's now, until its next login tells its new name. No player has such a
	 * name, so nothing 1.x writes gets in its way.
	 */
	public static String earlierName(ProfileStore profile, String hash, String file) throws IOException
	{
		String name = withoutEarlier(file.substring(0, file.length() - ".json".length()));
		for (int i = 1; ; i++)
		{
			String f = name + EARLIER + (i == 1 ? "" : " " + i) + ").json";
			if (!profile.gameRoot().joinSegment(f).exists() && linkedToAnother(profile, hash, f) == null)
			{
				return f;
			}
		}
	}

	/** The name an account had, without what {@link #earlierName} added. */
	public static String withoutEarlier(String name)
	{
		int i = name == null ? -1 : name.indexOf(EARLIER);
		return i < 0 ? name : name.substring(0, i);
	}

	/** Same rule as 1.x's {@code TradePersister.loadAllAccounts}. */
	public static boolean isAccountFile(Filepath f, String name)
	{
		return f.isFile() && com.flippingutilities.v2.storage.SpecialFiles.looksLikeAccount(name);
	}

	/**
	 * The unclaimed file that belongs to an account: by recorded account id first, then by name. Looked up at the
	 * login of an upgraded account (storage.md, "Unclaimed files").
	 */
	public static Candidate unclaimedFor(ProfileStore profile, String accountHash, String displayName)
		throws IOException
	{
		Candidate byName = null;
		for (Candidate c : scan(profile))
		{
			if (c.isClaimed() || c.getTakenBy() != null)
			{
				continue; // (whose the second is, is found out when the files are looked at: V2Runtime.savedAgain)
			}
			if (accountHash.equals(c.getAccountId()) && !c.isByName())
			{
				return c;
			}
			// (a login under this name says more than RuneLite's list)
			if ((c.getAccountId() == null || c.isByName()) && c.getDisplayName().equalsIgnoreCase(displayName))
			{
				byName = c;
			}
		}
		return byName;
	}

	/** {@code accountId} from the tail of a v1 file, or null. */
	public static String accountIdOf(Filepath f)
	{
		try (FileChannel ch = f.openFileChannel(StandardOpenOption.READ))
		{
			long size = ch.size();
			int n = (int) Math.min(TAIL, size);
			ByteBuffer buf = ByteBuffer.allocate(n);
			long pos = size - n;
			while (buf.hasRemaining())
			{
				int r = ch.read(buf, pos + buf.position());
				if (r < 0)
				{
					break;
				}
			}
			Matcher m = ACCOUNT_ID.matcher(new String(buf.array(), 0, buf.position(), StandardCharsets.UTF_8));
			String last = null;
			while (m.find())
			{
				last = m.group(1);
			}
			return last;
		}
		catch (IOException e)
		{
			return null;
		}
	}

	/** @throws IOException the file is linked to another account, or says it is another's: 1.x can have saved it again since it was read */
	public static void mayTake(ProfileStore profile, String file, String accountHash) throws IOException
	{
		Candidate c = null;
		for (Candidate x : scan(profile))
		{
			if (x.getFile().equals(file))
			{
				c = x;
			}
		}
		if (c == null)
		{
			throw new IOException("no v1 account file " + file);
		}
		if (c.isClaimed() && !c.getLinkedTo().equals(accountHash))
		{
			throw new IOException(file + " is already linked to another account");
		}
		if (c.getAccountId() != null && !c.isByName() && !c.getAccountId().equals(accountHash))
		{
			throw new IOException(file + " belongs to another account");
		}
	}

	/**
	 * Attaches a v1 file to an account: converts it when the account has no journal, otherwise imports it (new
	 * trades, extra fills, closes and edits; no deletions). The file is linked to the account afterwards (frozen: 1.x
	 * changes to it are imported, 2.0 never writes it). The runtime calls it when the linked file is gone (1.x renamed
	 * it); while the linked file exists it imports the other one once ({@link V1Sync#importOnce}).
	 *
	 * @throws IOException if the file is linked to another account or records another account id
	 */
	public static ConversionReport attach(ProfileStore profile, String file, String accountHash, String displayName,
		String game, Gson gson) throws IOException
	{
		mayTake(profile, file, accountHash);
		AccountStore store = profile.account(accountHash);
		if (!store.hasJournal())
		{
			profile.closeAccount(accountHash);
			return V1Converter.convert(profile, file, accountHash, displayName, game, null);
		}
		if (!store.holdsLease() && !store.tryAcquireLease())
		{
			throw new IOException("account " + accountHash + " is open in another client");
		}
		JsonObject current = store.state().v1();
		boolean confirmed = store.state().isMigrationConfirmed();
		if (current != null && current.has("file") && !current.get("file").getAsString().equals(file) && !confirmed)
		{
			// an older beta still dual-writes another file: import this one once, the link stays
			return new V1Sync(store, profile.gameRoot(), gson).importOnce(file);
		}
		JsonObject root = store.state().json();
		if (current != null)
		{
			com.google.gson.JsonArray history = root.has("v1History") && root.get("v1History").isJsonArray()
				? root.getAsJsonArray("v1History") : new com.google.gson.JsonArray();
			history.add(current.deepCopy());
			root.add("v1History", history);
		}
		JsonObject link = new JsonObject();
		link.addProperty("file", file);
		link.addProperty("size", -1L);
		link.addProperty("mtime", -1L);
		link.addProperty("sha256", "");
		link.addProperty("linkedAt", profile.options().now());
		// mirror point 0: no deletion is inferred from this file (and the escape hatch writes every journal trade to it)
		link.addProperty("mirroredPos", 0L);
		root.add("v1", link);
		store.saveState();
		ConversionReport report = new V1Sync(store, profile.gameRoot(), gson).importNow();
		log.info("attached v1 file {} to account {}: {}", file, accountHash, report);
		return report;
	}

	/**
	 * True when two file names in {@code dir} name the same file: equal, or equal ignoring case on a case-insensitive
	 * file system (Windows, macOS), where {@code main man.json} and {@code Main Man.json} are one file (review M10). The
	 * directory listing tells the two cases apart: a case-sensitive file system lists both names.
	 */
	public static boolean sameFile(Filepath dir, String a, String b) throws IOException
	{
		if (a.equals(b))
		{
			return true;
		}
		if (!a.equalsIgnoreCase(b) || !dir.joinSegment(a).exists() || !dir.joinSegment(b).exists())
		{
			return false;
		}
		boolean[] listed = new boolean[2];
		try (Stream<Filepath> files = Dirs.listing(dir))
		{
			files.forEach(f ->
			{
				listed[0] |= f.getFileName().equals(a);
				listed[1] |= f.getFileName().equals(b);
			});
		}
		return !(listed[0] && listed[1]);
	}

	/** Removes what a crash left of a write of a 1.x file. */
	public static void removeStaleTmp(Filepath dir) throws IOException
	{
		TradePersister.removeStaleTmp(dir);
	}
}
