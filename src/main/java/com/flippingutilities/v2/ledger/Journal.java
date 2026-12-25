package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.RecordValidator;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.VoidRecord;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;

/**
 * Writes lines to the accounts' journals and keeps the engine's view in step with what was written: choices are
 * held, the hot window takes the transactions and voids, item change counters move. A follower account holds back
 * what it derives ({@link #ownLines}); local mode makes an account a writer once an offer is recorded.
 */
@Slf4j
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
			Map<String, List<StoredRecord>> others = new LinkedHashMap<>();
			List<StoredRecord> done = write(account, ownLines(account, lines, others));
			for (Map.Entry<String, List<StoredRecord>> e : others.entrySet())
			{
				write(e.getKey(), e.getValue());
			}
			return done;
		}
		return write(account, lines);
	}

	private List<StoredRecord> write(String account, List<StoredRecord> lines) throws IOException
	{
		if (lines.isEmpty())
		{
			return lines;
		}
		List<StoredRecord> done;
		try
		{
			done = append(account, lines);
		}
		catch (IllegalArgumentException e)
		{
			// a result this engine made that the files refuse: left out, or this account couldn't be opened or changed any more. It is
			// made again at every start, so a version that makes it right writes it
			List<StoredRecord> good = lines.stream().filter(s -> !derived(s.getRecord()) || RecordValidator.isValid(s.getRecord()))
				.collect(Collectors.toList());
			if (good.size() == lines.size())
			{
				throw e;
			}
			log.error("{} results couldn't be written: {}", lines.size() - good.size(), e.getMessage());
			done = good.isEmpty() ? Collections.emptyList() : append(account, good);
		}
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

	private List<StoredRecord> append(String account, List<StoredRecord> lines) throws IOException
	{
		return sync.journalingRemote ? state.store.appendRemote(account, lines) : state.store.append(account, lines);
	}

	private static boolean derived(LedgerRecord r)
	{
		return r instanceof TransactionRecord && (!ItemTags.isLegacy(r) || ((TransactionRecord) r).isMadeAgain())
			|| r instanceof MovementRecord && ((MovementRecord) r).getOrigin() == Origin.ENGINE;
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
	 * Sync v2: each result goes by the account it belongs to, whatever it follows from: a trade or a choice of one account can change
	 * the results of another one that is linked with it. The lines that go into this account's journal are returned, those of the other
	 * accounts written here are put in {@code others}, for their own journals, and what another PC writes waits for that ({@link
	 * SyncRoles}). The owner comes from the line, not from the links known here: the first line that links two accounts is in the batch.
	 */
	private List<StoredRecord> ownLines(String account, List<StoredRecord> lines, Map<String, List<StoredRecord>> others) throws IOException
	{
		List<StoredRecord> own = new ArrayList<>(lines.size());
		for (StoredRecord s : lines)
		{
			String owner = SyncRoles.derived(s.getRecord()) ? ownerOf(account, s, lines) : null;
			if (owner == null || owner.equals(account) && sync.writesResults(owner))
			{
				own.add(s);
			}
			else if (sync.writesResults(owner) && state.store.isHere(owner))
			{
				others.computeIfAbsent(owner, k -> new ArrayList<>()).add(s);
			}
			else
			{
				sync.followerHeld++;
				sync.resultsWait(owner, s.getItems());
			}
		}
		return own;
	}

	/** Whose result a derived line is. A void names only the result, and one older than the hot window is looked up in the journals. */
	private String ownerOf(String account, StoredRecord line, List<StoredRecord> batch) throws IOException
	{
		LedgerRecord r = line.getRecord();
		if (r instanceof MovementRecord)
		{
			return orElse(((MovementRecord) r).getAccount(), account);
		}
		if (r instanceof TransactionRecord)
		{
			return orElse(((TransactionRecord) r).getAccount(), account);
		}
		Set<String> linked = graph.everLinked(Collections.singleton(account));
		if (linked.size() == 1)
		{
			return account;
		}
		String id = ((VoidRecord) r).getTransactionId();
		TransactionRecord x = state.hotTx.get(id);
		for (StoredRecord s : batch)
		{
			if (x == null && s.getRecord() instanceof TransactionRecord && ((TransactionRecord) s.getRecord()).getId().equals(id))
			{
				x = (TransactionRecord) s.getRecord();
			}
		}
		if (x != null)
		{
			return orElse(x.getAccount(), account);
		}
		String[] found = {account};
		for (String a : linked)
		{
			for (int item : line.getItems())
			{
				state.store.loadItem(a, item, s -> {
					if (s.getRecord() instanceof TransactionRecord && ((TransactionRecord) s.getRecord()).getId().equals(id))
					{
						found[0] = orElse(((TransactionRecord) s.getRecord()).getAccount(), account);
					}
				});
			}
		}
		return found[0];
	}

	private static String orElse(String account, String other)
	{
		return account != null ? account : other;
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
