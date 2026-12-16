package com.flippingutilities.sync;

import com.flippingutilities.flips.FlipAlgorithm;
import com.flippingutilities.model.AccountData;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;

/** Runs data operations directly, keeps everything in memory. */
public class TestSyncHost implements SyncHost
{
	public String game = "osrs";
	public long generation;
	public boolean enabled = true;
	public final Map<String, AccountData> accounts = new LinkedHashMap<>();
	public SyncCursor cursor;
	public FlipAlgorithm algorithm = FlipAlgorithm.HYBRID;
	public Long cutover = 1_700_000_000_000L;
	public final Set<String> changedAccounts = new HashSet<>();
	public int historyChanges;
	public int dataThreadCalls;
	/** Accounts whose file 2.0 writes. */
	public final Set<String> ownedBy2 = new HashSet<>();

	@Override
	public boolean ownedBy2(String accountName)
	{
		return ownedBy2.contains(accountName);
	}

	@Override
	public String game()
	{
		return game;
	}

	@Override
	public long dataGeneration()
	{
		return generation;
	}

	@Override
	public boolean syncEnabled()
	{
		return enabled;
	}

	@Override
	public Map<String, AccountData> accounts()
	{
		return accounts;
	}

	@Override
	public <T> T onDataThread(Callable<T> op) throws Exception
	{
		dataThreadCalls++;
		return op.call();
	}

	@Override
	public SyncCursor loadCursor()
	{
		return cursor;
	}

	@Override
	public void saveCursor(SyncCursor cursor)
	{
		this.cursor = cursor;
	}

	@Override
	public String itemName(int itemId)
	{
		return "Item " + itemId;
	}

	@Override
	public int geLimit(int itemId)
	{
		return 100;
	}

	@Override
	public AccountData createAccount(String displayName)
	{
		AccountData data = new AccountData();
		accounts.put(displayName, data);
		return data;
	}

	@Override
	public void dataChanged(Set<String> accountNames, boolean historyChanged)
	{
		changedAccounts.addAll(accountNames);
		if (historyChanged)
		{
			historyChanges++;
		}
	}

	@Override
	public FlipAlgorithm localFlipAlgorithm()
	{
		return algorithm;
	}

	@Override
	public Long localHybridCutoverAt()
	{
		return cutover;
	}

	@Override
	public void applyRemotePrefs(FlipAlgorithm algorithm, Long hybridCutoverAt)
	{
		this.algorithm = algorithm;
		this.cutover = hybridCutoverAt;
	}
}
