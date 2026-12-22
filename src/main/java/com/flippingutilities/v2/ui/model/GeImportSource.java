package com.flippingutilities.v2.ui.model;

import java.util.Collections;
import java.util.List;
import java.util.Set;
import lombok.Value;

/**
 * The GE history tab's "add untracked trades" (the sidebar screen that opens with the in-game GE history): the tab's
 * entries with whether each one is tracked already, and writing the selected untracked ones into 2.0.
 * <p>
 * Threading: called on the sidebar worker, never on the EDT.
 */
public interface GeImportSource
{
	/** The tab last opened in game (its account's), each entry marked tracked or not; null before the tab was opened. */
	Snapshot tab();

	/**
	 * Writes the selected entries (indexes into the rows of the snapshot {@code tabId} named) that are still untracked,
	 * checked against the account's trades as they are now (a double click adds nothing twice). Fails, writing nothing,
	 * when the GE history was opened again since that snapshot (the indexes would point at other entries).
	 */
	ActionResult importRows(String tabId, Set<Integer> indexes);

	@Value
	class Row
	{
		int index;
		int itemId;
		String itemName;
		boolean buy;
		long qty;
		/** Pre-tax price each, as the tab shows it. */
		long priceEach;
		boolean tracked;
	}

	@Value
	class Snapshot
	{
		/** Which opening of the GE history this is (each opening has a new one). */
		String tabId;
		String accountName;
		List<Row> rows;
		/** Why nothing can be added (not recorded by 2.0 yet...), or null. */
		String unavailable;

		public long untracked()
		{
			return rows.stream().filter(r -> !r.isTracked()).count();
		}
	}

	GeImportSource NONE = new GeImportSource()
	{
		@Override
		public Snapshot tab()
		{
			return null;
		}

		@Override
		public ActionResult importRows(String tabId, Set<Integer> indexes)
		{
			return ActionResult.failed("Not available");
		}
	};

	/** An empty tab (tests, renders). */
	static Snapshot empty(String account)
	{
		return new Snapshot("empty", account, Collections.emptyList(), null);
	}
}
