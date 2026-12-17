package com.flippingutilities.v2.storage.export;

import com.flippingutilities.v2.storage.Dirs;
import com.flippingutilities.v2.storage.ProfileStore;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * Automatic backups taken before anything that replaces history (review M14): the upgrade of a v1 file (a copy of
 * the file 1.x just saved), "Redo setup", a restore, applying deletions 1.x made. They go to
 * {@code accounts/.backups/} (a dot folder: never mistaken for an account), gzip-compressed, the last {@link #KEEP}
 * per account and kind; a backup is restorable from the Data screen like a manual one.
 * <p>
 * File names: {@code <hash>-<reason>-<ms>.jsonl.gz} (a {@link BackupService} stream) and
 * {@code <hash>-v1-<reason>-<ms>.json.gz} (a v1 file copy).
 */
@Slf4j
public final class RollingBackups
{
	public static final String DIR = ".backups";
	public static final int KEEP = 5;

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
		String prefix = hash + "-" + reason + "-";
		Filepath out = target(profile, prefix + profile.options().now() + ".jsonl.gz");
		Filepath tmp = out.getParent().joinSegment(out.getFileName() + ".tmp");
		try (OutputStream o = new GZIPOutputStream(tmp.openOutputStream(), 1 << 16))
		{
			BackupService.backup(profile, Collections.singletonList(hash), o);
		}
		tmp.moveTo(out, StandardCopyOption.REPLACE_EXISTING);
		prune(profile, prefix);
		return out;
	}

	/** A compressed copy of a v1 file, before 2.0 starts rewriting it. Returns the copy, or null without a file. */
	public static Filepath v1File(ProfileStore profile, String hash, Filepath v1, String reason) throws IOException
	{
		if (v1 == null || !v1.exists())
		{
			return null;
		}
		String prefix = hash + "-v1-" + reason + "-";
		Filepath out = target(profile, prefix + profile.options().now() + ".json.gz");
		Filepath tmp = out.getParent().joinSegment(out.getFileName() + ".tmp");
		try (InputStream in = v1.openInputStream(); OutputStream o = new GZIPOutputStream(tmp.openOutputStream(), 1 << 16))
		{
			byte[] buf = new byte[1 << 16];
			int n;
			while ((n = in.read(buf)) > 0)
			{
				o.write(buf, 0, n);
			}
		}
		tmp.moveTo(out, StandardCopyOption.REPLACE_EXISTING);
		prune(profile, prefix);
		return out;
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
				if (f.isFile() && name.startsWith(hash + "-") && !name.endsWith(".tmp"))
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
		in.mark(2);
		int b1 = in.read();
		int b2 = in.read();
		in.reset();
		return b1 == 0x1f && b2 == 0x8b ? new GZIPInputStream(in, 1 << 16) : in;
	}

	private static Filepath target(ProfileStore profile, String name) throws IOException
	{
		Filepath d = dir(profile);
		d.createDirectories();
		return d.joinSegment(name);
	}

	/** Keeps the newest {@link #KEEP} files starting with {@code prefix}. */
	private static void prune(ProfileStore profile, String prefix) throws IOException
	{
		List<Filepath> same = new ArrayList<>();
		try (Stream<Filepath> s = Dirs.listing(dir(profile)))
		{
			Iterator<Filepath> it = s.iterator();
			while (it.hasNext())
			{
				Filepath f = it.next();
				String rest = f.getFileName().startsWith(prefix) ? f.getFileName().substring(prefix.length()) : null;
				// the reason must match exactly: "<ms>.<ext>" follows the prefix
				if (f.isFile() && rest != null && rest.matches("\\d+\\.json(l)?\\.gz"))
				{
					same.add(f);
				}
			}
		}
		same.sort((a, b) -> Long.compare(stamp(b.getFileName()), stamp(a.getFileName())));
		for (int i = KEEP; i < same.size(); i++)
		{
			try
			{
				same.get(i).delete();
			}
			catch (IOException e)
			{
				log.debug("couldn't remove the old backup {}", same.get(i), e);
			}
		}
	}

	/** The time stamp in a backup name ({@code …-<ms>.json[l].gz}), 0 if none. */
	static long stamp(String name)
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
