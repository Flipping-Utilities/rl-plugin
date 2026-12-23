package com.flippingutilities.v2.storage.columns;

import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.storage.JournalLines;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.TreeSet;
import java.util.zip.Inflater;

/**
 * A few thousand consecutive lines of a month as columns, readable without the rest of the file.
 *
 * <pre>
 * header   row count, then rows per class (facts, choices, results, not understood); the items its lines concern, sorted; its texts;
 *          its id count; per column: size, then size as stored (left out for an empty column; equal: not deflated)
 * columns  one after the other, in {@link Column}'s order
 * </pre>
 */
final class RowGroup
{
	/** Lines per group: larger is smaller on disk, but damage costs a whole group and an item read decodes more. */
	static final int ROWS = 4096;

	/** What a line with a value this build doesn't know reads as (not a record: counted like any unreadable line). */
	private static final byte[] UNREADABLE = {'{', '}'};

	private RowGroup()
	{
	}

	/** Takes lines in order and gives them back as the bytes of a group. */
	static final class Writer
	{
		private final boolean textOnly;
		private final GroupOut g = new GroupOut();
		private final TradeColumns trades = new TradeColumns(g);
		private final FillColumns fills = new FillColumns(g);
		private final TransactionColumns transactions = new TransactionColumns(g);
		private final TextColumns texts = new TextColumns(g);
		private final TreeSet<Integer> items = new TreeSet<>();
		private final int[] classes = new int[4];
		private int rows;

		/** @param textOnly keep every line as text: the way out if columns ever don't give a line back */
		Writer(boolean textOnly)
		{
			this.textOnly = textOnly;
		}

		/**
		 * @param b the line's bytes {@code [from, to)}, its newline included
		 * @param d the line decoded, with the items reads file it under (null when it doesn't decode)
		 */
		void add(byte[] b, int from, int to, JournalLines.Decoded d)
		{
			LedgerRecord r = d == null ? null : d.record;
			int[] lineItems = d == null ? new int[0] : d.items;
			rows++;
			for (int i : lineItems)
			{
				items.add(i);
			}
			g.at(Column.LENGTH).count(to - from);
			int kind = isEmpty(b, from, to - 1) ? RowKind.TEXT_RESULT : textOnly ? RowKind.textKind(r) : kind(d, b, from, to - 1);
			classes[kind == RowKind.TEXT_NOT_UNDERSTOOD ? 3 : Integer.numberOfTrailingZeros(RowKind.classOf(r))]++;
			g.at(Column.KIND).raw(kind);
			switch (kind)
			{
				case RowKind.TRADE:
					trades.write((TradeRecord) r, d.arrivedAt, d.remote);
					break;
				case RowKind.FILL:
					fills.write((FillRecord) r, d.arrivedAt, d.remote);
					break;
				case RowKind.TX:
					transactions.write((TransactionRecord) r, d.arrivedAt, lineItems, untagged, d.remote);
					break;
				default:
					texts.write(b, from, to - 1, lineItems);
			}
		}

		/** A line no build will ever make anything of. */
		private static boolean isEmpty(byte[] b, int from, int to)
		{
			return from == to || (from + 1 == to && b[from] == '\r');
		}

		/** Set by {@link #kind} for a transaction whose line doesn't name its items. */
		private boolean untagged;

		/** Columns only for a line they give back exactly: the record's own encoding is the line. */
		private int kind(JournalLines.Decoded d, byte[] b, int from, int to)
		{
			LedgerRecord r = d == null ? null : d.record;
			untagged = false;
			if (r instanceof TradeRecord && TradeColumns.fits((TradeRecord) r) && encodes(d, null, b, from, to))
			{
				return RowKind.TRADE;
			}
			if (r instanceof FillRecord && FillColumns.fits((FillRecord) r) && encodes(d, null, b, from, to))
			{
				return RowKind.FILL;
			}
			if (r instanceof TransactionRecord && TransactionColumns.fits((TransactionRecord) r))
			{
				if (encodes(d, d.items, b, from, to))
				{
					return RowKind.TX;
				}
				untagged = encodes(d, null, b, from, to);
				return untagged ? RowKind.TX : RowKind.TEXT_RESULT;
			}
			return RowKind.textKind(r);
		}

		private static boolean encodes(JournalLines.Decoded d, int[] items, byte[] b, int from, int to)
		{
			byte[] line = JournalLines.encode(d.record, d.arrivedAt, items, d.remote).getBytes(StandardCharsets.UTF_8);
			return java.util.Arrays.equals(line, 0, line.length, b, from, to);
		}

		int rows()
		{
			return rows;
		}

		byte[] finish()
		{
			ColumnOut out = new ColumnOut();
			out.count(rows);
			for (int n : classes)
			{
				out.count(n);
			}
			out.count(items.size());
			int previous = 0;
			for (int i : items)
			{
				out.num((long) i - previous);
				previous = i;
			}
			g.texts.writeTo(out);
			out.count(g.ids.size());
			g.writeColumns(out);
			return out.toBytes();
		}
	}

