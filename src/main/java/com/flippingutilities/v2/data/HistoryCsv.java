package com.flippingutilities.v2.data;

import com.flippingutilities.utilities.TimeRange;
import java.io.IOException;
import java.io.Writer;

/**
 * CSV export of an account's history for spreadsheets and taxes (W9 A6): trades, fills and transactions for a period.
 * The 1.x files back it today ({@link V1HistoryCsv}: trades and flips, no fills); the W1 journal store implements it
 * over trade, fill and transaction records.
 */
public interface HistoryCsv
{
	enum Kind
	{
		TRADES("Trades"),
		FILLS("Fills"),
		TRANSACTIONS("Transactions");

		private final String label;

		Kind(String label)
		{
			this.label = label;
		}

		public String slug()
		{
			return name().toLowerCase();
		}

		@Override
		public String toString()
		{
			return label;
		}
	}

	/** Null when {@code kind} can be exported, otherwise a short reason shown on the disabled choice. */
	String unavailableReason(Kind kind);

	/**
	 * Writes a header and one row per record of {@code account} (a display name or account key; null = every
	 * account) whose time is in {@code range}. Returns the number of rows.
	 */
	int write(Kind kind, String account, TimeRange range, Writer out) throws IOException;

	/** RFC 4180 field: quoted when needed; text that a spreadsheet would run as a formula is prefixed with '. */
	static String field(Object value)
	{
		if (value == null)
		{
			return "";
		}
		String s = value.toString();
		if (!(value instanceof Number) && !s.isEmpty() && "=+-@\t\r".indexOf(s.charAt(0)) >= 0)
		{
			s = "'" + s;
		}
		if (s.indexOf(',') >= 0 || s.indexOf('"') >= 0 || s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0
			|| (!s.isEmpty() && (s.charAt(0) == ' ' || s.charAt(s.length() - 1) == ' ')))
		{
			return '"' + s.replace("\"", "\"\"") + '"';
		}
		return s;
	}

	static void row(Writer out, Object... fields) throws IOException
	{
		for (int i = 0; i < fields.length; i++)
		{
			if (i > 0)
			{
				out.write(',');
			}
			out.write(field(fields[i]));
		}
		out.write("\r\n");
	}
}
