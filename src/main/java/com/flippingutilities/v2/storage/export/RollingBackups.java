package com.flippingutilities.v2.storage.export;

import com.flippingutilities.v2.storage.AtomicFiles;
import com.flippingutilities.v2.storage.Dirs;
import com.flippingutilities.v2.storage.ProfileStore;
import com.flippingutilities.v2.storage.v1.V1Converter;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * Automatic backups taken before anything that replaces history (review M14): the upgrade of a v1 file (a copy of
 * the file 1.x just saved), a rebuild, a restore, applying deletions 1.x made. They go to
 * {@code accounts/.backups/} (a dot folder: never mistaken for an account), gzip-compressed and flushed to disk; a
 * backup is restorable from the Data screen like a manual one.
 * <p>
 * File names: {@code <hash>-<reason>-<ms>.jsonl.gz} (a {@link BackupService} stream) and
 * {@code <hash>-v1-<reason>-<ms>.json.gz} (a v1 file copy).
 * <p>
 * Taking a backup never deletes another one, so a full disk or a copy that can't be read costs none of the older
 * ones. They go in {@link #prune}, which reads the ones that stay back first.
 */
@Slf4j
public final class RollingBackups
{
	public static final String DIR = ".backups";
	/** Readable backups kept per account and kind. */
	public static final int KEEP = 2;
	/** Reason of the backup a restore takes first. */
	public static final String BEFORE_RESTORE = "before-restore";
	/**
	 * A player who tries one backup after another goes back to where they started with the first of these: none goes for
	 * this long, however many there are.
	 */
	public static final long KEEP_BEFORE_RESTORE_MS = 30L * 24 * 3600_000L;
	/**
	 * Reason of the copy of 1.x's own {@code <name>.backup.json} when that file holds trades the v1 file lacks: the only
	 * copy of those trades, so {@link #prune} never touches it.
	 */
	public static final String V1_BACKUP = "1x-backup";
	private static final String V1 = "-v1-";
	/** A temporary file older than this was left by a crash. */
	private static final long STALE_TMP_MS = 24 * 3600_000L;
	private static final Pattern NAME = Pattern.compile("([A-Za-z0-9_-]+)-(\\d+)\\.json(l)?\\.gz");

	private RollingBackups()
	{
	}

	public static Filepath dir(ProfileStore profile)
	{
		return profile.accountsDir().joinSegment(DIR);
	}

	/** A full backup of one account (its journal and state, plus the profile journal). Returns the file. */
	public static Filepath journal(ProfileStore profile, String hash, String reason) throws IOException
	{
		return write(dir(profile), hash + "-" + reason + "-" + profile.options().now() + ".jsonl.gz",
			profile.options().isFsync(), o -> BackupService.backup(profile, Collections.singletonList(hash), o));
	}

	/** A compressed copy of a v1 file as it is now. Returns the copy, or null without a file. */
	public static Filepath v1File(ProfileStore profile, String hash, Filepath v1, String reason) throws IOException
	{
		if (v1 == null || !v1.exists())
		{
			return null;
		}
		return compress(v1, dir(profile), hash + V1 + reason + "-" + profile.options().now() + ".json.gz",
			profile.options().isFsync());
	}

	/** The copies of an account's v1 files, newest first. */
	public static List<Filepath> v1Copies(ProfileStore profile, String hash) throws IOException
	{
		List<Filepath> out = new ArrayList<>(list(profile, hash));
		out.removeIf(f -> !f.getFileName().startsWith(hash + V1));
		return out;
	}

	/** A compressed copy of a file (or of a compressed one) as it is now, in {@code dir} (created). Read it back before relying on it. */
	public static Filepath compress(Filepath file, Filepath dir, String name, boolean fsync) throws IOException
	{
		return write(dir, name, fsync, o ->
		{
			try (InputStream in = open(file))
			{
				AtomicFiles.copy(in, o);
			}
		});
	}

	/** An account's compressed copy of the v1 file with this SHA-256 (read back in full to tell), or null. */
	public static Filepath v1Copy(ProfileStore profile, String hash, String sha256) throws IOException
	{
		for (Filepath f : v1Copies(profile, hash))
		{
			if (sha256.equals(sha256(f)))
			{
				return f;
			}
		}
		return null;
	}

	/** SHA-256 of what a backup holds (uncompressed), or null when it can't be read to its end. */
	private static String sha256(Filepath file)
	{
		try (InputStream in = open(file))
		{
			return V1Converter.sha256(in);
		}
		catch (IOException e)
		{
			log.warn("the backup {} can't be read ({})", file.getFileName(), e.toString());
			return null;
		}
	}

	/** Automatic backups of an account, newest first. */
	public static List<Filepath> list(ProfileStore profile, String hash) throws IOException
	{
		List<Filepath> out = new ArrayList<>();
		Filepath d = dir(profile);
		if (!d.exists())
		{
			return out;
		}
		try (Stream<Filepath> s = Dirs.listing(d))
		{
			Iterator<Filepath> it = s.iterator();
			while (it.hasNext())
			{
				Filepath f = it.next();
				String name = f.getFileName();
				if (f.isFile() && name.startsWith(hash + "-") && !name.endsWith(AtomicFiles.TMP_SUFFIX))
				{
					out.add(f);
				}
			}
		}
		out.sort((a, b) -> Long.compare(stamp(b.getFileName()), stamp(a.getFileName())));
		return out;
	}

	/**
	 * Opens a backup for reading, gzip or plain (the restore takes either: automatic backups are compressed, manual
	 * ones aren't).
	 */
	public static InputStream open(Filepath file) throws IOException
	{
		InputStream in = new BufferedInputStream(file.openInputStream(), 1 << 16);
		try
		{
			in.mark(2);
			int b1 = in.read();
			int b2 = in.read();
			in.reset();
			return b1 == 0x1f && b2 == 0x8b ? new GZIPInputStream(in, 1 << 16) : in;
		}
		catch (IOException | RuntimeException e)
		{
			in.close(); // on Windows nobody could replace the file while it is open: 1.x couldn't save its own
			throw e;
		}
	}

	/**
	 * Keeps the newest {@link #KEEP} readable backups per account and kind and deletes the older ones (those of a restore
	 * once they are {@link #KEEP_BEFORE_RESTORE_MS} old). The ones that
	 * stay are read back in full first; one that can't be read doesn't count, so an older good one stays instead. Files
	 * are read only when there is something to delete. Any thread, in the client that writes the profile.
	 *
	 * @param mayDelete asked before each deletion (this client may have stopped writing the profile meanwhile)
	 * @return backups deleted
	 */
	public static int prune(ProfileStore profile, BooleanSupplier mayDelete) throws IOException
	{
		if (!dir(profile).exists())
		{
			return 0;
		}
		int deleted = 0;
		for (List<Filepath> same : byKind(profile, mayDelete).values())
		{
			if (same.size() <= KEEP)
			{
				continue;
			}
			same.sort((a, b) -> Long.compare(stamp(b.getFileName()), stamp(a.getFileName())));
			int good = 0;
			for (Filepath f : same)
			{
				if (good < KEEP)
				{
					good += readable(f) ? 1 : 0;
				}
				else if (!recentRestore(f, profile.options().now()) && mayDelete.getAsBoolean())
				{
					f.deleteIfExists();
					deleted++;
				}
			}
		}
		return deleted;
	}

	private static boolean recentRestore(Filepath f, long now)
	{
		String name = f.getFileName();
		return name.contains("-" + BEFORE_RESTORE + "-") && now - stamp(name) < KEEP_BEFORE_RESTORE_MS;
	}

	/** The backups that may be pruned, by {@code <hash>-<reason>}; temporary files a crash left are removed. */
	private static Map<String, List<Filepath>> byKind(ProfileStore profile, BooleanSupplier mayDelete) throws IOException
	{
		Map<String, List<Filepath>> kinds = new TreeMap<>();
		long now = System.currentTimeMillis();
		try (Stream<Filepath> s = Dirs.listing(dir(profile)))
		{
			Iterator<Filepath> it = s.iterator();
			while (it.hasNext())
			{
				Filepath f = it.next();
				if (!f.isFile())
				{
					continue;
				}
				String name = f.getFileName();
				Matcher m = NAME.matcher(name);
				if (m.matches())
				{
					if (!m.group(1).endsWith(V1 + V1_BACKUP))
					{
						kinds.computeIfAbsent(m.group(1), k -> new ArrayList<>()).add(f);
					}
				}
				else if (name.endsWith(AtomicFiles.TMP_SUFFIX)
					&& now - f.getLastModifiedTime().toMillis() > STALE_TMP_MS && mayDelete.getAsBoolean())
				{
					f.deleteIfExists();
				}
			}
		}
		return kinds;
	}

	/** True when a backup reads back to its end: a journal's stream checked line by line, a v1 copy's gzip checksum. */
	private static boolean readable(Filepath f)
	{
		if (!f.getFileName().endsWith(".jsonl.gz"))
		{
			return sha256(f) != null;
		}
		try
		{
			BackupService.inspect(() -> open(f));
			return true;
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("the backup {} can't be read ({})", f.getFileName(), e.toString());
			return false;
		}
	}

	private interface Body
	{
		void write(OutputStream out) throws IOException;
	}

	/**
	 * Written under a temporary name and flushed to disk before it takes its own: a backup that lets an original go must
	 * survive a power cut.
	 */
	private static Filepath write(Filepath d, String name, boolean fsync, Body body) throws IOException
	{
		d.createDirectories();
		Filepath out = d.joinSegment(name);
		Filepath tmp = d.joinSegment(name + AtomicFiles.TMP_SUFFIX);
		boolean done = false;
		try
		{
			try (FileChannel ch = tmp.openFileChannel(StandardOpenOption.CREATE, StandardOpenOption.WRITE,
				StandardOpenOption.TRUNCATE_EXISTING);
				GZIPOutputStream o = new GZIPOutputStream(Channels.newOutputStream(ch), 1 << 16))
			{
				body.write(o);
				o.finish();
				if (fsync)
				{
					ch.force(true);
				}
			}
			AtomicFiles.replace(tmp, out);
			done = true;
			return out;
		}
		finally
		{
			if (!done)
			{
				tmp.deleteIfExists();
			}
		}
	}

	/** The time stamp in a backup name ({@code …-<ms>.json[l].gz}), 0 if none. */
	public static long stamp(String name)
	{
		int dot = name.indexOf('.');
		int dash = name.lastIndexOf('-', dot < 0 ? name.length() : dot);
		try
		{
			return Long.parseLong(name.substring(dash + 1, dot < 0 ? name.length() : dot));
		}
		catch (RuntimeException e)
		{
			return 0;
		}
	}
}
