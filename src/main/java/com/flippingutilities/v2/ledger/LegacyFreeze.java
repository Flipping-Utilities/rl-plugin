package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxState;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Frozen v1 results ({@code m: legacy}, written by a hybrid migration) and the claims that protect their units.
 *
 * <p>A legacy result's legs use their units for good: no rematch releases them, and its totals are v1's. A component
 * replay claims the inputs of the legacy results it will apply up front ({@link #claimLegacy}), so no v2 match takes
 * units v1 already used, whatever the arrival order of the accounts of a group. Account records keep the freeze
 * cutover an earlier one set ({@link #withFreeze}) and an older record changes nothing ({@link #stale}).</p>
 */
public final class LegacyFreeze
{
	// All fields belong to the ledger thread, like the ledger (not thread-safe).
	private final LedgerState state;
	private final LotIndex lots;
	private final Sources sources;

	/**
	 * Inflow units of legacy results the replay has not reached yet, by source ref ({@code {legacy id, from, to}}): a
	 * component replay claims them up front so no v2 match takes units v1 already used, whatever the arrival order of
	 * the accounts of a group (review L1).
	 */
	private final Map<String, List<Object[]>> legacyClaims = new HashMap<>();
	/** The same for the units they sold: such a sale can come before its result, and isn't frozen on every PC. */
	private final Map<String, List<Object[]>> soldClaims = new HashMap<>();
	/** Old stock the player says later to have still ({@link Edits#isStillHeld}). */
	private final Map<String, List<Object[]>> heldClaims = new HashMap<>();
	static final String CLAIM = "legacy:";
	private static final String HELD = CLAIM + "held:";

	LegacyFreeze(LedgerState state, LotIndex lots, Sources sources)
	{
		this.state = state;
		this.lots = lots;
		this.sources = sources;
	}

	/**
	 * A frozen v1 result ({@code m: legacy}, written by the migration): its legs' units are used for good (a rematch
	 * never releases them) and its totals are v1's. Legs on sources not loaded here are ignored (another component owns
	 * them); a numbers-only record touches no lot. Refused when one of its units is already matched by the engine:
	 * legacy results are journaled before live matching starts.
	 */
	void onLegacy(TransactionRecord x)
	{
		if (state.active.containsKey(x.getId()))
		{
			return;
		}
		List<Tx.L> in = new ArrayList<>();
		List<Tx.L> out = new ArrayList<>();
		for (int side = 0; side < 2; side++)
		{
			for (com.flippingutilities.v2.model.Leg leg : side == 0 ? x.getInputs() : x.getOutputs())
			{
				Src s = sources.src(leg.getRef());
				if (s == null)
				{
					continue;
				}
				if (!s.book.hydrated)
				{
					throw new IllegalStateException("recalculation on a book seeded from derived state: legacy " + x.getId());
				}
				for (Seg g : s.segs)
				{
					if (g.owner != null && g.to > leg.getFrom() && g.from < leg.getTo())
					{
						throw new LedgerException("legacy transaction " + x.getId() + " uses units of " + s.ref
							+ " already matched by " + g.owner.id);
					}
					if (g.reservedBy != null && !g.reservedBy.equals(CLAIM + x.getId()) && g.to > leg.getFrom()
						&& g.from < leg.getTo())
					{
						throw new LedgerException("legacy transaction " + x.getId() + " uses units of " + s.ref
							+ " reserved by " + g.reservedBy);
					}
				}
				(side == 0 ? in : out).add(new Tx.L(s, leg.getFrom(), leg.getTo()));
			}
		}
		Tx t = new Tx();
		t.id = x.getId();
		t.kind = x.getType();
		t.state = x.getState() == null ? TxState.CLOSED : x.getState();
		t.method = Method.LEGACY;
		t.account = x.getAccount();
		t.group = x.getGroup();
		t.pool = x.getPool() == null ? Pool.FLIP : x.getPool();
		t.cost = x.getCost();
		t.proceeds = x.getProceeds();
		t.tax = x.getTax();
		t.otherCost = x.getOtherCost();
		t.retained = x.getRetained();
		t.profit = x.getProfit();
		t.openedAt = x.getOpenedAt();
		t.closedAt = x.getClosedAt();
		t.tree = x.getTree();
		t.provenance = x.getProvenance();
		t.createdAt = x.getCreatedAt();
		t.supersedes = x.getSupersedes();
		t.note = x.getNote();
		t.extra = x.getExtra();
		t.legacyRecord = x;
		t.eventKey = new OKey(x.getClosedAt(), OKey.OUTFLOW, Long.MIN_VALUE, x.getId(), 0);
		t.in.addAll(in);
		t.out.addAll(out);
		t.active = true;
		for (Tx.L l : in)
		{
			for (Seg g : lots.cut(l.src, l.from, l.to))
			{
				lots.unindex(g);
				g.owner = t;
				g.reservedBy = null;
			}
			l.src.book.addTx(t);
		}
		for (Tx.L l : out)
		{
			for (Seg g : lots.cut(l.src, l.from, l.to))
			{
				g.owner = t;
			}
			l.src.book.addTx(t);
		}
		state.active.put(t.id, t);
		state.lastLegacy.add(t);
	}

	/**
	 * Claims, up front, the units the given legacy results use (engine component replays: their lines may come after
	 * another account's sale in arrival order). The claim ends when the result is applied.
	 */
	void claimLegacy(Collection<TransactionRecord> legacy)
	{
		for (TransactionRecord x : legacy)
		{
			for (com.flippingutilities.v2.model.Leg leg : x.getOutputs())
			{
				soldClaims.computeIfAbsent(leg.getRef(), k -> new ArrayList<>()).add(new Object[]{x.getId(), leg.getFrom(), leg.getTo()});
			}
			for (com.flippingutilities.v2.model.Leg leg : x.getInputs())
			{
				legacyClaims.computeIfAbsent(leg.getRef(), k -> new ArrayList<>())
					.add(new Object[]{x.getId(), leg.getFrom(), leg.getTo()});
				Src s = sources.src(leg.getRef());
				if (s != null)
				{
					applyClaims(s);
				}
			}
		}
	}

	/** Its units wait until the replay reaches it ({@link #releaseHeld}). After {@link #claimLegacy}: what a result has isn't free. */
	void claimHeld(DecisionRecord d)
	{
		for (String ref : d.getRefs())
		{
			heldClaims.computeIfAbsent(ref, k -> new ArrayList<>()).add(new Object[]{HELD + d.getId(), d.getFrom(), d.getTo()});
			Src s = sources.src(ref);
			if (s != null)
			{
				applyClaims(s);
			}
		}
	}

	/** @return the purchases with units that are free from here on */
	List<Src> releaseHeld(DecisionRecord d)
	{
		List<Src> out = new ArrayList<>();
		String by = HELD + d.getId();
		for (String ref : d.getRefs())
		{
			heldClaims.getOrDefault(ref, new ArrayList<>()).removeIf(c -> c[0].equals(by));
			Src s = sources.src(ref);
			boolean any = false;
			for (Seg g : s == null ? new ArrayList<Seg>() : s.segs)
			{
				if (g.owner == null && by.equals(g.reservedBy))
				{
					state.touch(s);
					g.reservedBy = null;
					lots.index(g);
					any = true;
				}
			}
			if (any)
			{
				lots.merge(s);
				out.add(s);
			}
		}
		return out;
	}

	/** {@code ranges} of a sale without the units that a result still to be applied sold. */
	List<long[]> unclaimed(Src sale, List<long[]> ranges)
	{
		List<Object[]> claims = soldClaims.isEmpty() ? null : soldClaims.get(sale.ref);
		if (claims == null)
		{
			return ranges;
		}
		List<long[]> out = ranges;
		for (Object[] c : claims)
		{
			if (state.active.containsKey((String) c[0]))
			{
				continue;
			}
			List<long[]> rest = new ArrayList<>();
			for (long[] r : out)
			{
				long from = Math.max(r[0], (Long) c[1]);
				long to = Math.min(r[1], (Long) c[2]);
				if (from >= to)
				{
					rest.add(r);
					continue;
				}
				if (r[0] < from)
				{
					rest.add(new long[]{r[0], from});
				}
				if (to < r[1])
				{
					rest.add(new long[]{to, r[1]});
				}
			}
			out = rest;
		}
		return out;
	}

	/** Drops claims of legacy results never applied (their units are free again). */
	void releaseClaims()
	{
		soldClaims.clear();
		List<String> refs = new ArrayList<>(legacyClaims.keySet());
		legacyClaims.clear();
		for (String ref : refs)
		{
			Src s = sources.src(ref);
			if (s == null)
			{
				continue;
			}
			for (Seg g : s.segs)
			{
				if (g.owner == null && g.reservedBy != null && g.reservedBy.startsWith(CLAIM))
				{
					g.reservedBy = null;
					lots.index(g);
				}
			}
			lots.merge(s);
		}
	}

	void applyClaims(Src s)
	{
		List<Object[]> claims = s.inflow && !legacyClaims.isEmpty() ? legacyClaims.get(s.ref) : null;
		if (claims != null)
		{
			claim(s, claims);
		}
		List<Object[]> held = s.inflow && !heldClaims.isEmpty() ? heldClaims.get(s.ref) : null;
		for (Object[] c : held == null ? new ArrayList<Object[]>() : held)
		{
			for (Seg g : lots.cut(s, Math.max(0, (Long) c[1]), Math.min(s.qty, (Long) c[2])))
			{
				if (g.free())
				{
					g.reservedBy = (String) c[0];
				}
				else if (g.owner != null)
				{
					lots.index(g);
				}
			}
		}
	}

	private void claim(Src s, List<Object[]> claims)
	{
		for (Object[] c : claims)
		{
			if (state.active.containsKey((String) c[0]))
			{
				continue;
			}
			long from = Math.max(0, (Long) c[1]);
			long to = Math.min(s.qty, (Long) c[2]);
			if (from >= to)
			{
				continue;
			}
			for (Seg g : lots.cut(s, from, to))
			{
				if (g.owner == null)
				{
					g.reservedBy = CLAIM + c[0];
				}
				else
				{
					lots.index(g);
				}
			}
		}
	}

	/**
	 * An account record older ({@code mt}) than the one in force changes nothing: the site keeps the latest by
	 * {@code mt} whatever the order it got them in (review m9), and a PC with a skewed clock otherwise made the PCs and
	 * the site disagree on a rename or a cutover.
	 */
	static boolean stale(AccountRecord r, AccountRecord old)
	{
		return old != null && r.getModifiedAt() != null && old.getModifiedAt() != null
			&& r.getModifiedAt() < old.getModifiedAt();
	}

	/** The one in force, of a record and the one before it (or null). */
	public static AccountRecord latest(AccountRecord r, AccountRecord old)
	{
		return stale(r, old) ? old : withFreeze(r, old);
	}

	/**
	 * An account record keeps the freeze cutover an earlier one set: a hybrid upgrade's cutover is never undone by a
	 * later record without one (sync v2: another PC's account record, written by the upgrade of an empty 1.x file there,
	 * or a rename). A later cutover replaces it.
	 */
	static AccountRecord withFreeze(AccountRecord r, AccountRecord old)
	{
		if (r.getFrozenBefore() != null || old == null || old.getFrozenBefore() == null)
		{
			return r;
		}
		return r.toBuilder().frozenBefore(old.getFrozenBefore()).build();
	}
}
