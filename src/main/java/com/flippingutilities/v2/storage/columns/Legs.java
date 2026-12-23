package com.flippingutilities.v2.storage.columns;

import java.util.Arrays;

/**
 * The legs of one transaction, inputs first, and what they tell of the rest of it when their fills are in the same row
 * group. Reused from row to row. Part of the format, like {@link Facts}.
 */
final class Legs
{
	private final Facts facts;
	int inputs;
	int count;
	/** The fill each leg names ({@link Facts} number, or {@link Facts#NONE}). */
	int[] fill = new int[8];
	long[] from = new long[8];
	long[] to = new long[8];

	Legs(Facts facts)
	{
		this.facts = facts;
	}

	void start(int inputCount, int outputCount)
	{
		inputs = inputCount;
		count = inputCount + outputCount;
		if (count > fill.length)
		{
			fill = Arrays.copyOf(fill, count);
			from = Arrays.copyOf(from, count);
			to = Arrays.copyOf(to, count);
		}
	}

	/** The item the transaction is filed under: its first sale's, else its first known purchase's; 0 when unknown. */
	int item()
	{
		if (count > inputs)
		{
			return fill[inputs] == Facts.NONE ? 0 : facts.item[fill[inputs]];
		}
		for (int i = 0; i < inputs; i++)
		{
			if (fill[i] != Facts.NONE)
			{
				return facts.item[fill[i]];
			}
		}
		return 0;
	}

	/** When the last known sale was, else {@code otherwise}. */
	long closed(long otherwise)
	{
		long at = Long.MIN_VALUE;
		for (int i = inputs; i < count; i++)
		{
			if (fill[i] != Facts.NONE)
			{
				at = Math.max(at, facts.to[fill[i]]);
			}
		}
		return at == Long.MIN_VALUE ? otherwise : at;
	}

	private boolean everyInputKnown()
	{
		for (int i = 0; i < inputs; i++)
		{
			if (fill[i] == Facts.NONE)
			{
				return false;
			}
		}
		return true;
	}

	/** When the first purchase was made, else {@code otherwise}. */
	long opened(long otherwise)
	{
		if (inputs == 0 || !everyInputKnown())
		{
			return otherwise;
		}
		long at = Long.MAX_VALUE;
		for (int i = 0; i < inputs; i++)
		{
			at = Math.min(at, facts.buy[fill[i]] ? facts.from[fill[i]] : facts.to[fill[i]]);
		}
		return at;
	}

	/** gp of the inputs; 0 when one is unknown, as a part says nothing about the whole. */
	long cost()
	{
		long gp = 0;
		if (everyInputKnown())
		{
			for (int i = 0; i < inputs; i++)
			{
				gp += facts.value(fill[i], from[i], to[i]);
			}
		}
		return gp;
	}

	long proceeds()
	{
		long gp = 0;
		for (int i = inputs; i < count; i++)
		{
			gp += facts.value(fill[i], from[i], to[i]);
		}
		return gp;
	}

	long tax()
	{
		long gp = 0;
		for (int i = inputs; i < count; i++)
		{
			gp += facts.tax(fill[i], from[i], to[i]);
		}
		return gp;
	}

	/** When the last of the fills arrived, at least {@code closedAt}. */
	long arrived(long closedAt)
	{
		long at = closedAt;
		for (int i = 0; i < count; i++)
		{
			if (fill[i] != Facts.NONE)
			{
				at = Math.max(at, facts.arrival[fill[i]]);
			}
		}
		return at;
	}
}
