package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.VoidRecord;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Writes lines to the accounts' journals and keeps the engine's view in step with what was written: choices are
 * held, the hot window takes the transactions and voids, item change counters move. A follower account holds back
 * what it derives ({@link #heldBack}); local mode makes an account a writer once an offer is recorded.
 */
final class Journal
{
	// All fields belong to the ledger thread, like the ledger (not thread-safe).
	private final EngineState state;
	private final SyncRoles sync;
	private final ComponentGraph graph;
	private final SnapshotPublisher publisher;

	List<StoredRecord> lastJournaled = Collections.emptyList();
	/**
	 * While accounts are read one after the other (open, a cluster rebuild, a follow round): voids whose transaction
	 * wasn't read yet. A transaction derived from a group member's fact is journaled in that member's journal, and its
	 * repair voids it in the transaction's own account: read in the wrong order, the void would come first.
	 */
	Set<String> earlyVoids;
	/**
	 * Following: voids read before their transaction, kept across rounds (a follower can read the void's journal after
	 * the writer appended it and the transaction's journal just before the writer appended that).
	 */
	final Set<String> followVoids = new HashSet<>();

	Journal(EngineState state, SyncRoles sync, ComponentGraph graph, SnapshotPublisher publisher)
	{
		this.state = state;
		this.sync = sync;
		this.graph = graph;
		this.publisher = publisher;
	}

	List<StoredRecord> journal(String account, List<StoredRecord> lines) throws IOException
	{
		if (lines.isEmpty())
		{
			return lines;
		}
		if (state.readOnly)
		{
			throw new IllegalStateException("read-only: another RuneLite client writes this profile's history");
		}
		if (sync.syncFollow && !sync.journalingRemote)
		{
			if (sync.localWriters && !sync.syncWriters.contains(account) && recordsOffer(lines))
			{
				// local mode: an offer recorded here makes this PC play the account; it writes it like any it plays
				sync.syncWriters.add(account);
			}
			lines = heldBack(account, lines);
			if (lines.isEmpty())
			{
				return lines;
			}
		}
		List<StoredRecord> done = sync.journalingRemote ? state.store.appendRemote(account, lines) : state.store.append(account, lines);
		if (sync.journaledSince != null)
		{
			sync.journaledSince.addAll(done);
		}
		for (StoredRecord s : done)
		{
			LedgerRecord r = s.getRecord();
			if (r instanceof DecisionRecord || r instanceof PolicyRecord || r instanceof AccountRecord)
			{
				graph.addChoice(new EngineState.Held(account, s));
			}
			noteJournaled(r, s.getItems());
			publisher.bumpItems(s.getItems());
			state.lastPosition.merge(account, s.getPosition(), Math::max);
		}
		state.dirty.add(account);
		return done;
	}

	List<StoredRecord> flushPending(String account, List<StoredRecord> pending) throws IOException
	{
		if (pending.isEmpty())
		{
			return Collections.emptyList();
		}
		List<StoredRecord> done = journal(account, new ArrayList<>(pending));
		pending.clear();
		return done;
	}

	/**
	 * Sync v2: the lines a follower account doesn't journal (what it derived: the writer's come with the pull), taken
	 * out of a batch and remembered as work waiting for a writer.
	 */
	private List<StoredRecord> heldBack(String account, List<StoredRecord> lines)
	{
		boolean any = false;
		for (StoredRecord s : lines)
		{
			any |= SyncRoles.derived(s.getRecord());
		}
		if (!any || sync.writesAll(graph.cluster(Collections.singleton(account))))
		{
			return lines;
		}
		List<StoredRecord> kept = new ArrayList<>(lines.size());
		for (StoredRecord s : lines)
		{
			if (SyncRoles.derived(s.getRecord()))
			{
				sync.followerHeld++;
				sync.waitFor(account, s.getItems());
			}
			else
			{
				kept.add(s);
			}
		}
		return kept;
	}

	/** Whether a batch journaled here records an offer (a trade or a fill: the account is played on this PC). */
	private static boolean recordsOffer(List<StoredRecord> lines)
	{
		for (StoredRecord s : lines)
		{
			if (s.getRecord() instanceof TradeRecord || s.getRecord() instanceof FillRecord)
			{
				return true;
			}
		}
		return false;
	}

	void noteJournaled(LedgerRecord r, int[] tags)
	{
		if (r instanceof TransactionRecord)
		{
			TransactionRecord x = (TransactionRecord) r;
			if (earlyVoids != null && earlyVoids.remove(x.getId()))
			{
				return; // voided in a journal read earlier
			}
			if (x.getClosedAt() >= state.hotStart)
			{
				publisher.hotPut(x);
				publisher.hotItemPut(x.getId(), publisher.itemOfRecord(x, tags));
			}
			else
			{
				publisher.hotRemove(x.getId());
				publisher.hotItemRemove(x.getId());
			}
		}
		else if (r instanceof VoidRecord)
		{
			String id = ((VoidRecord) r).getTransactionId();
			if (publisher.hotRemove(id) == null && earlyVoids != null)
			{
				earlyVoids.add(id);
			}
			publisher.hotItemRemove(id);
		}
	}

}
