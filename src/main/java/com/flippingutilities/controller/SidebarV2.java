package com.flippingutilities.controller;

import com.flippingutilities.itemview.MarketQuote;
import com.flippingutilities.itemview.MarketSourceSelector;
import com.flippingutilities.itemview.PapiMarketSource;
import com.flippingutilities.itemview.RuneLiteItemCatalog;
import com.flippingutilities.itemview.WikiMarketSource;
import com.flippingutilities.model.AccountData;
import com.flippingutilities.ui.itemview.ItemIcons;
import com.flippingutilities.ui.login.LoginPanel;
import com.flippingutilities.ui.uiutilities.UIUtilities;
import com.flippingutilities.v2.data.V1DataModel;
import com.flippingutilities.v2.data.ui.DataScreen;
import com.flippingutilities.v2.live.LiveSnapshot;
import com.flippingutilities.v2.live.MarketPrices;
import com.flippingutilities.v2.ui.SidebarController;
import com.flippingutilities.v2.ui.SidebarHost;
import com.flippingutilities.v2.ui.SidebarPanel;
import com.flippingutilities.v2.ui.SidebarSources;
import com.flippingutilities.v2.ui.SidebarViewState;
import com.flippingutilities.v2.ui.v1.V1SidebarSource;
import java.awt.Dimension;
import java.time.Clock;
import java.time.ZoneId;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;
import javax.swing.JDialog;
import javax.swing.SwingUtilities;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.ui.PluginPanel;

/**
 * Builds the 2.0 sidebar for the plugin: the v1 adapter + W11 snapshot as sources, the item catalog and prices
 * (wiki by default, papi when logged in to osrs.cloud), and the plugin-side host (profile, settings, classic
 * switch). Kept out of {@link FlippingPlugin} so its wiring stays a few lines.
 */
@Slf4j
final class SidebarV2
{
	private final FlippingPlugin plugin;
	private final ConfigManager configManager;
	private final ExecutorService worker;
	private final SidebarPanel panel;
	private final SidebarViewState state;
	private JDialog loginModal;
	private JDialog dataModal;
	private DataScreen dataScreen;

	SidebarV2(FlippingPlugin plugin, ConfigManager configManager, LoginPanel loginPanel)
	{
		this.plugin = plugin;
		this.configManager = configManager;
		this.worker = Executors.newSingleThreadExecutor(r ->
		{
			Thread t = new Thread(r, "flipping-sidebar");
			t.setDaemon(true);
			return t;
		});
		this.state = SidebarViewState.fromJson(plugin.gson, plugin.getConfig().sidebarState());

		V1SidebarSource v1 = new V1SidebarSource(new V1Host(), System::currentTimeMillis);
		Function<Integer, MarketQuote> liveQuotes = id ->
		{
			MarketPrices m = plugin.getLiveLoop().snapshot().market(id);
			return m == null ? null : new MarketQuote(m.hasHigh() ? m.getHigh() : null, m.hasLow() ? m.getLow() : null,
				m.hasHigh() ? m.getHighTime() : null, m.hasLow() ? m.getLowTime() : null, null);
		};
		WikiMarketSource wiki = new WikiMarketSource(plugin.getTimeseriesFetcher(), liveQuotes);
		MarketSourceSelector market = new MarketSourceSelector(
			() -> plugin.getOsrsCloud() != null && plugin.getOsrsCloud().isLoggedIn(),
			// papi consent is its own setting (Privacy & sync > Prices from osrs.cloud, off by default); being logged in
			// alone makes OsrsCloudAccess.isAllowed() true, so it is not consent
			() -> plugin.getConfig().pricesFromOsrsCloud()
				&& plugin.getOsrsCloudAccess() != null && plugin.getOsrsCloudAccess().isAllowed(),
			plugin::getCurrentWikiDataSource, wiki,
			base -> new PapiMarketSource(plugin.getHttpClient(), plugin.gson, base, Clock.systemUTC(), liveQuotes));

		SidebarSources sources = SidebarSources.builder()
			.live(v1).ledger(v1).actions(v1)
			.catalog(new RuneLiteItemCatalog(plugin.getItemManager()))
			.market(market)
			.icons(ItemIcons.of(plugin.getItemManager()))
			.version(v1::version)
			.build();
		SidebarController ctl = new SidebarController(sources, state, this::save, worker, SwingUtilities::invokeLater);
		panel = new SidebarPanel(ctl, new Host(loginPanel));
	}

