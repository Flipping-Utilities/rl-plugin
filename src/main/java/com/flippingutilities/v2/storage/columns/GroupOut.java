package com.flippingutilities.v2.storage.columns;

import java.util.Arrays;
import java.util.zip.Deflater;

/** A row group being written: its columns, texts, ids and what its rows said so far. */
final class GroupOut
{
	private final ColumnOut[] columns = new ColumnOut[Column.values().length];
	final Texts.Out texts = new Texts.Out();
	final Ids.Out ids;
	final Facts facts = new Facts(1024, 1024);

	GroupOut()
	{
		for (int i = 0; i < columns.length; i++)
		{
			columns[i] = new ColumnOut();
		}
		ids = new Ids.Out(this);
	}

	ColumnOut at(Column c)
	{
		return columns[c.ordinal()];
	}

	/** Writes a use of a trade's or transaction's id, with room for it in {@link #facts}. */
	int id(Column c, String id)
	{
		int number = ids.use(at(c), id);
		facts.reserve(number);
		return number;
	}

	void text(Column c, String s)
	{
		at(c).count(texts.number(s));
	}

	/** Appends the column table and the columns, each deflated on its own when that makes it smaller. */
	void writeColumns(ColumnOut out)
	{
		byte[][] stored = new byte[columns.length][];
		Deflater deflater = new Deflater(Deflater.BEST_COMPRESSION, true);
		try
		{
			for (int i = 0; i < columns.length; i++)
			{
				byte[] raw = columns[i].toBytes();
				byte[] small = deflate(deflater, raw);
				stored[i] = small == null ? raw : small;
				out.count(raw.length);
				if (raw.length > 0)
				{
					out.count(stored[i].length);
				}
			}
		}
		finally
		{
			deflater.end();
		}
		for (byte[] b : stored)
		{
			out.bytes(b);
		}
	}

	/** Null when it doesn't get smaller (stored as it is then: the reader tells by the size). */
	private static byte[] deflate(Deflater deflater, byte[] raw)
	{
		if (raw.length == 0)
		{
			return null;
		}
		deflater.reset();
		deflater.setInput(raw);
		deflater.finish();
		byte[] out = new byte[raw.length];
		int n = deflater.deflate(out);
		return deflater.finished() && n < raw.length ? Arrays.copyOf(out, n) : null;
	}
}
