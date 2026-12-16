package com.flippingutilities.v2.storage;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.zip.CRC32;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import net.runelite.client.util.Filepath;

/**
 * Sealed months are gzip files made of independent members of ~64 KiB of whole lines each. Concatenated members are
 * a valid gzip stream (any gzip tool and {@link GZIPInputStream} read the whole file), and the block table kept in
 * {@code index.json} lets one item's lines be read by decompressing only the blocks that hold them.
 */
public final class BlockGzip
{
	public static final int BLOCK_SIZE = 64 * 1024;

	private BlockGzip()
	{
	}

	/** Writes lines into gzip members of about {@link #BLOCK_SIZE} uncompressed bytes. */
	public static final class Writer
	{
		private final OutputStream out;
		private final ByteArrayOutputStream block = new ByteArrayOutputStream(BLOCK_SIZE + 4096);
		private final List<long[]> blocks = new ArrayList<>();
		private final CRC32 crc = new CRC32();
		private long uncompressed;
		private long compressed;
		private long lines;

		public Writer(OutputStream out)
		{
			this.out = out;
		}

		/** @return the uncompressed offset of the line */
		public long line(String text) throws IOException
		{
			byte[] b = (text + "\n").getBytes(StandardCharsets.UTF_8);
			if (block.size() > 0 && block.size() + b.length > BLOCK_SIZE)
			{
				flushBlock();
			}
			long offset = uncompressed + block.size();
			block.write(b);
			crc.update(b);
			lines++;
			return offset;
		}

		private void flushBlock() throws IOException
		{
			if (block.size() == 0)
			{
				return;
			}
			ByteArrayOutputStream gz = new ByteArrayOutputStream(block.size() / 3 + 64);
			try (GZIPOutputStream g = new GZIPOutputStream(gz, 8192))
			{
				block.writeTo(g);
			}
			blocks.add(new long[]{uncompressed, compressed});
			gz.writeTo(out);
			uncompressed += block.size();
			compressed += gz.size();
			block.reset();
		}

		/**
		 * Writes whole lines verbatim (every byte, including empty lines), cutting blocks at newlines. The range must
		 * end with a newline.
		 */
		public void raw(byte[] data, int off, int len) throws IOException
		{
			int end = off + len;
			int lineStart = off;
			for (int i = off; i < end; i++)
			{
				if (data[i] != '\n')
				{
					continue;
				}
				int n = i + 1 - lineStart;
				if (block.size() > 0 && block.size() + n > BLOCK_SIZE)
				{
					flushBlock();
				}
				block.write(data, lineStart, n);
				crc.update(data, lineStart, n);
				lines++;
				lineStart = i + 1;
			}
			if (lineStart != end)
			{
				throw new IOException("raw data must end with a newline");
			}
		}

		/** Flushes the last block. Doesn't close the stream. */
		public void finish() throws IOException
		{
			flushBlock();
			out.flush();
		}

		/** Block table: {@code [uncompressedStart, compressedStart]} per member. */
		public List<long[]> blocks()
		{
			return blocks;
		}

		public long uncompressedBytes()
		{
			return uncompressed;
		}

		public long compressedBytes()
		{
			return compressed;
		}

		public long lines()
		{
			return lines;
		}

		public long crc()
		{
			return crc.getValue();
		}
	}

	/**
	 * Reads the lines starting at the given uncompressed offsets, decompressing only the blocks that hold them.
	 *
	 * @param blocks the file's block table, ascending
	 * @param offsets uncompressed line offsets, ascending
	 * @return the lines, in the order of {@code offsets} (without newlines)
	 */
	public static List<String> readLinesAt(Filepath file, List<long[]> blocks, long[] offsets) throws IOException
	{
		List<String> result = new ArrayList<>(offsets.length);
		if (offsets.length == 0)
		{
			return result;
		}
		NavigableMap<Long, Integer> byStart = new TreeMap<>();
		for (int i = 0; i < blocks.size(); i++)
		{
			byStart.put(blocks.get(i)[0], i);
		}
		try (FileChannel ch = file.openFileChannel(StandardOpenOption.READ))
		{
			long size = ch.size();
			int loadedBlock = -1;
			byte[] data = null;
			for (long off : offsets)
			{
				Long key = byStart.floorKey(off);
				if (key == null)
				{
					throw new IOException("offset " + off + " before the first block");
				}
				int bi = byStart.get(key);
				if (bi != loadedBlock)
				{
					long c0 = blocks.get(bi)[1];
					long c1 = bi + 1 < blocks.size() ? blocks.get(bi + 1)[1] : size;
					ByteBuffer buf = ByteBuffer.allocate((int) (c1 - c0));
					while (buf.hasRemaining())
					{
						if (ch.read(buf, c0 + buf.position()) < 0)
						{
							throw new IOException("sealed month shorter than its block table");
						}
					}
					try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(buf.array())))
					{
						data = AtomicFiles.readAll(in);
					}
					loadedBlock = bi;
				}
				int start = (int) (off - key);
				int end = start;
				while (end < data.length && data[end] != '\n')
				{
					end++;
				}
				if (start >= data.length || end >= data.length)
				{
					throw new IOException("offset " + off + " isn't a line start in its block");
				}
				int textEnd = end > start && data[end - 1] == '\r' ? end - 1 : end;
				result.add(new String(data, start, textEnd - start, StandardCharsets.UTF_8));
			}
		}
		return result;
	}
}
