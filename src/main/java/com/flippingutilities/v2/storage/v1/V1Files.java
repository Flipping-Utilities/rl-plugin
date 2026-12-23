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

	/** {@code account.json} key: the name the account had at its last login on this profile, whatever its 1.x file is called. */
	private static final String LAST_NAME = "lastName";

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
		/** Account hash recorded in the file (written by plugin versions that knew it), or null. */
		String accountId;
		/** Account whose account.json links this file, or null when unclaimed. */
		String linkedTo;

		public boolean isClaimed()
		{
			return linkedTo != null;
		}
	}

	/** Every v1 account file at the game root, with its link (sorted by name). */
	public static List<Candidate> scan(ProfileStore profile) throws IOException
	{
		Map<String, String> links = new HashMap<>();
		for (String hash : profile.accounts())
		{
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
				out.add(new Candidate(name, name.substring(0, name.length() - ".json".length()), f.size(),
					f.getLastModifiedTime().toMillis(), accountIdOf(f), links.get(name)));
			}
		}
		out.sort((a, b) -> a.getFile().compareToIgnoreCase(b.getFile()));
		return out;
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

	/**
	 * Whether the file at the game root under this name is another account's: that one is linked to it, has the name now, or the
	 * file says so. A name that changed hands: 1.x names its files after the account's name of the moment.
	 */
	public static boolean isAnothers(ProfileStore profile, String hash, String file) throws IOException
	{
		if (linkedToAnother(profile, hash, file) != null)
		{
			return true;
		}
		for (String other : profile.accounts())
		{
			if (!other.equals(hash) && file.equalsIgnoreCase(nameOf(profile.account(other)) + ".json"))
			{
				return true;
			}
		}
		Filepath f = profile.gameRoot().joinSegment(file);
		String id = f.exists() ? accountIdOf(f) : null;
		return id != null && !id.equals(hash);
	}

	private static String nameOf(AccountStore a)
	{
		JsonObject state = a.state().json();
		if (state.has(LAST_NAME))
		{
			return state.get(LAST_NAME).getAsString();
		}
		com.flippingutilities.v2.model.AccountRecord r = a.state().account();
		return r == null ? null : r.currentName();
	}

	/** The account logged in under this name: it is nobody else's any more. Writer. */
	public static void loggedInAs(ProfileStore profile, String hash, String name) throws IOException
	{
		for (String h : profile.accounts())
		{
			AccountStore a = profile.account(h);
			JsonObject state = a.state().json();
			boolean has = state.has(LAST_NAME) && name.equalsIgnoreCase(state.get(LAST_NAME).getAsString());
			if (h.equals(hash) == has || !a.holdsLease() || a.isReadOnly())
			{
				continue;
			}
			// (an empty one: that account's name isn't known now, and its record has the old one)
			state.addProperty(LAST_NAME, h.equals(hash) ? name : "");
			a.saveState();
		}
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
			if (c.isClaimed())
			{
				continue;
			}
			if (accountHash.equals(c.getAccountId()))
			{
				return c;
			}
			if (c.getAccountId() == null && c.getDisplayName().equalsIgnoreCase(displayName))
			{
				byName = c;
			}
		}
		return byName;
	}

	/** {@code accountId} from the tail of a v1 file, or null. */
	static String accountIdOf(Filepath f)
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
		if (c.getAccountId() != null && !c.getAccountId().equals(accountHash))
		{
			throw new IOException(file + " belongs to another account");
		}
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
