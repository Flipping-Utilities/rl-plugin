package com.flippingutilities.v2.storage.columns;

/**
 * Lines kept as they are, byte for byte: every kind without columns, records with a rare field, unknown kinds and lines
 * nothing can read. Only the uuids are taken out (they are stored once per row group). A row says how many ids the other
 * rows brought since the last one, so that text rows can be read alone (the choices of an old month).
 */
final class TextColumns
{
	private final GroupOut g;
	/** Ids there were after the last text row with ids. */
	private int idsThen;

	TextColumns(GroupOut g)
	{
		this.g = g;
	}

	/** @param b the line's bytes {@code [from, to)}, without its newline */
	void write(byte[] b, int from, int to, int[] items)
	{
		ColumnOut itemColumn = g.at(Column.TEXT_ITEMS);
		itemColumn.count(items.length);
		int previous = 0;
		for (int i : items)
		{
			itemColumn.num((long) i - previous);
			previous = i;
		}
		ColumnOut uses = new ColumnOut();
		int n = 0;
		int before = g.ids.size();
		int literal = from;
		for (int i = from; i + Uuids.TEXT <= to; )
		{
			if (!Uuids.at(b, i, to))
			{
				i++;
				continue;
			}
			g.at(Column.TEXT_LENGTHS).count(i - literal);
			g.at(Column.TEXT).bytes(b, literal, i - literal);
			g.ids.use(uses, ascii(b, i));
			n++;
			i += Uuids.TEXT;
			literal = i;
		}
		g.at(Column.TEXT_LENGTHS).count(to - literal);
		g.at(Column.TEXT).bytes(b, literal, to - literal);
		ColumnOut ids = g.at(Column.TEXT_IDS);
		ids.count(n);
		if (n > 0)
		{
			ids.count(before - idsThen);
			ids.bytes(uses.toBytes());
			idsThen = g.ids.size();
			g.facts.reserve(idsThen);
		}
	}

	@SuppressWarnings("deprecation")
	private static String ascii(byte[] b, int at)
	{
		return new String(b, 0, at, Uuids.TEXT);
	}

	/** Reads the text rows in order. */
	static final class In
	{
		private static final int[] NO_ITEMS = new int[0];

		private final GroupIn g;
		private final ColumnIn itemColumn;
		private final ColumnIn ids;
		private final ColumnIn lengths;
		/** Where the row's bytes start in {@link Column#TEXT}, which is only decompressed for a wanted row. */
		private int at;
		private int idsThen;
		/** The row being read: its items and ids. */
		int[] items;
		private int[] numbers = new int[4];
		private int idCount;

		In(GroupIn g)
		{
			this.g = g;
			this.itemColumn = g.at(Column.TEXT_ITEMS);
			this.ids = g.at(Column.TEXT_IDS);
			this.lengths = g.at(Column.TEXT_LENGTHS);
		}

		/** Starts the next row: its {@link #items} are known. {@link #line} or {@link #skip} must follow. */
		void next()
		{
			int n = itemColumn.sizeOfRest();
			items = n == 0 ? NO_ITEMS : new int[n];
			long previous = 0;
			for (int i = 0; i < n; i++)
			{
				previous += itemColumn.num();
				items[i] = (int) previous;
			}
			idCount = ids.sizeOfRest();
			if (idCount == 0)
			{
				return;
			}
			g.ids().met(idsThen + ids.size());
			if (idCount > numbers.length)
			{
				numbers = new int[idCount];
			}
			for (int i = 0; i < idCount; i++)
			{
				numbers[i] = g.ids().use(ids);
			}
			idsThen = g.ids().met();
		}

		void skip()
		{
			for (int i = 0; i <= idCount; i++)
			{
				at += lengths.size();
			}
		}

		/** The row's line, without its newline. */
		byte[] line(int length)
		{
			ColumnIn text = g.at(Column.TEXT);
			byte[] out = new byte[length];
			int k = 0;
			for (int i = 0; i <= idCount; i++)
			{
				int n = lengths.size();
				System.arraycopy(text.b, text.p + at, out, k, n);
				at += n;
				k += n;
				if (i < idCount)
				{
					k = Uuids.copy(g.ids().text(numbers[i]), out, k);
				}
			}
			if (k != length)
			{
				throw new IllegalStateException("a text row of " + k + " bytes instead of " + length);
			}
			return out;
		}
	}
}
