package com.flippingutilities.v2.storage.fills;

import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.storage.AccountStore;
import com.flippingutilities.v2.storage.StorageHealth;
import java.io.IOException;
import java.util.List;

/**
 * Where the {@link FillCoalescer} records an account's facts and reads back what is recorded: the account's journal
 * directly ({@link #of}), or, with several RuneLite clients, the account's inbox in front of the journal (the profile's
 * writer journals it; docs/v2/multi-client.md). Reads must include what was appended and isn't journaled yet.
 */
public interface FactLog
{
	String accountHash();

	StorageHealth health();

	/** Records facts arriving now: one batch, all or nothing. */
	void append(List<? extends LedgerRecord> records) throws IOException;

	/** Every line concerning an item, recorded so far (journal, then anything not journaled yet). */
	void loadItem(int itemId, AccountStore.Sink sink) throws IOException;

	/** Every line recorded so far. */
	void loadAll(AccountStore.Sink sink) throws IOException;

	/** A whole file of the account ({@code slots.json}), or null. */
	byte[] readFile(String name) throws IOException;

	/** Writes a whole file of the account ({@code slots.json}). */
	void writeFile(String name, byte[] data, boolean durable) throws IOException;

	/** The journal itself (single client, tests): needs the account's writer lease. */
	static FactLog of(AccountStore store)
	{
		return new FactLog()
		{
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
				store.append(records);
			}

			@Override
			public void loadItem(int itemId, AccountStore.Sink sink) throws IOException
			{
				store.loadItem(itemId, sink);
			}

			@Override
			public void loadAll(AccountStore.Sink sink) throws IOException
			{
				store.loadAll(sink);
			}

			@Override
			public byte[] readFile(String name) throws IOException
			{
				return store.readFile(name);
			}

			@Override
			public void writeFile(String name, byte[] data, boolean durable) throws IOException
			{
				store.writeFile(name, data, durable);
			}
		};
	}
}
