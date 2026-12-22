package com.flippingutilities.v2.storage.v1;

import com.flippingutilities.v2.storage.AtomicFiles;
import com.flippingutilities.v2.storage.Dirs;
import com.flippingutilities.v2.storage.ProfileStore;
import com.flippingutilities.v2.storage.StoreOptions;
import com.flippingutilities.v2.storage.export.RollingBackups;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * The v1 file of an account that no longer needs it, compressed ({@code accounts/.1x/<hash>.json.gz}): 37 MB become a few
 * on the largest history. Not in {@code .backups}, where older copies are pruned: this one is the original.
 * <p>
 * <b>That file being there is the state</b>: it stands in for the v1 file until it is put back. Nothing in the account's
 * own folder says so, because a rebuild or a restore replaces that folder. While it stands in:
 * <ul>
 * <li>a review, a rebuild and Retry read it ({@link #source});</li>
 * <li>a file with the account's name at the game root was started by a 1.x client since. What it holds is imported, but
 * what it lacks was never deleted ({@link V1Sync}), and it is never compressed over the copy.</li>
 * </ul>
 * Copies that no longer stand in (put back, or a file started since) are {@code <hash>-….json.gz}. Nothing deletes them.
 */
@Slf4j
public final class V1Archive
{
	static final String DIR = ".1x";
	/** How long after the upgrade, and after the file's last change, it stays as it is. */
	public static final long AFTER_MS = 90L * 24 * 3600_000L;
	private static final String GZ = ".json.gz";

	private V1Archive()
	{
	}

	private static Filepath dir(Filepath gameRoot)
	{
		return gameRoot.joinSegment(ProfileStore.ACCOUNTS_DIR).joinSegment(DIR);
	}

	private static Filepath copy(Filepath gameRoot, String hash)
	{
		return dir(gameRoot).joinSegment(hash + GZ);
	}

	/** The compressed copy stands in for the account's v1 file. */
	public static boolean standsIn(Filepath gameRoot, String hash)
	{
		return copy(gameRoot, hash).exists();
	}

	/** The account's 1.x history is here, as a file or compressed. */
	public static boolean has(Filepath gameRoot, String hash, String name)
	{
		return standsIn(gameRoot, hash) || gameRoot.joinSegment(name).exists();
	}

	/** Where the account's 1.x history is read from. */
	public static V1Source source(Filepath gameRoot, String hash, String name)
	{
		return new V1Source(name, standsIn(gameRoot, hash) ? copy(gameRoot, hash) : gameRoot.joinSegment(name));
	}

	// ------------------------------------------------------------------ compressing it

	/** A copy read back and found equal to the file, which was this long and this old then. */
	@Value
	public static class Ready
	{
		String hash;
		Filepath file;
		Filepath copy;
		long size;
		long mtime;
	}

	/**
	 * Writes the compressed copy and compares it with the file, byte for byte. The file stays: {@link #replace} takes it
	 * away. Reads the whole file, so not on the ledger thread. Only in the client that writes the profile.
	 *
	 * @param readSha SHA-256 of the file as 2.0 last read it in full
	 * @return null when the file isn't to go now
	 */
	public static Ready prepare(ProfileStore profile, String hash, String name, String readSha) throws IOException
	{
		StoreOptions options = profile.options();
		Filepath root = profile.gameRoot();
		Filepath file = root.joinSegment(name);
		if (!file.exists() || root.joinSegment(name.substring(0, name.length() - ".json".length()) + ".backup.json").exists())
		{
			return null; // with 1.x's backup there, a 1.x client would start from that one
		}
		long size = file.size();
		long mtime = file.getLastModifiedTime().toMillis();
		if (options.now() - mtime < AFTER_MS)
		{
			return null; // 1.x still saves it, or the user put it back
		}
		if (standsIn(root, hash))
		{
			// left by a stop between the last two steps; any other file was started by 1.x since, and stays
			Filepath copy = copy(root, hash);
			return same(file, copy) ? new Ready(hash, file, copy, size, mtime) : null;
		}
		if (!V1Converter.sha256(file).equals(readSha))
		{
			return null; // 1.x saved it since: imported first
		}
		for (Filepath f : others(root, hash))
		{
			if (same(file, f))
			{
				return new Ready(hash, file, f, size, mtime); // it was put back once, or an earlier try stopped here
			}
		}
		Filepath copy = RollingBackups.compress(file, dir(root), free(root, hash, options.now()), options.isFsync());
		if (!same(file, copy))
		{
			copy.deleteIfExists();
			log.warn("{} stays: its compressed copy doesn't read back the same", name);
			return null;
		}
		return new Ready(hash, file, copy, size, mtime);
	}

	/**
	 * The copy takes the file's place. A stop between the two steps leaves both: the copy stands in, and the next
	 * {@link #prepare} finds the file equal to it. Ledger thread, once nothing there needs the file any more.
	 *
	 * @param step told between the two (tests stop there)
	 * @return false when the file changed since {@link #prepare}: nothing happened
	 */
	public static boolean replace(Filepath gameRoot, Ready r, Consumer<String> step) throws IOException
	{
		if (!r.file.exists() || r.file.size() != r.size || r.file.getLastModifiedTime().toMillis() != r.mtime)
		{
			return false;
		}
		Filepath to = copy(gameRoot, r.hash);
		if (!r.copy.equals(to))
		{
			if (to.exists())
			{
				return false;
			}
			Dirs.move(r.copy, to);
		}
		step.accept("in place " + r.file.getFileName());
		r.file.delete();
		return true;
	}

	// ------------------------------------------------------------------ putting it back

	/**
	 * Writes the v1 file again from its copy, checked before it takes its name. A file 1.x started under that name since
	 * is kept compressed first (the caller imported it). The copy still stands in: {@link #retire} it once the link says
	 * what the file is now.
	 *
	 * @return SHA-256 of the file
	 */
	static String putBack(Filepath gameRoot, String hash, String name, StoreOptions options) throws IOException
	{
		Filepath copy = copy(gameRoot, hash);
		Filepath file = gameRoot.joinSegment(name);
		String sha = new V1Source(name, copy).sha256();
		Filepath tmp = dir(gameRoot).joinSegment(hash + ".back" + AtomicFiles.TMP_SUFFIX);
		try
		{
			unpack(copy, tmp, options.isFsync());
			if (!sha.equals(V1Converter.sha256(tmp)))
			{
				throw new IOException("the 1.x file written from its compressed copy isn't the same; nothing changed");
			}
			if (file.exists() && !same(file, copy))
			{
				keep(gameRoot, hash, file, options);
			}
			// written again also when it is there already: it stays AFTER_MS from now
			AtomicFiles.replace(tmp, file);
		}
		finally
		{
			tmp.deleteIfExists();
		}
		return sha;
	}

	/** Keeps a file 1.x started since, before another one takes its name. */
	private static void keep(Filepath gameRoot, String hash, Filepath file, StoreOptions options) throws IOException
	{
		Filepath kept = RollingBackups.compress(file, dir(gameRoot), free(gameRoot, hash, options.now()), options.isFsync());
		if (!same(file, kept))
		{
			kept.deleteIfExists();
			throw new IOException("a 1.x client is saving " + file.getFileName() + " right now: close it and try again");
		}
		log.info("{} was started by a 1.x client since: kept as {}", file.getFileName(), kept.getFileName());
	}

	/** The file is back: the copy stays, but no longer stands in for it. */
	static void retire(Filepath gameRoot, String hash, StoreOptions options) throws IOException
	{
		Dirs.move(copy(gameRoot, hash), dir(gameRoot).joinSegment(free(gameRoot, hash, options.now())));
	}

	/** The account leaves this computer: every copy of its 1.x file goes to {@code to} with it. Returns how many. */
	public static int moveAll(Filepath gameRoot, String hash, Filepath to) throws IOException
	{
		List<Filepath> all = others(gameRoot, hash);
		if (standsIn(gameRoot, hash))
		{
			all.add(copy(gameRoot, hash));
		}
		for (Filepath f : all)
		{
			Dirs.move(f, to.joinSegment("1x-" + f.getFileName()));
		}
		return all.size();
	}

	// ------------------------------------------------------------------ files

	/** The account's copies that don't stand in for its file. */
	private static List<Filepath> others(Filepath gameRoot, String hash) throws IOException
	{
		List<Filepath> out = new ArrayList<>();
		if (dir(gameRoot).exists())
		{
			try (Stream<Filepath> s = Dirs.listing(dir(gameRoot)))
			{
				s.filter(f -> f.getFileName().startsWith(hash + "-") && f.getFileName().endsWith(GZ)).forEach(out::add);
			}
		}
		return out;
	}

	/** A name no copy of the account has. */
	private static String free(Filepath gameRoot, String hash, long now)
	{
		long n = now;
		while (dir(gameRoot).joinSegment(hash + "-" + n + GZ).exists())
		{
			n++;
		}
		return hash + "-" + n + GZ;
	}

	private static void unpack(Filepath gz, Filepath to, boolean fsync) throws IOException
	{
		try (InputStream in = RollingBackups.open(gz);
			FileChannel ch = to.openFileChannel(StandardOpenOption.CREATE, StandardOpenOption.WRITE,
				StandardOpenOption.TRUNCATE_EXISTING))
		{
			OutputStream out = Channels.newOutputStream(ch);
			AtomicFiles.copy(in, out);
			if (fsync)
			{
				ch.force(true);
			}
		}
	}

	/** Both hold the same bytes, once uncompressed. False when one can't be read to its end. */
	private static boolean same(Filepath a, Filepath b)
	{
		byte[] x = new byte[1 << 16];
		byte[] y = new byte[1 << 16];
		try (InputStream in = RollingBackups.open(a); InputStream other = RollingBackups.open(b))
		{
			int n;
			do
			{
				n = in.readNBytes(x, 0, x.length);
				if (other.readNBytes(y, 0, y.length) != n || !Arrays.equals(x, 0, n, y, 0, n))
				{
					return false;
				}
			}
			while (n == x.length);
			return true;
		}
		catch (IOException e)
		{
			log.warn("{} and {} couldn't be compared ({})", a.getFileName(), b.getFileName(), e.toString());
			return false;
		}
	}
}
