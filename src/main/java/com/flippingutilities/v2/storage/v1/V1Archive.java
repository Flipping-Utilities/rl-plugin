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
import java.util.Comparator;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Stream;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * The v1 file of an account that no longer needs it, compressed ({@code accounts/.1x/<hash>.json.gz}): 47 MB become 9
 * on the largest history. Not in {@code .backups}, where older copies are pruned: this one is the original.
 * <p>
 * <b>That file being there is the state</b>: it stands in for the v1 file until it is put back. Nothing in the account's
 * own folder says so, because a rebuild or a restore replaces that folder. While it stands in:
 * <ul>
 * <li>a review, a rebuild and Retry read it ({@link #source});</li>
 * <li>a file with the account's name at the game root was started by a 1.x client since. What it holds is imported, but
 * what it lacks was never deleted ({@link V1Sync}), and it is never compressed over the copy.</li>
 * </ul>
 * Copies that no longer stand in are {@code <hash>-<ms>.json.gz} (it was put back) and {@code <hash>-<ms>-since.json.gz} (a file
 * 1.x started since, whose place the first one took). Nothing deletes them. {@code kept-<hash>-<ms>.json.gz} was never the account's: a
 * file it couldn't take over after all ({@link #standNoMore}). {@code claimed-<hash>-<ms>.json.gz} is a file the account took over, as it
 * was then ({@link #original}): a copy that stands in can be put back, and 1.x saves over a file that is used itself.
 * {@code own-<hash>-<ms>.json.gz} is the account's own file as it was then: its history from before 2.0 is in both ({@link #own}).
 * <p>
 * <b>A file that lacks trades of a copy that was put back never counts for it</b> ({@link #fuller}): a 1.x client that was open
 * then saved its own short copy over the file. The copy stands in again, as if 1.x had started another file.
 */
@Slf4j
public final class V1Archive
{
	static final String DIR = ".1x";
	/** Before the name of a copy that went along with its deleted account. */
	private static final String WITH_ACCOUNT = "1x-";
	/** How long after the upgrade, and after the file's last change, it stays as it is. */
	public static final long AFTER_MS = 90L * 24 * 3600_000L;
	private static final String GZ = ".json.gz";
	private static final String SINCE = "-since";
	private static final String KEPT = "kept-";
	private static final String CLAIMED = "claimed-";
	private static final String OWN = "own-";
	/** The v1 file, taken out of 1.x's reach to be deleted / while the copy takes its name again. A stop leaves it: {@link #settle}. */
	private static final String LEAVING = ".leaving", REPLACED = ".replaced";
	/** What a stop left of a copy being written. */
	private static final long STALE_TMP_MS = 24 * 3600_000L;

	/** Tests only: told between the steps of putting a file back. */
	public static volatile Consumer<String> stepForTest;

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

	/** The account has a copy of its v1 file, standing in for it or not. */
	public static boolean hasCopies(Filepath gameRoot, String hash) throws IOException
	{
		return standsIn(gameRoot, hash) || !others(gameRoot, hash).isEmpty();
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

	/** Where a review or a rebuild reads the account's 1.x history: the {@link #source}, or a copy that has more. Reads both in full. */
	public static V1Source fullSource(Filepath gameRoot, String hash, String name) throws IOException
	{
		Fuller fuller = standsIn(gameRoot, hash) ? null : fuller(gameRoot, hash, gameRoot.joinSegment(name), id -> false);
		V1Source out = fuller == null ? source(gameRoot, hash, name) : new V1Source(name, fuller.copy);
		if (standsIn(gameRoot, hash))
		{
			out.sha256(); // to its end: damage in the middle would look like a 1.x file nobody can read
		}
		return out;
	}

	/** A copy that was put back, and what the file lacks of it now. */
	@Value
	static class Fuller
	{
		Filepath copy;
		/** Finished orders, by trade id. */
		List<String> missing;
	}

	/**
	 * A copy that was put back and holds trades the file lacks now, or null. Reads both in full. A copy that can't be read says
	 * nothing.
	 *
	 * @param deleted trade ids nobody misses: deleted in 2.0
	 */
	static Fuller fuller(Filepath gameRoot, String hash, Filepath file, Predicate<String> deleted) throws IOException
	{
		List<Filepath> originals = others(gameRoot, hash);
		originals.removeIf(f -> f.getFileName().endsWith(SINCE + GZ));
		// the latest one first: it has what the earlier ones had
		originals.sort(Comparator.comparing((Filepath f) -> f.getFileName().length()).thenComparing(Filepath::getFileName).reversed());
		for (Filepath f : originals)
		{
			V1BackupFile.Missing m;
			try
			{
				m = V1BackupFile.missing(new V1Source(f.getFileName(), f), new V1Source(file.getFileName(), file));
			}
			catch (IOException e)
			{
				log.warn("{} and {} can't be compared", file.getFileName(), f.getFileName(), e);
				continue;
			}
			List<String> trades = new ArrayList<>(m.getTrades());
			trades.removeIf(deleted);
			if (!trades.isEmpty() || m.isRecipeFlips())
			{
				return new Fuller(f, trades);
			}
		}
		return null;
	}

	/** {@link #fuller}'s copy stands in for the file again. */
	static void standInAgain(Filepath gameRoot, String hash, Fuller fuller) throws IOException
	{
		Dirs.move(fuller.copy, copy(gameRoot, hash));
		log.warn("account {}: its 1.x file lacks {} trades its copy has: the copy stands in again", hash, fuller.missing.size());
	}

	/** Takes in what a 1.x client saved in a file that is about to lose its name. */
	public interface Importer
	{
		void take(Filepath file) throws IOException;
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
		if (!file.exists() || root.joinSegment(V1BackupFile.nameOf(name)).exists())
		{
			return null; // with 1.x's backup there, a 1.x client would start from that one
		}
		long size = file.size();
		long mtime = file.getLastModifiedTime().toMillis();
		if (options.now() - mtime < AFTER_MS)
		{
			return null; // 1.x still saves it, or the user put it back
		}
		if (!writable(file))
		{
			return null; // it couldn't be deleted; whoever made it read-only wants it there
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
			if (!f.getFileName().endsWith(SINCE + GZ) && same(file, f))
			{
				return new Ready(hash, file, f, size, mtime); // it was put back once, or an earlier try stopped here
			}
		}
		if (fuller(root, hash, file, id -> false) != null)
		{
			return null;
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
	 * The copy takes the file's place. A stop between the steps leaves both: the copy stands in, and the next {@link #prepare}
	 * finds the file equal to it, or {@link #settle} what was taken aside. Ledger thread, once nothing there needs the file any more.
	 *
	 * @param step told between the steps (tests stop there)
	 * @return false when the file changed since {@link #prepare}, or can't be taken away: it stays
	 */
	public static boolean replace(Filepath gameRoot, Ready r, StoreOptions options, Importer importer, Consumer<String> step)
		throws IOException
	{
		Filepath aside = dir(gameRoot).joinSegment(r.hash + LEAVING);
		if (!unchanged(r.file, r.size, r.mtime) || aside.exists())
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
		if (options.isFsync())
		{
			AtomicFiles.syncFolder(dir(gameRoot));
		}
		step.accept("in place " + r.file.getFileName());
		try
		{
			// out of 1.x's reach first: a save between a look at the file and its deletion would go with it
			Dirs.move(r.file, aside);
		}
		catch (IOException e)
		{
			log.debug("{} is in use: it stays", r.file.getFileName(), e);
			retire(gameRoot, r.hash, options);
			return false;
		}
		step.accept("aside " + r.file.getFileName());
		if (unchanged(aside, r.size, r.mtime))
		{
			try
			{
				aside.delete();
				return true;
			}
			catch (IOException e)
			{
				log.debug("{} can't be deleted: it stays", r.file.getFileName(), e);
			}
		}
		giveBack(gameRoot, r.hash, aside, r.file, options, importer);
		retire(gameRoot, r.hash, options);
		return false;
	}

	private static boolean unchanged(Filepath f, long size, long mtime) throws IOException
	{
		return f.exists() && f.size() == size && f.getLastModifiedTime().toMillis() == mtime;
	}

	private static boolean writable(Filepath f)
	{
		try (FileChannel ch = f.openFileChannel(StandardOpenOption.WRITE))
		{
			return true;
		}
		catch (IOException e)
		{
			return false;
		}
	}

	/**
	 * A file taken aside gets its name again. When a 1.x client saved another one there meanwhile, what it holds is imported, and
	 * it is kept compressed.
	 */
	private static void giveBack(Filepath gameRoot, String hash, Filepath aside, Filepath file, StoreOptions options, Importer importer)
		throws IOException
	{
		if (!file.exists())
		{
			try
			{
				Dirs.move(aside, file);
				return;
			}
			catch (IOException e)
			{
				if (!file.exists())
				{
					throw e;
				}
			}
		}
		importer.take(aside);
		keep(gameRoot, hash, aside, options);
		aside.delete();
	}

	/**
	 * The user put the very same file back: it counts as written now, so it stays for {@link #AFTER_MS} like one {@link #putBack} wrote.
	 * The copy still stands in. Only asked of a file 2.0 had taken away for good.
	 */
	public static boolean putBackByHand(ProfileStore profile, String hash, String name) throws IOException
	{
		Filepath file = profile.gameRoot().joinSegment(name);
		long now = profile.options().now();
		if (!file.exists() || !standsIn(profile.gameRoot(), hash) || now - file.getLastModifiedTime().toMillis() < AFTER_MS || !writable(file)
			|| !same(file, copy(profile.gameRoot(), hash)))
		{
			return false;
		}
		// the same bytes, written now: its time is all that changes
		AtomicFiles.write(profile.gameRoot(), name, AtomicFiles.read(file), profile.options().isFsync());
		return true;
	}

	/** Something was left aside by a stop: {@link #settle} it. */
	public static boolean leftAside(Filepath gameRoot, String hash)
	{
		return dir(gameRoot).joinSegment(hash + LEAVING).exists() || dir(gameRoot).joinSegment(hash + REPLACED).exists();
	}

	/** Finishes what a stop left between two steps of {@link #replace} or {@link #putBack}. Ledger thread. */
	public static void settle(Filepath gameRoot, String hash, String name, StoreOptions options, Importer importer) throws IOException
	{
		Filepath file = gameRoot.joinSegment(name);
		Filepath leaving = dir(gameRoot).joinSegment(hash + LEAVING);
		if (leaving.exists())
		{
			if (standsIn(gameRoot, hash) && same(leaving, copy(gameRoot, hash)))
			{
				leaving.delete();
			}
			else
			{
				// 1.x saved it at the last moment: it is the account's file again
				giveBack(gameRoot, hash, leaving, file, options, importer);
				if (standsIn(gameRoot, hash))
				{
					retire(gameRoot, hash, options);
				}
			}
		}
		Filepath replaced = dir(gameRoot).joinSegment(hash + REPLACED);
		if (replaced.exists())
		{
			giveBack(gameRoot, hash, replaced, file, options, importer);
		}
	}

	/** Removes what a stop left of copies being written. */
	public static void removeStaleTmp(ProfileStore profile) throws IOException
	{
		Filepath dir = dir(profile.gameRoot());
		if (!dir.exists())
		{
			return;
		}
		List<Filepath> left = new ArrayList<>();
		try (Stream<Filepath> s = Dirs.listing(dir))
		{
			s.filter(f -> f.getFileName().endsWith(AtomicFiles.TMP_SUFFIX)).forEach(left::add);
		}
		for (Filepath f : left)
		{
			if (profile.options().now() - f.getLastModifiedTime().toMillis() >= STALE_TMP_MS)
			{
				f.deleteIfExists();
			}
		}
	}

	// ------------------------------------------------------------------ putting it back

	/**
	 * Writes the v1 file again from its copy, checked before it takes its name. A file 1.x started under that name since
	 * is kept compressed first. The copy still stands in: {@link #retire} it once the link says what the file is now.
	 *
	 * @param size  and {@code mtime}: the file 1.x started, as it was imported (-1 without one)
	 * @return SHA-256 of the file, or null when 1.x saved its own meanwhile: import that, and try again
	 */
	static String putBack(Filepath gameRoot, String hash, String name, long size, long mtime, StoreOptions options, Importer importer)
		throws IOException
	{
		Filepath copy = copy(gameRoot, hash);
		Filepath file = gameRoot.joinSegment(name);
		Filepath aside = dir(gameRoot).joinSegment(hash + REPLACED);
		String sha = new V1Source(name, copy).sha256();
		Filepath tmp = dir(gameRoot).joinSegment(hash + ".back" + AtomicFiles.TMP_SUFFIX);
		try
		{
			unpack(copy, tmp, options.isFsync());
			if (!sha.equals(V1Converter.sha256(tmp)))
			{
				throw new IOException("the 1.x file written from its compressed copy isn't the same; nothing changed");
			}
			step("unpacked " + name);
			settle(gameRoot, hash, name, options, importer);
			if (file.exists())
			{
				Dirs.move(file, aside);
				if (!unchanged(aside, size, mtime))
				{
					giveBack(gameRoot, hash, aside, file, options, importer);
					return null;
				}
				if (!same(aside, copy))
				{
					keep(gameRoot, hash, aside, options);
				}
				aside.delete();
			}
			step("free " + name);
			try
			{
				Dirs.move(tmp, file); // never over another one
			}
			catch (IOException e)
			{
				if (file.exists())
				{
					return null;
				}
				throw e;
			}
		}
		finally
		{
			tmp.deleteIfExists();
		}
		return sha;
	}

	private static void step(String what)
	{
		Consumer<String> h = stepForTest;
		if (h != null)
		{
			h.accept(what);
		}
	}

	/** Keeps a file 1.x started since, before another one takes its name. */
	private static void keep(Filepath gameRoot, String hash, Filepath file, StoreOptions options) throws IOException
	{
		String free = free(gameRoot, hash, options.now());
		Filepath kept = RollingBackups.compress(file, dir(gameRoot), free.substring(0, free.length() - GZ.length()) + SINCE + GZ,
			options.isFsync());
		if (!same(file, kept))
		{
			kept.deleteIfExists();
			throw new IOException("the 1.x file a 1.x client started couldn't be kept; nothing changed");
		}
		log.info("a file a 1.x client started since is kept as {}", kept.getFileName());
	}

	/**
	 * Another file becomes the account's 1.x original: its compressed copy stands in, so the account's own file counts as started
	 * since ({@code V2Runtime.claim}). The file itself stays where it is.
	 */
	public static void standFor(Filepath gameRoot, String hash, Filepath file, StoreOptions options) throws IOException
	{
		standFor(gameRoot, hash, copyToStand(gameRoot, hash, file, options));
	}

	/** The second part of it: one rename. */
	public static void standFor(Filepath gameRoot, String hash, Filepath copyToStand) throws IOException
	{
		Dirs.move(copyToStand, copy(gameRoot, hash));
	}

	/**
	 * A file an account takes over is kept byte for byte, for a way back (docs/v2/w3-migration.md, "A file under an old name"). This writes
	 * the compressed copy and compares it. It gets its name with {@link #originalStays}; without that it goes by itself.
	 *
	 * @return its name, which nothing here reads
	 */
	public static String original(Filepath gameRoot, String hash, Filepath file, StoreOptions options) throws IOException
	{
		return keepAs(CLAIMED, gameRoot, hash, file, options);
	}

	/** The same of the file the account has already. A rebuild reads it ({@link #ownCopy}): 1.x goes on in the file, or it gets deleted. */
	public static String own(Filepath gameRoot, String hash, Filepath file, StoreOptions options) throws IOException
	{
		return keepAs(OWN, gameRoot, hash, file, options);
	}

	/** {@link #own}'s copy, also before the claim is saved. */
	public static Filepath ownCopy(Filepath gameRoot, String name)
	{
		Filepath copy = dir(gameRoot).joinSegment(name);
		return copy.exists() ? copy : dir(gameRoot).joinSegment(name + AtomicFiles.TMP_SUFFIX);
	}

	private static String keepAs(String prefix, Filepath gameRoot, String hash, Filepath file, StoreOptions options) throws IOException
	{
		long n = options.now();
		while (dir(gameRoot).joinSegment(prefix + hash + "-" + n + GZ).exists())
		{
			n++;
		}
		String name = prefix + hash + "-" + n + GZ;
		Filepath copy = RollingBackups.compress(file, dir(gameRoot), name + AtomicFiles.TMP_SUFFIX, options.isFsync());
		if (!same(file, copy))
		{
			copy.deleteIfExists();
			throw new IOException(file.getFileName() + " changed while it was copied");
		}
		return name;
	}

	/** Right before the claim is saved. */
	public static void originalStays(Filepath gameRoot, String original) throws IOException
	{
		Dirs.move(dir(gameRoot).joinSegment(original + AtomicFiles.TMP_SUFFIX), dir(gameRoot).joinSegment(original));
	}

	/** The claim failed. */
	public static void originalGoes(Filepath gameRoot, String original)
	{
		for (String name : new String[]{original + AtomicFiles.TMP_SUFFIX, original})
		{
			try
			{
				dir(gameRoot).joinSegment(name).deleteIfExists();
			}
			catch (IOException e)
			{
				log.debug("{} stays; nothing reads it", name, e);
			}
		}
	}

	/** The file as it was when the account took it over ({@link #original}), under the name it had. */
	public static V1Source originalSource(Filepath gameRoot, String file, String original)
	{
		return new V1Source(file, dir(gameRoot).joinSegment(original));
	}

	/**
	 * That file is written again under a name nothing has.
	 *
	 * @param tmp beside it first: a stop leaves half a file under no name 1.x reads
	 */
	public static void unpackOriginal(Filepath gameRoot, String original, Filepath to, StoreOptions options) throws IOException
	{
		Filepath from = dir(gameRoot).joinSegment(original);
		Filepath tmp = dir(gameRoot).joinSegment(original + AtomicFiles.TMP_SUFFIX);
		try
		{
			unpack(from, tmp, options.isFsync());
			if (!same(from, tmp))
			{
				throw new IOException(to.getFileName() + " written from its copy isn't the same");
			}
			Dirs.move(tmp, to); // never over another one
		}
		finally
		{
			tmp.deleteIfExists();
		}
	}

	/** The file holds what the account took over, byte for byte. */
	public static boolean isOriginal(Filepath gameRoot, String original, Filepath file)
	{
		return file.exists() && same(dir(gameRoot).joinSegment(original), file);
	}

	/**
	 * The first part of it, which takes time and room on the disk: the copy, compared with the file. Under this name it stands in for
	 * nothing, and a stop leaves it to {@link #removeStaleTmp}.
	 */
	public static Filepath copyToStand(Filepath gameRoot, String hash, Filepath file, StoreOptions options) throws IOException
	{
		if (hasCopies(gameRoot, hash))
		{
			throw new IOException("account " + hash + " has a copy of its own 1.x file");
		}
		Filepath copy = RollingBackups.compress(file, dir(gameRoot), hash + ".claims" + AtomicFiles.TMP_SUFFIX, options.isFsync());
		if (!same(file, copy))
		{
			copy.deleteIfExists();
			throw new IOException(file.getFileName() + " changed while it was copied");
		}
		return copy;
	}

	/** The 1.x file the copy that stands in was made of, or null: gone, or changed since. */
	public static Filepath copiedFrom(Filepath gameRoot, String hash) throws IOException
	{
		if (!standsIn(gameRoot, hash))
		{
			return null;
		}
		List<Filepath> files = new ArrayList<>();
		try (Stream<Filepath> s = Dirs.listing(gameRoot))
		{
			s.filter(f -> f.getFileName().endsWith(".json")).forEach(files::add);
		}
		for (Filepath f : files)
		{
			if (isCopied(gameRoot, hash, f))
			{
				return f;
			}
		}
		return null;
	}

	/** The copy that stands in is this very file's. */
	public static boolean isCopied(Filepath gameRoot, String hash, Filepath file)
	{
		return standsIn(gameRoot, hash) && file.exists() && same(file, copy(gameRoot, hash));
	}

	/**
	 * Undoes {@link #standFor}. Nothing of the file stays under the account's id, where a rebuild would read it. When the file is gone or
	 * was changed meanwhile, the copy is kept under a name nothing reads.
	 */
	public static void standNoMore(Filepath gameRoot, String hash, StoreOptions options) throws IOException
	{
		if (!standsIn(gameRoot, hash))
		{
			return;
		}
		if (copiedFrom(gameRoot, hash) != null)
		{
			copy(gameRoot, hash).delete();
			return;
		}
		long n = options.now();
		while (dir(gameRoot).joinSegment(KEPT + hash + "-" + n + GZ).exists())
		{
			n++;
		}
		Dirs.move(copy(gameRoot, hash), dir(gameRoot).joinSegment(KEPT + hash + "-" + n + GZ));
	}

	/** The file is back: the copy stays, but no longer stands in for it. */
	static void retire(Filepath gameRoot, String hash, StoreOptions options) throws IOException
	{
		Dirs.move(copy(gameRoot, hash), dir(gameRoot).joinSegment(free(gameRoot, hash, options.now())));
	}

	/** The account leaves this computer: every copy of its 1.x file goes to {@code to} with it. Returns how many. */
	public static int moveAll(Filepath gameRoot, String hash, Filepath to) throws IOException
	{
		List<Filepath> all = new ArrayList<>();
		if (dir(gameRoot).exists())
		{
			try (Stream<Filepath> s = Dirs.listing(dir(gameRoot)))
			{
				s.filter(f -> f.getFileName().startsWith(hash + "-") || f.getFileName().startsWith(hash + ".")
					|| f.getFileName().startsWith(CLAIMED + hash + "-") || f.getFileName().startsWith(OWN + hash + "-")).forEach(all::add);
			}
		}
		for (Filepath f : all)
		{
			Dirs.move(f, to.joinSegment(WITH_ACCOUNT + f.getFileName()));
		}
		return all.size();
	}

	/** {@link #moveAll}'s copies in {@code from} go back. One there already stays, and so does the one that would replace it. */
	public static void moveAllBack(Filepath gameRoot, Filepath from) throws IOException
	{
		List<Filepath> all = new ArrayList<>();
		try (Stream<Filepath> s = Dirs.listing(from))
		{
			s.filter(f -> f.getFileName().startsWith(WITH_ACCOUNT)).forEach(all::add);
		}
		for (Filepath f : all)
		{
			Filepath to = dir(gameRoot).joinSegment(f.getFileName().substring(WITH_ACCOUNT.length()));
			if (!to.exists())
			{
				dir(gameRoot).createDirectories();
				Dirs.move(f, to);
			}
		}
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
		while (dir(gameRoot).joinSegment(hash + "-" + n + GZ).exists()
			|| dir(gameRoot).joinSegment(hash + "-" + n + SINCE + GZ).exists())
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
