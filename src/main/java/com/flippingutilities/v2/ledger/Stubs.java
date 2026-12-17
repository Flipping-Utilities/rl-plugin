package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.Pool;
import java.util.ArrayList;
import com.flippingutilities.v2.model.Refs;
import java.util.List;
import java.util.UUID;

/**
 * The seeded open lots of one book in compact form (perf follow-up 2): one row per source, its open runs in flat
 * arrays. A recalculated large history seeds ~23k lots, each ~600 B as {@link Src}, {@link Seg}, {@link OKey}, book
 * and map entries; here a lot costs its ref string and a few array slots. {@link Ledger} turns a book's rows into
 * sources the first time anything touches the book ({@code hydrate}); until then they only feed the snapshot, the
 * derived state and ref lookups. Immutable.
 *
 * <p>Rows are sorted by order time then ref, runs by unit: the snapshot's lot order.</p>
 */
final class Stubs
{
	static final byte NO_POOL = -1;
	private static final Pool[] POOLS = Pool.values();

	/** Refs, null where packed (fill refs of a UUID trade id: {@link #idHi}, {@link #idLo}, {@link #seq}). */
	private final String[] refs;
	/** Packed refs ({@code f:<uuid>:<seq>}, ~90 B each as a string), null when no row is packed. */
	private long[] idHi;
	private long[] idLo;
	private int[] seq;
	final String[] accounts;
	final long[] qty;
	/** Source total before tax; {@link #hasTotal} false = unknown. */
	final long[] total;
	final boolean[] hasTotal;
	final long[] orderTime;
	final long[] tieCreated;
	/** Runs of row i: {@code [runStart[i], runStart[i + 1])}. */
	final int[] runStart;
	final long[] from;
	final long[] to;
	final long[] avail;
	/** Pool ordinal, {@link #NO_POOL} for none. */
	final byte[] pool;

	private Stubs(int rows, int runs)
	{
		refs = new String[rows];
		accounts = new String[rows];
		qty = new long[rows];
		total = new long[rows];
		hasTotal = new boolean[rows];
		orderTime = new long[rows];
		tieCreated = new long[rows];
		runStart = new int[rows + 1];
		from = new long[runs];
		to = new long[runs];
		avail = new long[runs];
		pool = new byte[runs];
	}

	int rows()
	{
		return refs.length;
	}

	/** The ref of row i (made on each call for packed rows). */
	String ref(int i)
	{
		String r = refs[i];
		return r != null ? r : "f:" + new UUID(idHi[i], idLo[i]) + ":" + seq[i];
	}

	private void setRef(int i, String ref)
	{
		UUID id = packable(ref);
		if (id == null)
		{
			refs[i] = ref;
			return;
		}
		if (idHi == null)
		{
			idHi = new long[refs.length];
			idLo = new long[refs.length];
			seq = new int[refs.length];
		}
		idHi[i] = id.getMostSignificantBits();
		idLo[i] = id.getLeastSignificantBits();
		seq[i] = Refs.seq(ref);
	}

	/** The trade id of a fill ref when the ref is exactly what packing gives back, else null. */
	private static UUID packable(String ref)
	{
		if (!Refs.isFill(ref) || ref.length() < 2 + 36 + 2 || ref.charAt(38) != ':')
		{
			return null;
		}
		try
		{
			UUID id = UUID.fromString(ref.substring(2, 38));
			int seq = Refs.seq(ref);
			return ref.equals("f:" + id + ":" + seq) ? id : null;
		}
		catch (IllegalArgumentException e)
		{
			return null;
		}
	}

	Long total(int row)
	{
		return hasTotal[row] ? total[row] : null;
	}

	Pool pool(int run)
	{
		return pool[run] == NO_POOL ? null : POOLS[pool[run]];
	}

	int indexOf(String ref)
	{
		for (int i = 0; i < refs.length; i++)
		{
			if (ref(i).equals(ref))
			{
				return i;
			}
		}
		return -1;
	}

	/** One source being collected (its open runs in unit order). */
	static final class Row
	{
		final String ref;
		final String account;
		final long qty;
		final Long total;
		final long orderTime;
		final long tieCreated;
		final List<long[]> runs = new ArrayList<>(1);
		final List<Pool> pools = new ArrayList<>(1);

		Row(String ref, String account, long qty, Long total, long orderTime, long tieCreated)
		{
			this.ref = ref;
			this.account = account;
			this.qty = qty;
			this.total = total;
			this.orderTime = orderTime;
			this.tieCreated = tieCreated;
		}

		void run(long from, long to, Pool pool, long avail)
		{
			runs.add(new long[]{from, to, avail});
			pools.add(pool);
		}
	}

	/** Builds from rows, plus the rows of {@code prev} (null for none). */
	static Stubs of(Stubs prev, List<Row> add)
	{
		List<Row> rows = new ArrayList<>(add);
		if (prev != null)
		{
			for (int i = 0; i < prev.rows(); i++)
			{
				Row r = new Row(prev.ref(i), prev.accounts[i], prev.qty[i], prev.total(i), prev.orderTime[i], prev.tieCreated[i]);
				for (int k = prev.runStart[i]; k < prev.runStart[i + 1]; k++)
				{
					r.run(prev.from[k], prev.to[k], prev.pool(k), prev.avail[k]);
				}
				rows.add(r);
			}
		}
		rows.sort((a, b) -> {
			int c = Long.compare(a.orderTime, b.orderTime);
			return c != 0 ? c : a.ref.compareTo(b.ref);
		});
		int runs = 0;
		for (Row r : rows)
		{
			runs += r.runs.size();
		}
		Stubs s = new Stubs(rows.size(), runs);
		int k = 0;
		for (int i = 0; i < rows.size(); i++)
		{
			Row r = rows.get(i);
			s.setRef(i, r.ref);
			s.accounts[i] = r.account;
			s.qty[i] = r.qty;
			s.hasTotal[i] = r.total != null;
			s.total[i] = r.total == null ? 0 : r.total;
			s.orderTime[i] = r.orderTime;
			s.tieCreated[i] = r.tieCreated;
			s.runStart[i] = k;
			for (int j = 0; j < r.runs.size(); j++, k++)
			{
				long[] x = r.runs.get(j);
				s.from[k] = x[0];
				s.to[k] = x[1];
				s.avail[k] = x[2];
				Pool p = r.pools.get(j);
				s.pool[k] = p == null ? NO_POOL : (byte) p.ordinal();
			}
		}
		s.runStart[rows.size()] = k;
		return s;
	}

	@Override
	public String toString()
	{
		StringBuilder sb = new StringBuilder("[");
		for (int i = 0; i < rows(); i++)
		{
			sb.append(i == 0 ? "" : ", ").append(ref(i));
		}
		return sb.append(']').toString();
	}
}
