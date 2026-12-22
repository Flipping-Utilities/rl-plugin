package com.flippingutilities.v2.storage.columns;

import com.flippingutilities.v2.model.Shares;
import java.util.Arrays;

/**
 * What a row group's trades and fills said so far, by id number: later rows mostly repeat it (a fill repeats its trade, a
 * transaction's money and times follow from its fills), so they are stored as the difference to what is expected here,
 * nearly always 0. The writer and the reader fill it with the same rows in the same order, so they expect the same.
 *
 * <p>The expectations are part of the format: changing one makes every closed month read wrong ({@code
 * MonthFileFormatTest} has a file of each version). That is why the tax rule is written out here ({@link #usualTax})
 * instead of asking {@link com.flippingutilities.v2.model.Tax}, which changes with the game.
 */
final class Facts
{
	static final int NONE = -1;

	/** The last line of each trade, by id number; {@code tradeKnown} false when none came yet. */
	boolean[] tradeKnown;
	int[] tradeItem;
	long[] tradeFilled;
	long[] tradeSpent;
	long[] tradeCreated;
	long[] tradeUpdated;
	long[] tradeArrival;
	/** Per trade: its fills so far, their number, units and gp. */
	private int[] lastFill;
	int[] fillCount;
	long[] fillUnits;
	long[] fillSpent;

	/** Fills in order of arrival, each linked to the trade's previous one. */
	private int fills;
	private int[] previous;
	private int[] seq;
	int[] item;
	boolean[] buy;
	long[] qty;
	private long[] spent;
	long[] from;
	long[] to;
	long[] arrival;
	/** Where the last leg taken from the fill ended: the next one usually starts there. */
	long[] used;

	/** Room for this many ids and fills; more can come (the writer does not know yet). */
	Facts(int ids, int fills)
	{
		int n = Math.max(1, ids);
		tradeKnown = new boolean[n];
		tradeItem = new int[n];
		tradeFilled = new long[n];
		tradeSpent = new long[n];
		tradeCreated = new long[n];
		tradeUpdated = new long[n];
		tradeArrival = new long[n];
		lastFill = new int[n];
		fillCount = new int[n];
		fillUnits = new long[n];
		fillSpent = new long[n];
		Arrays.fill(lastFill, NONE);
		int m = Math.max(16, fills);
		previous = new int[m];
		seq = new int[m];
		item = new int[m];
		buy = new boolean[m];
		qty = new long[m];
		spent = new long[m];
		from = new long[m];
		to = new long[m];
		arrival = new long[m];
		used = new long[m];
	}

	/** Makes room for an id number (the reader knows from the start how many there are). */
	void reserve(int id)
	{
		int old = tradeKnown.length;
		if (id < old)
		{
			return;
		}
		int n = Math.max(id + 1, old * 2);
		tradeKnown = Arrays.copyOf(tradeKnown, n);
		tradeItem = Arrays.copyOf(tradeItem, n);
		tradeFilled = Arrays.copyOf(tradeFilled, n);
		tradeSpent = Arrays.copyOf(tradeSpent, n);
		tradeCreated = Arrays.copyOf(tradeCreated, n);
		tradeUpdated = Arrays.copyOf(tradeUpdated, n);
		tradeArrival = Arrays.copyOf(tradeArrival, n);
		lastFill = Arrays.copyOf(lastFill, n);
		fillCount = Arrays.copyOf(fillCount, n);
		fillUnits = Arrays.copyOf(fillUnits, n);
		fillSpent = Arrays.copyOf(fillSpent, n);
		Arrays.fill(lastFill, old, n, NONE);
	}

	void trade(int id, int itemId, long filled, long gp, long createdAt, long updatedAt, long arrivedAt)
	{
		tradeKnown[id] = true;
		tradeItem[id] = itemId;
		tradeFilled[id] = filled;
		tradeSpent[id] = gp;
		tradeCreated[id] = createdAt;
		tradeUpdated[id] = updatedAt;
		tradeArrival[id] = arrivedAt;
	}

	void fill(int id, int number, int itemId, boolean isBuy, long units, long gp, long atMin, long atMax, long arrivedAt)
	{
		int i = fills++;
		if (i == seq.length)
		{
			int n = i * 2;
			previous = Arrays.copyOf(previous, n);
			seq = Arrays.copyOf(seq, n);
			item = Arrays.copyOf(item, n);
			buy = Arrays.copyOf(buy, n);
			qty = Arrays.copyOf(qty, n);
			spent = Arrays.copyOf(spent, n);
			from = Arrays.copyOf(from, n);
			to = Arrays.copyOf(to, n);
			arrival = Arrays.copyOf(arrival, n);
			used = Arrays.copyOf(used, n);
		}
		previous[i] = lastFill[id];
		seq[i] = number;
		item[i] = itemId;
		buy[i] = isBuy;
		qty[i] = units;
		spent[i] = gp;
		from[i] = atMin;
		to[i] = atMax;
		arrival[i] = arrivedAt;
		lastFill[id] = i;
		fillCount[id]++;
		fillUnits[id] += units;
		fillSpent[id] += gp;
	}

	/** The fill a ref names, or {@link #NONE} when it isn't in this row group. */
	int fillOf(int id, int number)
	{
		int i = lastFill[id];
		while (i != NONE && seq[i] != number)
		{
			i = previous[i];
		}
		return i;
	}

	/** When the next fill of a trade is expected to start: at the end of its last one, else when the trade was placed. */
	long expectedFrom(int id)
	{
		return lastFill[id] != NONE ? to[lastFill[id]] : tradeCreated[id];
	}

	private boolean splits(int fill, long a, long b)
	{
		return fill != NONE && spent[fill] >= 0 && 0 <= a && a <= b && b <= qty[fill] && qty[fill] > 0;
	}

	/** gp of units {@code [a, b)} of a fill, 0 when unknown. */
	long value(int fill, long a, long b)
	{
		return splits(fill, a, b) ? Shares.share(spent[fill], a, b, qty[fill]) : 0;
	}

	/** Tax of units {@code [a, b)} of a sale's fill, 0 when unknown. */
	long tax(int fill, long a, long b)
	{
		return splits(fill, a, b) && !buy[fill]
			? Shares.share(qty[fill] * usualTax(spent[fill] / qty[fill], to[fill]), a, b, qty[fill]) : 0;
	}

	/**
	 * The GE tax of one unit when version 1 of the format was made, exempt items aside. Frozen (see the class): when the
	 * game's tax changes, sales only take a little more room.
	 */
	private static long usualTax(long price, long atMs)
	{
		if (atMs < 1_639_072_800_000L)
		{
			return 0;
		}
		return Math.min(5_000_000, atMs < 1_748_514_600_000L ? price / 100 : price / 50);
	}
}
