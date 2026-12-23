package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.HeaderRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.TransactionRecord;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.YearMonth;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * Files a converted account's transactions under the months of the facts they settle (W3 follow-up).
 * <p>
 * A conversion journals the v1 facts in their own arrival months, but the transactions derived from them (the engine's
 * first derivation of a recalculation, the frozen v1 results of keep-past) were all appended at upgrade time, so the
 * upgrade month held the whole past (27 MB plain on the largest corpus history): every item page, partial-month total
 * and plain-month index paid for it. This rewrites the account folder once, right after the conversion, through
 * {@link JournalBuilder}: every line keeps its bytes and month, except transaction lines, which move to the arrival
 * time of the latest fact they reference (their legs' fills and movements), never before their own {@code closedAt}
 * and never later than where they were. A line that moves is re-encoded with the new arrival; its record is
 * unchanged. Lines keep their order within a month, and a moved transaction sorts after the facts of its instant.
 * <p>
 * Why this keeps the engine's numbers: legacy results (keep-past) reference only units of facts that precede them
 * (the frozen sales never match live: the {@code acct.fz} line is the first of the journal), and derived
 * transactions are adopted by content on the engine's next rebuild, wherever they sit. Period totals still find every
 * transaction recognized in a month in that month or later (arrival is never before {@code closedAt}).
 * <p>
 * Only for an account that nothing reads yet (between the conversion and the engine taking it in): positions change.
 * The v1 mirror point is set to the new end, derived state ({@code lots.json.gz}, {@code totals.json.gz}) is dropped and rebuilt
 * by the engine. The old folder is moved aside and deleted once the new one is in place.
 */
@Slf4j
public final class Repartition
{
	/** What a run did. */
	public static final class Result
	{
		public long lines;
		public long moved;
		public int months;
		public int sealedMonths;
		public long plainBytesBefore;
		public long plainBytesAfter;
		public long millis;

		@Override
		public String toString()
		{
			return lines + " lines, " + moved + " transactions moved, " + months + " months (" + sealedMonths + " sealed), plain "
				+ plainBytesBefore + " -> " + plainBytesAfter + " bytes, " + millis + " ms";
		}
	}

	private Repartition()
	{
	}

	public static Result run(ProfileStore profile, String accountHash) throws IOException
	{
		long started = System.currentTimeMillis();
		Result res = new Result();
		AccountStore store = profile.account(accountHash);
		AccountState state = AccountState.parse(store.state().toBytes());
		if (state.v1() != null)
		{
			state.v1().remove("mirroredPos");
		}
		List<YearMonth> months = store.months();
		for (YearMonth m : months)
		{
			Filepath plain = store.directory().joinSegment(Months.plainName(m));
			res.plainBytesBefore += plain.exists() ? plain.size() : 0;
		}
		ArrivalMap arrivals = new ArrivalMap();
		long now = profile.options().now();
		try (JournalBuilder builder = new JournalBuilder(profile.accountsDir(), accountHash, profile.options(), true))
		{
			for (YearMonth m : months)
			{
				long[] sortKey = {Long.MIN_VALUE};
				store.scanMonthRaw(m, (e, line) ->
				{
					if (e != null && e.getRecord() instanceof HeaderRecord)
					{
						return;
					}
					res.lines++;
					if (e != null && e.getRecord() instanceof TransactionRecord)
					{
						TransactionRecord x = (TransactionRecord) e.getRecord();
						long home = home(x, arrivals);
						if (home < e.getArrivedAt())
						{
							builder.add(x, home, e.getItems());
							res.moved++;
							return;
						}
					}
					if (e != null)
					{
						if (e.getRecord() instanceof FillRecord)
						{
							FillRecord f = (FillRecord) e.getRecord();
							arrivals.max(Refs.fill(f.getTradeId(), f.getSeq()), e.getArrivedAt());
						}
						else if (e.getRecord() instanceof MovementRecord)
						{
							arrivals.max(Refs.movement(((MovementRecord) e.getRecord()).getId()), e.getArrivedAt());
						}
						sortKey[0] = Math.max(sortKey[0], e.getArrivedAt());
					}
					// verbatim, same month, same order (a monotone sort key: the line keeps its own arrival)
					builder.addLine(m, sortKey[0] == Long.MIN_VALUE ? Months.startMs(m) : sortKey[0], line);
				});
			}
			Filepath target = profile.accountsDir().joinSegment(accountHash);
			Filepath aside = profile.accountsDir().joinSegment(accountHash + ".repartitioned-" + now);
			JournalBuilder.Result built;
			try
			{
				built = builder.finish(state, Months.of(now).minusMonths(1), () ->
				{
					// the account folder is replaced: release its lock files first (Windows), then move it aside
					profile.closeAccount(accountHash);
					Dirs.move(target, aside);
				});
			}
			catch (IOException | RuntimeException e)
			{
				// the folder was moved aside but the new one couldn't take its place: put it back (review recheck N3);
				// if that fails too, the next start does it (Dirs.recoverLeftovers)
				if (aside.exists())
				{
					try
					{
						Dirs.putBack(aside, target);
					}
					catch (IOException again)
					{
						e.addSuppressed(again);
					}
				}
				throw e;
			}
			res.months = built.months;
			res.sealedMonths = built.sealedMonths;
			res.plainBytesAfter = built.plainBytes;
		}
		Filepath aside = profile.accountsDir().joinSegment(accountHash + ".repartitioned-" + now);
		try
		{
			// somebody may have recorded into the folder just before it was moved
			Replaced.carry(aside, profile.accountsDir().joinSegment(accountHash));
			aside.deleteRecursively();
		}
		catch (IOException e)
		{
			log.warn("couldn't remove {} (the journal before its transactions were filed by month)", aside, e);
		}
		res.millis = System.currentTimeMillis() - started;
		log.info("account {}: transactions filed under their months: {}", accountHash, res);
		return res;
	}

	/** The arrival a transaction moves to: the latest arrival of the facts it references, at least its closedAt. */
	static long home(TransactionRecord x, ArrivalMap arrivals)
	{
		long home = x.getClosedAt();
		if (home <= 0)
		{
			return Long.MAX_VALUE; // no time to file it under: stays where it is
		}
		for (List<Leg> legs : java.util.Arrays.asList(x.getInputs(), x.getOutputs(), x.getMakes()))
		{
			if (legs == null)
			{
				continue;
			}
			for (Leg l : legs)
			{
				long a = arrivals.get(l.getRef());
				if (a != Long.MIN_VALUE)
				{
					home = Math.max(home, a);
				}
			}
		}
		return home;
	}

	/**
	 * Ref → arrival of its fact, by a 64-bit hash of the ref (a collision only keeps the later arrival: a transaction
	 * then files later, never before its facts). Open addressing over primitive arrays: ~16 bytes per fact.
	 */
	static final class ArrivalMap
	{
		private long[] keys = new long[1 << 12];
		private long[] values = new long[1 << 12];
		private boolean[] used = new boolean[1 << 12];
		private int size;

		static long hash(String ref)
		{
			long h = 1125899906842597L;
			byte[] b = ref.getBytes(StandardCharsets.UTF_8);
			for (byte c : b)
			{
				h = 31 * h + c;
				h ^= h >>> 29;
			}
			return h * 0x9E3779B97F4A7C15L;
		}

		void max(String ref, long arrival)
		{
			if (size * 2 >= keys.length)
			{
				grow();
			}
			long k = hash(ref);
			int i = slot(k, keys.length);
			while (used[i] && keys[i] != k)
			{
				i = (i + 1) & (keys.length - 1);
			}
			if (!used[i])
			{
				used[i] = true;
				keys[i] = k;
				values[i] = arrival;
				size++;
			}
			else
			{
				values[i] = Math.max(values[i], arrival);
			}
		}

		long get(String ref)
		{
			if (ref == null)
			{
				return Long.MIN_VALUE;
			}
			long k = hash(ref);
			int i = slot(k, keys.length);
			while (used[i])
			{
				if (keys[i] == k)
				{
					return values[i];
				}
				i = (i + 1) & (keys.length - 1);
			}
			return Long.MIN_VALUE;
		}

		private static int slot(long k, int n)
		{
			return (int) (k ^ (k >>> 32)) & (n - 1);
		}

		private void grow()
		{
			long[] ok = keys, ov = values;
			boolean[] ou = used;
			keys = new long[ok.length * 2];
			values = new long[ok.length * 2];
			used = new boolean[ok.length * 2];
			for (int j = 0; j < ok.length; j++)
			{
				if (ou[j])
				{
					int i = slot(ok[j], keys.length);
					while (used[i])
					{
						i = (i + 1) & (keys.length - 1);
					}
					used[i] = true;
					keys[i] = ok[j];
					values[i] = ov[j];
				}
			}
		}
	}
}
