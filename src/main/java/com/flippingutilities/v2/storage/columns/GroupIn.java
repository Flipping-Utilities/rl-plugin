package com.flippingutilities.v2.storage.columns;

import com.flippingutilities.v2.model.WireEnum;
import com.flippingutilities.v2.storage.JournalLines;
import java.util.function.Function;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/** A row group being read: its columns, each inflated at its first use only, its texts and ids. */
final class GroupIn
{
	/** Deflate can't shrink more than this many times (1032): a larger size is damage, and isn't allocated. */
	private static final int MAX_DEFLATE = 1040;

	private final byte[] file;
	private final int[] start = new int[Column.values().length];
	private final int[] size = new int[start.length];
	private final int[] stored = new int[start.length];
	private final ColumnIn[] columns = new ColumnIn[start.length];
	final String[] texts;
	private final int idCount;
	private Ids.In ids;
	private Facts facts;

	private final int factRows;
	private final Inflater inflater;

	/**
	 * @param in       at the column table, followed by the columns
	 * @param factRows trade, fill and movement rows of the group
	 * @param inflater shared by the groups of a read (making one takes longer than most columns)
	 */
	GroupIn(ColumnIn in, String[] texts, int idCount, int factRows, Inflater inflater)
	{
		this.factRows = factRows;
		this.inflater = inflater;
		this.file = in.b;
		this.texts = texts;
		this.idCount = idCount;
		for (int i = 0; i < start.length; i++)
		{
			size[i] = in.size();
			stored[i] = size[i] == 0 ? 0 : in.size();
			if (stored[i] > size[i] || size[i] > (long) stored[i] * MAX_DEFLATE + MAX_DEFLATE)
			{
				throw new IndexOutOfBoundsException("a column of " + stored[i] + " bytes holding " + size[i]);
			}
		}
		int at = in.p;
		for (int i = 0; i < start.length; i++)
		{
			start[i] = at;
			at += stored[i];
			if (at < start[i] || at > file.length)
			{
				throw new IndexOutOfBoundsException("columns past the end of the file");
			}
		}
		if (idCount > size[Column.ID.ordinal()])
		{
			throw new IndexOutOfBoundsException(idCount + " ids");
		}
	}

	ColumnIn at(Column c)
	{
		int i = c.ordinal();
		ColumnIn in = columns[i];
		if (in == null)
		{
			in = size[i] == stored[i] ? new ColumnIn(file, start[i]) : new ColumnIn(inflate(i), 0);
			columns[i] = in;
		}
		return in;
	}

	private byte[] inflate(int i)
	{
		byte[] out = new byte[size[i]];
		try
		{
			inflater.reset();
			inflater.setInput(file, start[i], stored[i]);
			int n = 0;
			while (n < out.length)
			{
				int more = inflater.inflate(out, n, out.length - n);
				if (more == 0)
				{
					throw new IllegalStateException("column " + i + " ends early");
				}
				n += more;
			}
			return out;
		}
		catch (DataFormatException e)
		{
			throw new IllegalStateException("column " + i + " doesn't inflate", e);
		}
	}

	Ids.In ids()
	{
		if (ids == null)
		{
			ids = new Ids.In(this, idCount);
		}
		return ids;
	}

	Facts facts()
	{
		if (facts == null)
		{
			facts = new Facts(idCount, factRows / 2 + 16);
		}
		return facts;
	}

	String text(ColumnIn column)
	{
		return texts[column.size()];
	}

	/** A value that this build doesn't know: the row was written by a newer one. */
	static final class UnknownValue extends RuntimeException
	{
		UnknownValue(String wire)
		{
			super("unknown value '" + wire + "'", null, false, false);
		}
	}

	/** A wire name of the row being read that this build doesn't know. */
	private String unknown;

	/** The value the wire name with this number stands for; {@link #known} refuses the row when there is none. */
	<E extends WireEnum> E en(int text, Function<String, E> fromWire)
	{
		E v = fromWire.apply(texts[text]);
		if (v == null)
		{
			unknown = texts[text];
		}
		return v;
	}

	/** The row, once all of it was read (a row cut short would leave its columns out of step). */
	JournalLines.Decoded known(JournalLines.Decoded row)
	{
		if (unknown != null)
		{
			UnknownValue e = new UnknownValue(unknown);
			unknown = null;
			throw e;
		}
		return row;
	}
}
