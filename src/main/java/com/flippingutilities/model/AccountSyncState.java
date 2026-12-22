package com.flippingutilities.model;

import com.google.gson.annotations.SerializedName;
import lombok.Data;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Per-account sync outbox, persisted inside the account's json file so that it survives restarts and travels with
 * the data when another client reloads the file. Short keys keep the file small.
 */
@Data
public class AccountSyncState
{
	/** Ids of trades changed locally that still have to be pushed. */
	@SerializedName("d")
	private Set<String> dirty = new LinkedHashSet<>();

	/** Trades deleted in the plugin whose deletion still has to be pushed (deleted = true). */
	@SerializedName("t")
	private List<OfferEvent> tombstones = new ArrayList<>();

	/**
	 * The site user every local trade of this account was uploaded for. While it differs from the logged in user,
	 * every trade of the account is treated as dirty (the first-sync backport).
	 */
	@SerializedName("b")
	private String backfilledFor;

	public synchronized void markDirty(String tradeId)
	{
		if (tradeId != null)
		{
			dirty.add(tradeId);
		}
	}

	public synchronized void markDirty(Collection<String> tradeIds)
	{
		tradeIds.forEach(this::markDirty);
	}

	public synchronized void addTombstone(OfferEvent deletedTrade)
	{
		dirty.remove(deletedTrade.getUuid());
		tombstones.removeIf(t -> t.getUuid().equals(deletedTrade.getUuid()));
		tombstones.add(deletedTrade);
	}

	/** A copy for another thread to serialize: consistent with the synchronized changes above. */
	public synchronized AccountSyncState snapshot()
	{
		AccountSyncState copy = new AccountSyncState();
		copy.dirty = new LinkedHashSet<>(dirty);
		copy.tombstones = new ArrayList<>(tombstones.size());
		for (OfferEvent t : tombstones)
		{
			copy.tombstones.add(t.clone());
		}
		copy.backfilledFor = backfilledFor;
		return copy;
	}

	public boolean needsBackfill(String siteUserId)
	{
		return siteUserId != null && !siteUserId.equals(backfilledFor);
	}
}
