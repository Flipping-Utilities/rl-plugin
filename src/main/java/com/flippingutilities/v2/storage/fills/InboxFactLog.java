package com.flippingutilities.v2.storage.fills;

import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.storage.AccountStore;
import com.flippingutilities.v2.storage.Inbox;
import com.flippingutilities.v2.storage.JournalEntry;
import com.flippingutilities.v2.storage.JournalLedgerStore;
import com.flippingutilities.v2.storage.JournalLines;
import com.flippingutilities.v2.storage.StorageHealth;
import java.io.IOException;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;

/**
 * The player's {@link FactLog} (docs/v2/multi-client.md): facts go to the account's inbox (player lease), reads are the
 * journal followed by the inbox batches the writer hasn't journaled yet. The inbox is read first: a batch the writer
 * journals (and acks) between the two reads is then read twice, never missed. The coalescer counts a fill once per
 * (trade, seq) and keeps the last trade line, like the engine.
 */
public final class InboxFactLog implements FactLog
{
	private final AccountStore store;
	private final Inbox inbox;
	/** Called after each append (the writer client journals its own inbox at once). */
	private final Runnable afterAppend;
	/** The writer client journals a batch itself when nothing older waits in the inbox, or null. */
	private final Direct direct;

	/**
	 * Journals a batch straight away instead of through the inbox: the client playing the account is also its writer
	 * and the inbox holds nothing older. Saves the inbox's fsync'd append, its read back and the ack (perf follow-up 2);
	 * the batch counts once its journal line is fsync'd, as through the inbox. False: append to the inbox instead.
	 */
	public interface Direct
	{
		boolean journal(List<AccountStore.Append> batch) throws IOException;

		/** True when the writer journaled everything in the inbox (reads then skip it: one stat, no ack read). */
		boolean drained();
	}

	public InboxFactLog(AccountStore store, Inbox inbox, Runnable afterAppend)
	{
		this(store, inbox, afterAppend, null);
	}

	public InboxFactLog(AccountStore store, Inbox inbox, Runnable afterAppend, Direct direct)
	{
		this.store = store;
		this.inbox = inbox;
		this.afterAppend = afterAppend;
		this.direct = direct;
	}

	public Inbox inbox()
	{
		return inbox;
	}

	@Override
	public String accountHash()
	{
		return store.accountHash();
	}

	@Override
	public StorageHealth health()
	{
		return store.health();
	}

	@Override
	public void append(List<? extends LedgerRecord> records) throws IOException
	{
		long now = store.options().now();
		List<AccountStore.Append> batch = new ArrayList<>(records.size());
		for (LedgerRecord r : records)
		{
			batch.add(new AccountStore.Append(r, now, null));
		}
		// (a price put right is two steps in the journal: it stays in the inbox until both are done)
		if (direct != null && !batch.isEmpty() && records.stream().noneMatch(r -> r instanceof FillRecord && EstimatedFills.isCorrection((FillRecord) r)))
		{
			Inbox.validate(batch);
			if (direct.journal(batch))
			{
				return;
			}
		}
		inbox.append(batch);
		if (afterAppend != null)
		{
			afterAppend.run();
		}
	}

	@Override
	public void loadItem(int itemId, AccountStore.Sink sink) throws IOException
	{
		List<JournalEntry> pending = pending();
		store.relist();
		store.loadItem(itemId, live(sink));
		for (JournalEntry e : pending)
		{
			for (int i : e.getItems())
			{
				if (i == itemId)
				{
					sink.accept(e);
					break;
				}
			}
		}
	}

	@Override
	public void loadAll(AccountStore.Sink sink) throws IOException
	{
		List<JournalEntry> pending = pending();
		store.relist();
		store.loadAll(live(sink));
		for (JournalEntry e : pending)
		{
			sink.accept(e);
		}
	}

	/** Without the lines sync replaced with the site's: the units of a fill would count twice. */
	private AccountStore.Sink live(AccountStore.Sink sink)
	{
		store.refreshState(); // another client can be the one that syncs
		java.util.Set<Long> dead = JournalLedgerStore.deadIn(store);
		return dead.isEmpty() ? sink : e ->
		{
			if (!dead.contains(e.getPosition()))
			{
				sink.accept(e);
			}
		};
	}

	private List<JournalEntry> pending() throws IOException
	{
		List<JournalEntry> out = new ArrayList<>();
		if (direct != null && direct.drained())
		{
			return out;
		}
		for (AccountStore.Append a : inbox.pending())
		{
			int[] items = a.getItems() != null ? a.getItems() : JournalLines.derivedItems(a.getRecord());
			out.add(new JournalEntry(YearMonth.now(java.time.ZoneOffset.UTC), -1, a.getArrivedAt(), items, a.getRecord(),
				false));
		}
		return out;
	}

	@Override
	public byte[] readFile(String name) throws IOException
	{
		return store.readFile(name);
	}

	@Override
	public void writeFile(String name, byte[] data, boolean durable) throws IOException
	{
		store.writePlayerFile(name, data, durable);
	}
}
