package com.flippingutilities.v2.ui;

import com.flippingutilities.itemview.GeLimitSource;
import com.flippingutilities.itemview.ItemCatalog;
import com.flippingutilities.itemview.MarketDataSource;
import com.flippingutilities.ui.itemview.ItemIcons;
import com.flippingutilities.v2.ui.model.CloudSource;
import com.flippingutilities.v2.ui.model.DataSource;
import com.flippingutilities.v2.ui.model.GeImportSource;
import com.flippingutilities.v2.ui.model.LedgerSource;
import com.flippingutilities.v2.ui.model.LiveSource;
import com.flippingutilities.v2.ui.model.MigrationSource;
import com.flippingutilities.v2.ui.model.OfferSetupSource;
import com.flippingutilities.v2.ui.model.RecipeEditorSource;
import com.flippingutilities.v2.ui.model.SidebarActions;
import com.flippingutilities.v2.ui.model.UnresolvedSource;
import java.time.Clock;
import java.time.ZoneId;
import java.util.function.LongSupplier;
import lombok.Builder;
import lombok.Value;

/**
 * Everything the 2.0 sidebar reads, in one place. Each field is a seam owned by another stream (see
 * docs/v2/sidebar.md); today they are filled by the v1 adapter ({@code v2.ui.v1}) or the sample data
 * ({@code v2.ui.sample}).
 */
@Value
@Builder(toBuilder = true)
public class SidebarSources
{
	LiveSource live;
	LedgerSource ledger;
	@Builder.Default
	UnresolvedSource unresolved = UnresolvedSource.NONE;
	@Builder.Default
	MigrationSource migration = MigrationSource.NONE;
	SidebarActions actions;
	/** Settings > "Offer setup hotkeys...": the offer editor's options (ProfileOptions). */
	@Builder.Default
	OfferSetupSource offerSetup = OfferSetupSource.NONE;
	/** Settings > "Custom recipes...": the user's own recipes (RecipeService). */
	@Builder.Default
	RecipeEditorSource recipes = RecipeEditorSource.NONE;
	/** The GE history tab's "add untracked trades" screen. */
	@Builder.Default
	GeImportSource geImport = GeImportSource.NONE;

	/** The osrs.cloud page and the header's button. */
	@Builder.Default
	CloudSource cloud = CloudSource.NONE;
	/** Settings > "Backup and data". */
	@Builder.Default
	DataSource data = DataSource.NONE;

	/** All GE items for the search (existing ItemManager-backed catalog). */
	ItemCatalog catalog;
	/** Item page prices and chart: wiki by default, papi only with login + consent. */
	MarketDataSource market;
	GeLimitSource limits;
	ItemIcons icons;

	/**
	 * Changes whenever any source's data changed. Polled once a second on the EDT, so it must be O(1) and thread
	 * safe (an AtomicLong, a volatile counter, a file mtime cached elsewhere…).
	 */
	LongSupplier version;

	@Builder.Default
	Clock clock = Clock.systemDefaultZone();

	public ZoneId zone()
	{
		return clock.getZone();
	}

	public long now()
	{
		return clock.millis();
	}
}
