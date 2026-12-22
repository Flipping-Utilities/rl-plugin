package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.ledger.Ledger.OpenUnits;
import com.flippingutilities.v2.model.Pool;
import java.util.Arrays;
import java.util.List;

/**
 * The open lots of one single-account compact book, as {@link #stubOpenLots} gives them, made on read. Stubs are
 * immutable, so the list stays what it was when the snapshot was taken.
 */
final class StubLots extends java.util.AbstractList<OpenUnits> implements java.util.RandomAccess
{
	private final Stubs st;
	final int item;
	/** Merged runs: first run of each entry, or null when no adjacent runs merge (one entry per run). */
	private final int[] starts;
	private final int size;
	/**
	 * Entries made by {@link #get}, kept softly: the sidebar reads every position's lots after each publish, and
	 * each entry costs an object and its ref string (a UUID formatted). Softly, so the memory a compact book saves
	 * comes back under pressure. Racy on purpose: {@link OpenUnits} is immutable (final fields), so a reader sees a
	 * whole entry or null and makes it again.
	 */
	private volatile java.lang.ref.SoftReference<OpenUnits[]> made;

	StubLots(Stubs st, int item)
	{
		this.st = st;
		this.item = item;
		int runs = st.from.length;
		int n = 0;
		for (int i = 0; i < st.rows(); i++)
		{
			for (int k = st.runStart[i]; k < st.runStart[i + 1]; k++)
			{
				if (k == st.runStart[i] || !mergesWithPrevious(k))
				{
					n++;
				}
			}
		}
		size = n;
		if (n == runs)
		{
			starts = null;
		}
		else
		{
			starts = new int[n];
			int e = 0;
			for (int i = 0; i < st.rows(); i++)
			{
				for (int k = st.runStart[i]; k < st.runStart[i + 1]; k++)
				{
					if (k == st.runStart[i] || !mergesWithPrevious(k))
					{
						starts[e++] = k;
					}
				}
			}
		}
	}

	private boolean mergesWithPrevious(int k)
	{
		return st.to[k - 1] == st.from[k] && st.pool[k - 1] == st.pool[k];
	}

	String account()
	{
		return st.accounts[0];
	}

	@Override
	public int size()
	{
		return size;
	}

	@Override
	public OpenUnits get(int index)
	{
		if (index < 0 || index >= size)
		{
			throw new IndexOutOfBoundsException(String.valueOf(index));
		}
		java.lang.ref.SoftReference<OpenUnits[]> r = made;
		OpenUnits[] c = r == null ? null : r.get();
		if (c == null)
		{
			c = new OpenUnits[size];
			made = new java.lang.ref.SoftReference<>(c);
		}
		OpenUnits u = c[index];
		if (u == null)
		{
			u = make(index);
			c[index] = u;
		}
		return u;
	}

	/** Entry {@code index}, made now (not kept): the engine's one pass over every compact book when it publishes. */
	OpenUnits make(int index)
	{
		int k = starts == null ? index : starts[index];
		int row = Arrays.binarySearch(st.runStart, k);
		if (row < 0)
		{
			row = -row - 2;
		}
		else
		{
			while (row + 1 < st.rows() && st.runStart[row + 1] == k)
			{
				row++; // rows always have a run; stay safe
			}
		}
		int end = k + 1;
		while (end < st.runStart[row + 1] && mergesWithPrevious(end))
		{
			end++;
		}
		return new OpenUnits(st.ref(row), st.accounts[row], item, st.from[k], st.to[end - 1], st.pool(k), st.avail[k],
			st.orderTime[row], st.qty[row], st.total(row));
	}

	/** {@link Ledger#openLots} of compact stubs: what their sources would give (adjacent runs of one pool merge). */
	static void stubOpenLots(Stubs st, int item, List<OpenUnits> out)
	{
		for (int i = 0; i < st.rows(); i++)
		{
			OpenUnits cur = null;
			Long total = st.total(i);
			for (int k = st.runStart[i]; k < st.runStart[i + 1]; k++)
			{
				Pool pool = st.pool(k);
				if (cur != null && cur.to == st.from[k] && cur.pool == pool)
				{
					cur = cur.extend(st.to[k]);
					out.set(out.size() - 1, cur);
				}
				else
				{
					cur = new OpenUnits(st.ref(i), st.accounts[i], item, st.from[k], st.to[k], pool, st.avail[k], st.orderTime[i],
						st.qty[i], total);
					out.add(cur);
				}
			}
		}
	}
}
