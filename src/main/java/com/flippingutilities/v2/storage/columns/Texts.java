package com.flippingutilities.v2.storage.columns;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/** The few strings a row group's rows repeat (account ids, states, reasons, id prefixes), stored once and numbered. */
final class Texts
{
	/** Numbers the strings while rows are written. */
	static final class Out
	{
		private final Map<String, Integer> numbers = new LinkedHashMap<>();

		int number(String s)
		{
			Integer n = numbers.get(s);
			if (n == null)
			{
				n = numbers.size();
				numbers.put(s, n);
			}
			return n;
		}

		void writeTo(ColumnOut out)
		{
			out.count(numbers.size());
			for (String s : numbers.keySet())
			{
				byte[] b = s.getBytes(StandardCharsets.UTF_8);
				out.count(b.length);
				out.bytes(b);
			}
		}
	}

	private Texts()
	{
	}

	static String[] read(ColumnIn in)
	{
		String[] out = new String[in.sizeOfRest()];
		for (int i = 0; i < out.length; i++)
		{
			out[i] = in.text(in.size());
		}
		return out;
	}
}