	/** Receives the rows a filter wants. */
	interface Sink
	{
		/**
		 * @param offset of the line in the month's stream
		 * @param d      the row's record, null for a line kept as text (which the store decodes itself)
		 * @param text   the line without its newline: always for a line kept as text, else only when the filter asked for it
		 * @param items  what a line kept as text is filed under; null when the line wasn't understood then: whoever decodes it
		 *               now tells whether the read wants it
		 */
		void row(long offset, int length, JournalLines.Decoded d, byte[] text, int[] items) throws IOException;
	}

	/** Reads the rows of the group at {@code file[from...]}, whose first line starts at {@code offset}. */
	static void read(byte[] file, int from, long offset, RowFilter filter, Inflater inflater, Sink sink, MonthFile.Damage damage)
		throws IOException
	{
		ColumnIn in = new ColumnIn(file, from);
		int rows = in.size();
		int facts = in.size();
		int present = (facts > 0 ? RowKind.FACTS : 0) | (in.size() > 0 ? RowKind.CHOICES : 0) | (in.size() > 0 ? RowKind.RESULTS : 0);
		boolean notUnderstood = in.size() > 0;
		int[] items = new int[in.sizeOfRest()];
		long previous = 0;
		for (int i = 0; i < items.length; i++)
		{
			previous += in.num();
			items[i] = (int) previous;
		}
		boolean wanted = (present & filter.classes) != 0 && filter.wantsAny(items);
		if (!wanted && !notUnderstood)
		{
			return;
		}
		String[] texts = Texts.read(in);
		GroupIn g = new GroupIn(in, texts, in.size(), facts, inflater);
		if (!wanted || (filter.classes & ~RowKind.CHOICES) == 0)
		{
			readTextOnly(g, rows, offset, filter, sink);
		}
		else
		{
			readAll(g, rows, offset, filter, sink, damage);
		}
	}

	/** Choices are never columns: the others are passed over by their length. */
	private static void readTextOnly(GroupIn g, int rows, long offset, RowFilter filter, Sink sink) throws IOException
	{
		ColumnIn kinds = g.at(Column.KIND);
		ColumnIn lengths = g.at(Column.LENGTH);
		TextColumns.In texts = new TextColumns.In(g);
		for (int i = 0; i < rows; i++)
		{
			int kind = kinds.raw();
			int length = lengths.size();
			if (kind >= RowKind.TEXT_FACT)
			{
				text(texts, kind, offset, length, filter, sink);
			}
			offset += length;
		}
	}

	private static void readAll(GroupIn g, int rows, long offset, RowFilter filter, Sink sink, MonthFile.Damage damage)
		throws IOException
	{
		ColumnIn kinds = g.at(Column.KIND);
		ColumnIn lengths = g.at(Column.LENGTH);
		boolean facts = (filter.classes & RowKind.FACTS) != 0;
		TradeColumns.In trades = new TradeColumns.In(g, facts);
		FillColumns.In fills = new FillColumns.In(g, facts);
		TransactionColumns.In transactions = new TransactionColumns.In(g);
		TextColumns.In texts = new TextColumns.In(g);
		for (int i = 0; i < rows; i++)
		{
			int kind = kinds.raw();
			int length = lengths.size();
			boolean reached = offset >= filter.from;
			JournalLines.Decoded d = null;
			try
			{
				switch (kind)
				{
					case RowKind.TRADE:
						d = trades.next(filter, reached);
						break;
					case RowKind.FILL:
						d = fills.next(filter, reached);
						break;
					case RowKind.TX:
						d = transactions.next(filter, reached);
						break;
					default:
						text(texts, kind, offset, length, filter, sink);
				}
			}
			catch (GroupIn.UnknownValue e)
			{
				// thrown once the row was read whole: only this line is unreadable, as it is as text
				if (filter.text)
				{
					damage.at(offset, 1);
				}
				else
				{
					sink.row(offset, length, null, UNREADABLE, null);
				}
			}
			if (d != null)
			{
				byte[] line = filter.text ? JournalLines.encode(d.record, d.arrivedAt, d.untagged ? null : d.items, d.remote)
					.getBytes(StandardCharsets.UTF_8) : null;
				if (line != null && line.length != length - 1)
				{
					damage.at(offset, 1); // the encoding isn't what it was: no line is better than a wrong one
				}
				else
				{
					sink.row(offset, length, d, line, d.items);
				}
			}
			offset += length;
		}
	}

	private static void text(TextColumns.In texts, int kind, long offset, int length, RowFilter filter, Sink sink) throws IOException
	{
		texts.next();
		boolean unsure = kind == RowKind.TEXT_NOT_UNDERSTOOD;
		if (unsure ? offset >= filter.from : (RowKind.classOfText(kind) & filter.classes) != 0 && offset >= filter.from && filter.wantsAny(texts.items))
		{
			sink.row(offset, length, null, texts.line(length - 1), unsure ? null : texts.items);
		}
		else
		{
			texts.skip();
		}
	}
}
