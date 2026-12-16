package com.flippingutilities.v2.storage;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import net.runelite.client.util.Filepath;

/**
 * Whole-file writes: a temporary file in the same directory, fsync, then an atomic replace. A crash leaves either
 * the old file or the new one, plus at worst a {@code *.tmp} file that {@link AccountStore} removes on open.
 */
public final class AtomicFiles
{
	public static final String TMP_SUFFIX = ".tmp";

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
		Filepath tmp = dir.joinSegment(name + TMP_SUFFIX);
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

	/** How long {@link #moveDirectory} retries. */
	public static final long MOVE_DIRECTORY_RETRY_MS = 3_000;

	/**
	 * Renames a folder, retrying for {@link #MOVE_DIRECTORY_RETRY_MS}: Windows refuses to rename a folder while any
	 * process (another RuneLite client closing it, an antivirus or indexer scan) has a file inside open (review N1).
	 */
	public static void moveDirectory(Filepath from, Filepath to, java.nio.file.CopyOption... options) throws IOException
	{
		long deadline = System.nanoTime() + MOVE_DIRECTORY_RETRY_MS * 1_000_000;
		long pause = 25;
		while (true)
		{
			try
			{
				from.moveTo(to, options);
				return;
			}
			catch (java.nio.file.NoSuchFileException | java.nio.file.FileAlreadyExistsException e)
			{
				throw e;
			}
			catch (IOException e)
			{
				if (System.nanoTime() > deadline)
				{
					throw e;
				}
				sleepQuietly(pause);
				pause = Math.min(200, pause * 2);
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
		java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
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
