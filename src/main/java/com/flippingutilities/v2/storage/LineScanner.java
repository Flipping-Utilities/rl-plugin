package com.flippingutilities.v2.storage;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Splits a byte stream into {@code \n}-terminated lines and reports each line's byte offset. A last segment without
 * a newline is reported separately (a torn tail, or another process's append still in flight). Empty lines are
 * skipped. Decoding is UTF-8; a {@code \r} before the newline is dropped.
 */
public final class LineScanner
{
	public interface Visitor
	{
		/**
		 * @param offset byte offset of the line's first byte, counted from the stream start plus {@code base}
		 * @param length bytes of the line including its newline
		 */
		void line(long offset, int length, String text) throws IOException;
	}

	private LineScanner()
	{
	}

	/**
	 * @return the number of bytes after the last newline (0 when the stream ends with a newline or is empty)
	 */
	public static long scan(InputStream in, long base, Visitor visitor) throws IOException
	{
		byte[] buf = new byte[1 << 16];
		ByteArrayOutputStream cur = new ByteArrayOutputStream(512);
		long pos = base;
		long lineStart = base;
		int n;
		while ((n = in.read(buf)) > 0)
		{
			int start = 0;
			for (int i = 0; i < n; i++)
			{
				if (buf[i] == '\n')
				{
					cur.write(buf, start, i - start);
					long len = pos + i + 1 - lineStart;
					emit(cur, lineStart, (int) len, visitor);
					cur.reset();
					start = i + 1;
					lineStart = pos + i + 1;
				}
			}
			cur.write(buf, start, n - start);
			pos += n;
		}
		return cur.size();
	}

	private static void emit(ByteArrayOutputStream cur, long offset, int len, Visitor visitor) throws IOException
	{
		byte[] b = cur.toByteArray();
		int end = b.length;
		if (end > 0 && b[end - 1] == '\r')
		{
			end--;
		}
		if (end == 0)
		{
			return;
		}
		visitor.line(offset, len, new String(b, 0, end, StandardCharsets.UTF_8));
	}
}