	PluginPanel panel()
	{
		return panel;
	}

	/** #54: the item looked at in the GE search / offer setup. Called on the client thread. */
	void focusGeItem(int itemId, String name)
	{
		SwingUtilities.invokeLater(() -> panel.focusGeItem(itemId, name));
	}

	void clearGeItem()
	{
		SwingUtilities.invokeLater(panel::clearGeItem);
	}

	void shutDown()
	{
		panel.stop();
		worker.shutdownNow();
	}

	private void save(SidebarViewState s)
	{
		String json = s.toJson(plugin.gson);
		worker.execute(() -> configManager.setConfiguration(FlippingPlugin.CONFIG_GROUP, "sidebarState", json));
	}

	/** v1 data + W11 snapshot for the adapter. */
	private final class V1Host implements V1SidebarSource.Host
	{
		@Override
		public Map<String, AccountData> accounts()
		{
			DataHandler data = plugin.getDataHandler();
			return data == null ? Collections.emptyMap() : data.accountsForSync();
		}

		@Override
		public String loggedInAccount()
		{
			return plugin.getCurrentlyLoggedInAccount();
		}

		@Override
		public LiveSnapshot live()
		{
			return plugin.getLiveLoop().snapshot();
		}

		@Override
		public long idleMs()
		{
			return plugin.getLiveLoop().idleMs();
		}

		@Override
		public void markChanged(String displayName)
		{
			DataHandler data = plugin.getDataHandler();
			if (data != null)
			{
				data.markDataAsHavingChanged(displayName);
			}
		}

		@Override
		public Long hiddenBefore(String accountId)
		{
			return state.getHiddenBefore().get(accountId);
		}

		@Override
		public void setHiddenBefore(String accountId, Long ms)
		{
			if (ms == null)
			{
				state.getHiddenBefore().remove(accountId);
			}
			else
			{
				state.getHiddenBefore().put(accountId, ms);
			}
			save(state);
		}

		@Override
		public String game()
		{
			return null;
		}

		@Override
		public ZoneId zone()
		{
			return ZoneId.systemDefault();
		}
	}

	/** Profile button, settings and the classic switch. */
	private final class Host implements SidebarHost
	{
		private final LoginPanel loginPanel;

		Host(LoginPanel loginPanel)
		{
			this.loginPanel = loginPanel;
		}

		@Override
		public String version()
		{
			return "2.0";
		}

		@Override
		public boolean signedIn()
		{
			return plugin.getApiAuthHandler() != null && plugin.getApiAuthHandler().isHasValidJWT();
		}

		@Override
		public void openProfile()
		{
			if (loginPanel == null)
			{
				return;
			}
			if (loginModal == null)
			{
				loginModal = UIUtilities.createModalFromPanel(panel, loginPanel);
			}
			loginModal.pack();
			loginModal.setLocationRelativeTo(panel);
			loginModal.setVisible(true);
		}

		@Override
		public void openData()
		{
			if (dataModal == null)
			{
				dataScreen = new DataScreen(new V1DataModel(plugin), plugin.getExecutor(), null);
				dataScreen.setPreferredSize(new Dimension(PluginPanel.PANEL_WIDTH + 17, 640));
				dataModal = UIUtilities.createModalFromPanel(panel, dataScreen);
				dataModal.setTitle("Flipping Utilities: data");
			}
			dataScreen.rebuild();
			dataModal.pack();
			dataModal.setLocationRelativeTo(panel);
			dataModal.setVisible(true);
		}

		@Override
		public void useClassicSidebar()
		{
			configManager.setConfiguration(FlippingPlugin.CONFIG_GROUP, "classicSidebar", true);
		}
	}
}
