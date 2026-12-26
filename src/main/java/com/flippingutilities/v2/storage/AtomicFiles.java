package com.flippingutilities.v2.storage;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * Whole-file writes: a temporary file in the same directory, fsync, then an atomic replace. A crash leaves either
 * the old file or the new one, plus at worst a {@code *.tmp} file that {@link AccountStore} removes on open.
 */
@Slf4j
public final class AtomicFiles
{
	private static final boolean WINDOWS = java.io.File.separatorChar == '\\';
	public static final String TMP_SUFFIX = ".tmp";
	/** Tests only: a file it accepts isn't written, the way a held one refuses it on Windows. */
	static volatile java.util.function.Predicate<Filepath> refuse;

	private AtomicFiles()
	{
	}

	public static void write(Filepath dir, String name, byte[] data) throws IOException
	{
		write(dir, name, data, true);
	}

	/**
	 * @param durable fsync the temporary file before the replace. Without it the replace is still atomic and survives a
	 * crash of the process (the bytes are in the OS cache), but a power loss may leave the previous version, or a file
	 * that doesn't parse: only for files rebuilt or reconciled on start (slots.json).
	 */
	public static void write(Filepath dir, String name, byte[] data, boolean durable) throws IOException
	{
		Filepath target = dir.joinSegment(name);
		// a name of its own per write: two writers of one file (a player closing while the next one starts) never share
		// a temporary file, and a recovery never mistakes another write's for its own
		Filepath tmp = dir.joinSegment(name + "." + Long.toHexString(java.util.concurrent.ThreadLocalRandom.current()
			.nextLong() & Long.MAX_VALUE) + TMP_SUFFIX);
		try (FileChannel ch = tmp.openFileChannel(StandardOpenOption.CREATE, StandardOpenOption.WRITE,
			StandardOpenOption.TRUNCATE_EXISTING))
		{
			writeFully(ch, ByteBuffer.wrap(data));
			if (durable)
			{
				ch.force(true);
			}
		}
		catch (IOException e)
		{
			tmp.deleteIfExists();
			throw e;
		}
		replace(tmp, target);
	}

	public static void writeString(Filepath dir, String name, String text) throws IOException
	{
		write(dir, name, text.getBytes(StandardCharsets.UTF_8));
	}

	public static void replace(Filepath tmp, Filepath target) throws IOException
	{
		IOException last = null;
		java.util.function.Predicate<Filepath> r = refuse;
		if (r != null && r.test(target))
		{
			tmp.deleteIfExists();
			throw new java.nio.file.AccessDeniedException(target.toString(), null, "refused by test");
		}
		// Windows refuses a replace while another process has the target open without delete sharing; retry briefly
		for (int attempt = 0; attempt < 20; attempt++)
		{
			try
			{
				try
				{
					tmp.moveTo(target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
				}
				catch (AtomicMoveNotSupportedException e)
				{
					tmp.moveTo(target, StandardCopyOption.REPLACE_EXISTING);
				}
				return;
			}
			catch (IOException e)
			{
				last = e;
				sleepQuietly(25);
			}
		}
		tmp.deleteIfExists();
		throw last;
	}

	/**
	 * Makes sure on disk what was just renamed or created in the folder: on Linux and macOS a file's own fsync doesn't cover
	 * its name. Windows has no such call and keeps the order itself.
	 */
	public static void syncFolder(Filepath dir)
	{
		if (WINDOWS)
		{
			return;
		}
		try (FileChannel ch = dir.openFileChannel(StandardOpenOption.READ))
		{
			ch.force(true);
		}
		catch (IOException e)
		{
			log.debug("couldn't sync the folder {}", dir, e); // some file systems refuse: as before
		}
	}

	/**
	 * Deletes a file, retried while another program holds it (an antivirus reads what was just written).
	 *
	 * @return whether it is gone
	 */
	static boolean delete(Filepath f)
	{
		for (int attempt = 0; ; attempt++)
		{
			try
			{
				f.deleteIfExists();
				return true;
			}
			catch (IOException e)
			{
				if (attempt == 20)
				{
					log.warn("{} is held by another program and couldn't be deleted", f.getFileName(), e);
					return false;
				}
				sleepQuietly(25);
			}
		}
	}

	public static byte[] read(Filepath file) throws IOException
	{
		try (InputStream in = file.openInputStream())
		{
			return readAll(in);
		}
	}

	public static byte[] readAll(InputStream in) throws IOException
	{
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		byte[] buf = new byte[1 << 16];
		int n;
		while ((n = in.read(buf)) > 0)
		{
			out.write(buf, 0, n);
		}
		return out.toByteArray();
	}

	public static void copy(InputStream in, OutputStream out) throws IOException
	{
		byte[] buf = new byte[1 << 16];
		int n;
		while ((n = in.read(buf)) > 0)
		{
			out.write(buf, 0, n);
		}
	}

	/** Compresses a whole file ({@code .gz}). */
	public static byte[] gzip(byte[] data)
	{
		ByteArrayOutputStream out = new ByteArrayOutputStream(data.length / 4 + 64);
		try (GZIPOutputStream gz = new GZIPOutputStream(out, 1 << 13))
		{
			gz.write(data);
		}
		catch (IOException e)
		{
			throw new UncheckedIOException(e); // memory only
		}
		return out.toByteArray();
	}

	/** @throws IOException when it isn't whole */
	public static byte[] gunzip(byte[] data) throws IOException
	{
		try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(data), 1 << 13))
		{
			return readAll(in);
		}
	}

	static void writeFully(FileChannel ch, ByteBuffer buf) throws IOException
	{
		while (buf.hasRemaining())
		{
			ch.write(buf);
		}
	}

	static void sleepQuietly(long ms)
	{
		try
		{
			Thread.sleep(ms);
		}
		catch (InterruptedException e)
		{
			Thread.currentThread().interrupt();
		}
	}
}
