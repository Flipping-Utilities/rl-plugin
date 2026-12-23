package com.flippingutilities.v2.ui.model;

import java.util.List;

/**
 * History-side data: accounts, period totals, holdings by type, an item's History. Seam for the W2 ledger snapshots
 * (period totals from {@code totals.json.gz}, holdings from {@code lots.json.gz}, per-item transactions).
 * <p>
 * Threading: called on the sidebar worker thread, never on the EDT. May read journals; must not re-match trades
 * (reads locked transactions only), so repeated calls are cheap and stable.
 */
public interface LedgerSource
{
	/** Known accounts, the logged-in one flagged. */
	List<AccountRef> accounts();

	/** Start of the session of the scoped account (login or the last Reset session). */
	long sessionStartMs(AccountScope scope);

	ProfitSnapshot profit(AccountScope scope, Period period, long nowMs);

	HoldingsSnapshot holdings(AccountScope scope, long nowMs);

	ItemPageSnapshot item(AccountScope scope, int itemId, ItemQuery query, long nowMs);

	/** Every item these accounts traded or hold, in no order: what the search puts first. Cheap to ask again. */
	List<SearchHit> traded(AccountScope scope);
}
