package com.flippingutilities.v2.live;

import java.util.List;

/**
 * Source of {@link LiveSnapshot}s. Today {@link V1LiveSnapshotAdapter} builds them from the v1 history; the v2
 * ledger engine (W2) will implement this interface on its ledger thread and replace the adapter without any change
 * to the surfaces.
 * <p>
 * Threading contract: {@link #current()} is safe from any thread and O(1). Listeners are called on the provider's
 * own thread after a snapshot is published; they must hand any game or Swing work to the client thread / EDT.
 */
public interface LiveSnapshotProvider
{
	LiveSnapshot current();

	void addListener(Listener listener);

	void removeListener(Listener listener);

	interface Listener
	{
		/** A new snapshot was published. */
		default void onSnapshot(LiveSnapshot snapshot)
		{
		}

		/**
		 * Sales of the logged-in account that finished (completed, or cancelled with fills) since the previous
		 * snapshot, oldest first. Only sales seen finishing live are reported, never the history loaded at login.
		 */
		default void onSalesFinished(LiveSnapshot snapshot, List<SaleResult> sales)
		{
		}
	}
}
