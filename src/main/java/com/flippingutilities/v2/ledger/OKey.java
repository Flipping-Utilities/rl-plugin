package com.flippingutilities.v2.ledger;

/**
 * Order key (docs/v2/records.md §7): {@code (orderTime, inflow before outflow, trade createdAt, tradeId, seq)}.
 * Movements use their time and id; decision events (write-off, transfer, move at the decision time) sort after facts
 * of the same instant ({@code cls = 2}).
 */
final class OKey implements Comparable<OKey>
{
	static final int INFLOW = 0;
	static final int OUTFLOW = 1;
	static final int DECISION = 2;
	static final OKey MIN = new OKey(Long.MIN_VALUE, 0, Long.MIN_VALUE, "", 0);

	final long time;
	final int cls;
	final long created;
	final String id;
	final int seq;

	OKey(long time, int cls, long created, String id, int seq)
	{
		this.time = time;
		this.cls = cls;
		this.created = created;
		this.id = id;
		this.seq = seq;
	}

	@Override
	public int compareTo(OKey o)
	{
		int c = Long.compare(time, o.time);
		if (c != 0)
		{
			return c;
		}
		c = Integer.compare(cls, o.cls);
		if (c != 0)
		{
			return c;
		}
		c = Long.compare(created, o.created);
		if (c != 0)
		{
			return c;
		}
		c = id.compareTo(o.id);
		if (c != 0)
		{
			return c;
		}
		return Integer.compare(seq, o.seq);
	}

	static OKey min(OKey a, OKey b)
	{
		return a.compareTo(b) <= 0 ? a : b;
	}

	static OKey max(OKey a, OKey b)
	{
		return a.compareTo(b) >= 0 ? a : b;
	}

	@Override
	public boolean equals(Object o)
	{
		return o instanceof OKey && compareTo((OKey) o) == 0;
	}

	@Override
	public int hashCode()
	{
		return Long.hashCode(time) * 31 + id.hashCode() + seq;
	}

	@Override
	public String toString()
	{
		return time + "/" + cls + "/" + id + ":" + seq;
	}
}
