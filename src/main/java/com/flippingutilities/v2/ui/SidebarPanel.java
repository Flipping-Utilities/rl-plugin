package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.Glyph;
import com.flippingutilities.v2.ui.components.HeaderButton;
import com.flippingutilities.v2.ui.components.IconButton;
import com.flippingutilities.v2.ui.components.MenuButton;
import com.flippingutilities.v2.ui.components.SearchField;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.TabStrip;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Toast;
import com.flippingutilities.v2.ui.components.Txt;
import com.flippingutilities.v2.ui.components.Ui;
import com.flippingutilities.v2.ui.geimport.GeImportScreen;
import com.flippingutilities.v2.ui.model.AccountRef;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.CloudSnapshot;
import com.flippingutilities.v2.ui.offer.OfferSetupScreen;
import com.flippingutilities.v2.ui.recipes.CustomRecipesScreen;
import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.KeyboardFocusManager;
import java.awt.event.ActionEvent;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import javax.swing.AbstractAction;
import javax.swing.BorderFactory;
import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.KeyStroke;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.border.EmptyBorder;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.ui.PluginPanel;

/**
 * The Flipping Utilities 2.0 side panel (mockup 07): account row with the osrs.cloud sign-in,
 * then the two tabs (Trade · Profit) and the item search in one line on every page, and drill-in pages with a back. Data comes from
 * {@link SidebarSources} through a {@link SidebarController}; this class only routes and polls.
 * <p>
 * Refresh: a 1 s Swing timer (only while the panel is showing) compares {@code sources.version} and refreshes the
 * visible screen when data changed, plus once a minute for relative times. Screens update their components in place,
 * so a refresh never resets scroll, expanded rows or the selected period.
 */
@Slf4j
public class SidebarPanel extends PluginPanel implements Nav
{
	static final String TRADE = SidebarViewState.TAB_TRADE;
	static final String PROFIT = SidebarViewState.TAB_PROFIT;
	static final String ITEM = "item";
	static final String HOLDINGS = "holdings";
	static final String UNRESOLVED = "unresolved";
	static final String UNRESOLVED_DETAIL = "unresolvedDetail";
	static final String UNRESOLVED_GROUP = "unresolvedGroup";
	static final String UNRESOLVED_OLDER = "unresolvedOlder";
	static final String UNRESOLVED_RESOLVED = "unresolvedResolved";
	static final String SWAP = "swap";
	static final String TAKE_BACK = "takeBack";
	static final String MAKE_FROM = "makeFrom";
	static final String SETTINGS = "settings";
	static final String CLOUD = "cloud";
	static final String DATA = "data";
	static final String SEARCH = "search";
	static final String OFFER_SETUP = "offerSetup";
	static final String CUSTOM_RECIPES = "customRecipes";
	static final String GE_IMPORT = "geImport";
	private static final int MINUTE_TICKS = 60;

	private final SidebarController ctl;
	private final SidebarHost host;
	private final CardLayout cards = new CardLayout();
	private final JPanel deck = new JPanel(cards);
	/** Every page, by card. A page is built the first time it shows ({@link #screen}): together they take most of a second. */
	private final Map<String, Supplier<Screen>> pages = new HashMap<>();
	private final Map<String, Screen> screens = new HashMap<>();
	private final MenuButton account = new MenuButton("Loading…");
	private final HeaderButton profile = new HeaderButton(this::openCloud);
	private final SearchField searchField = new SearchField("Search any item…", "Search item…", "Search…");
	private final JPanel geChip;
	private final Txt geChipName = Txt.small("", Theme.TEXT);
	private final TabStrip tabs = new TabStrip();
	private final Toast toast = new Toast();
	private final Timer timer;
	private final Deque<Entry> stack = new ArrayDeque<>();
	private Entry current;
	private long lastVersion = Long.MIN_VALUE;
	private int ticks;
	private Integer geItem;
	private List<AccountRef> shownAccounts;

	/** One page of the navigation stack. */
	private static final class Entry
	{
		final String card;
		final int itemId;
		final String itemName;
		final String key;
		/** What had the keyboard focus when another page opened over this one. */
		Component focus;

		Entry(String card, int itemId, String itemName, String key)
		{
			this.card = card;
			this.itemId = itemId;
			this.itemName = itemName;
			this.key = key;
		}
	}

	public SidebarPanel(SidebarController ctl, SidebarHost host)
	{
		super(false);
		this.ctl = ctl;
		this.host = host == null ? SidebarHost.NONE : host;
		setLayout(new BorderLayout());
		setBackground(Theme.BG);

		pages.put(TRADE, () -> new TradeTab(ctl, this));
		pages.put(PROFIT, () -> new ProfitTab(ctl, this));
		pages.put(ITEM, () -> new ItemScreen(ctl, this));
		pages.put(HOLDINGS, () -> new HoldingsScreen(ctl, this));
		pages.put(UNRESOLVED, () -> new UnresolvedScreen(ctl, this));
		pages.put(UNRESOLVED_DETAIL, () -> new UnresolvedDetailScreen(ctl, this));
		pages.put(UNRESOLVED_GROUP, () -> new UnresolvedGroupScreen(ctl, this));
		pages.put(UNRESOLVED_OLDER, () -> new UnresolvedOlderScreen(ctl, this));
		pages.put(UNRESOLVED_RESOLVED, () -> new UnresolvedResolvedScreen(ctl, this));
		pages.put(SWAP, () -> new SwapScreen(ctl, this));
		pages.put(TAKE_BACK, () -> new TakeBackScreen(ctl, this));
		pages.put(MAKE_FROM, () -> new MakeFromScreen(ctl, this));
		pages.put(SETTINGS, () -> new SettingsScreen(ctl, this, this.host));
		pages.put(CLOUD, () -> new CloudScreen(ctl, this));
		pages.put(DATA, () -> new DataScreen(ctl, this));
		pages.put(SEARCH, () -> new SearchScreen(ctl, this));
		pages.put(OFFER_SETUP, () -> new OfferSetupScreen(ctl, this));
		pages.put(CUSTOM_RECIPES, () -> new CustomRecipesScreen(ctl, this));
		pages.put(GE_IMPORT, () -> new GeImportScreen(ctl, this));

		// Header, two lines on every page so nothing below it moves: whose offers these are, then where to go.
		Stack header = new Stack(3, Theme.BG);
		header.setBorder(new EmptyBorder(3, Theme.PAD, 0, Theme.PAD));
		HeaderButton more = new HeaderButton(this::openSettings).set(Glyph.GEAR, null, "Settings, backup and help");
		header.add(Ui.row(null, account, Ui.row(null, profile, more, Theme.GAP), Theme.GAP));

		searchField.onChange(this::onSearch).onEnter(() -> this.<SearchScreen>screen(SEARCH).openFirst())
			.onMove(by -> this.<SearchScreen>screen(SEARCH).move(by));
		searchField.setToolTipText("Ctrl+F");
		tabs.add(TRADE, "Trade", false).add(PROFIT, "Profit", true);
		tabs.onSelect(this::showTab);
		// in the search's place, next to the tabs; blue, because the item came from the game
		geChip = new JPanel(new BorderLayout(2, 0));
		geChip.setBackground(Theme.INFO_BG);
		geChip.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(Theme.INFO_EDGE), new EmptyBorder(0, 5, 0, 0)));
		IconButton geClear = new IconButton(22, 22, 10).set(Glyph.CROSS, Theme.LIGHT, "Clear: back to search");
		geClear.onPress(this::clearGeItem);
		geChip.add(geChipName, BorderLayout.CENTER);
		geChip.add(geClear, BorderLayout.EAST);
		geChip.setVisible(false);
		header.add(Ui.row(tabs, new Stack(0).with(searchField, geChip), null, Theme.GAP));
		add(header, BorderLayout.NORTH);

		JPanel center = new JPanel(new BorderLayout());
		center.setBackground(Theme.BG);
		deck.setBackground(Theme.BG);
		center.add(deck, BorderLayout.CENTER);
		JPanel toastHolder = new JPanel(new BorderLayout())
		{
			@Override
			public Dimension getPreferredSize()
			{
				// its border alone would take room from every screen
				return toast.isVisible() ? super.getPreferredSize() : new Dimension();
			}
		};
		toastHolder.setOpaque(false);
		// with the toast's 26 px: exactly the bar it stands in for on the Trade and the Profit tab
		toastHolder.setBorder(new EmptyBorder(1, Theme.PAD, 2, Theme.PAD));
		toast.onShown(shown -> screens.values().forEach(s -> s.toastShown(shown)));
		toastHolder.add(toast, BorderLayout.CENTER);
		center.add(toastHolder, BorderLayout.SOUTH);
		add(center, BorderLayout.CENTER);

		ctl.onToast(this::toast);
		ctl.onAfterEdit(this::refreshVisible);
		ctl.onBusy(() -> visible().busyChanged());
		bindKeys();

		timer = new Timer(1000, e -> tick());
		timer.setInitialDelay(0);

		String startTab = PROFIT.equals(ctl.state().getTab()) ? PROFIT : TRADE;
		current = new Entry(startTab, 0, null, null);
		tabs.setSelected(startTab);
		updateProfile();
	}

	/** The page of a card, built now when this is its first use. */
	@SuppressWarnings("unchecked")
	<S extends Screen> S screen(String card)
	{
		Screen s = screens.get(card);
		if (s == null)
		{
			s = pages.get(card).get();
			screens.put(card, s);
			deck.add(s, card);
			s.toastShown(toast.isVisible());
		}
		return (S) s;
	}

	private <S extends Screen> S show(String card)
	{
		S s = screen(card);
		cards.show(deck, card);
		return s;
	}

	private void bindKeys()
	{
		bind(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "v2-back");
		bind(KeyStroke.getKeyStroke(KeyEvent.VK_LEFT, InputEvent.ALT_DOWN_MASK), "v2-back");
		getActionMap().put("v2-back", new AbstractAction()
		{
			@Override
			public void actionPerformed(ActionEvent e)
			{
				if (isSearching())
				{
					searchField.setText("");
				}
				else if (!stack.isEmpty())
				{
					back();
				}
			}
		});
		bind(KeyStroke.getKeyStroke(KeyEvent.VK_F, InputEvent.CTRL_DOWN_MASK), "v2-search");
		getActionMap().put("v2-search", new AbstractAction()
		{
			@Override
			public void actionPerformed(ActionEvent e)
			{
				searchField.field().requestFocusInWindow();
			}
		});
	}

	private void bind(KeyStroke key, String action)
	{
		getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(key, action);
	}

	// ---- lifecycle -------------------------------------------------------------------------------------------

	/** Start polling (call from {@code onActivate}, or when the panel becomes visible). */
	public void start()
	{
		show(currentCard());
		lastVersion = Long.MIN_VALUE;
		timer.start();
	}

	public void stop()
	{
		timer.stop();
	}

	@Override
	public void onActivate()
	{
		start();
	}

	@Override
	public void onDeactivate()
	{
		stop();
	}

	private void tick()
	{
		long v = ctl.sources().getVersion() == null ? 0 : ctl.sources().getVersion().getAsLong();
		boolean minute = ++ticks % MINUTE_TICKS == 0;
		if (v != lastVersion || minute)
		{
			lastVersion = v;
			refreshAll();
		}
	}

	/** Reload accounts, the badge and the visible screen. Safe to call any time on the EDT. */
	public void refreshAll()
	{
		ctl.load("accounts", () -> ctl.sources().getLedger().accounts(), this::bindAccounts);
		refreshVisible();
	}

	private void refreshVisible()
	{
		visible().refresh();
		ctl.load("badge", () -> ctl.sources().getUnresolved().unresolved(ctl.scope()), u ->
			tabs.setBadge(PROFIT, u.getNewCount(), u.getNewCount() + " new " + (u.getNewCount() == 1 ? "sale" : "sales")
				+ " to review in Profit"));
		updateProfile();
	}

	Screen visible()
	{
		return screen(currentCard());
	}

	private void bindAccounts(List<AccountRef> accounts)
	{
		ctl.setAccounts(accounts);
		if (!Objects.equals(accounts, shownAccounts))
		{
			shownAccounts = accounts;
			account.clearOptions();
			for (AccountRef a : accounts)
			{
				account.option(a.getDisplayName() + (a.isLoggedIn() ? "  (logged in)" : a.getNote() != null ? "  (loads at login)" : ""), () -> selectAccount(a.getId(), false));
			}
			if (accounts.size() > 1)
			{
				account.option("All accounts", () -> selectAccount(null, true));
			}
		}
		AccountRef a = ctl.scopedAccount();
		account.setText(a == null ? (accounts.isEmpty() ? "No account yet" : "All accounts") : a.getDisplayName());
		if (a == null)
		{
			account.setState(null, null, null);
			account.setToolTipText(accounts.isEmpty() ? "Log in to start tracking" : "Every account together");
			return;
		}
		account.setState(a.isLoggedIn() ? Glyph.ONLINE : Glyph.OFFLINE, a.isLoggedIn() ? Theme.TEXT : Theme.LIGHT,
			a.isLoggedIn() ? null : "logged out");
		account.setToolTipText((a.isLoggedIn() ? "Logged in" : "Logged out") + (a.tooltip() == null ? "" : ". " + a.tooltip()));
	}

	private void selectAccount(String id, boolean all)
	{
		ctl.state().setAccountId(id);
		ctl.state().setAllAccounts(all);
		ctl.save();
		bindAccounts(ctl.accounts());
		refreshVisible();
	}

	private void updateProfile()
	{
		CloudSnapshot c = ctl.sources().getCloud().cloud();
		profile.set(CloudWords.glyph(c), CloudWords.word(c), "osrs.cloud: " + CloudWords.state(c, ctl.sources().now()))
			.color(CloudWords.attention(c) ? Theme.WARN : Theme.TEXT);
	}

	// ---- search and the GE chip ------------------------------------------------------------------------------

	private boolean isSearching()
	{
		return geItem == null && !searchField.getText().trim().isEmpty();
	}

	private void onSearch(String text)
	{
		if (text.trim().isEmpty())
		{
			// back to the page under the search, as it was (no reload of its selection or scroll)
			tabs.setAway(!onTab());
			show(current.card).refresh();
			revalidate();
			return;
		}
		tabs.setAway(true);
		this.<SearchScreen>show(SEARCH).setQuery(text);
		revalidate();
	}

	/**
	 * #54: the player is looking at an item in the in-game GE search. The item takes over the search field as a
	 * clearable chip and its page opens; clearing the chip goes back to where you were.
	 */
	public void focusGeItem(int itemId, String name)
	{
		if (geItem != null && geItem == itemId)
		{
			return;
		}
		boolean replace = geItem != null && ITEM.equals(current.card);
		geItem = itemId;
		searchField.setTextQuietly("");
		searchField.setVisible(false);
		geChipName.segs(Seg.of("GE: ", Theme.INFO), Seg.of(name, Theme.TEXT));
		geChipName.setToolTipText(name + ", the item you look at in the Grand Exchange");
		geChip.setVisible(true);
		if (replace)
		{
			current = new Entry(ITEM, itemId, name, null);
			showCurrent();
		}
		else
		{
			openItem(itemId, name);
		}
		revalidate();
		repaint();
	}

	/** The GE search closed, or the chip's cross. */
	public void clearGeItem()
	{
		if (geItem == null)
		{
			return;
		}
		int id = geItem;
		geItem = null;
		geChip.setVisible(false);
		searchField.setVisible(true);
		if (ITEM.equals(current.card) && current.itemId == id && !stack.isEmpty())
		{
			back();
		}
		revalidate();
		repaint();
	}

	// ---- Nav -------------------------------------------------------------------------------------------------

	@Override
	public void showTab(String tab)
	{
		String t = PROFIT.equals(tab) ? PROFIT : TRADE;
		stack.clear();
		searchField.setTextQuietly("");
		current = new Entry(t, 0, null, null);
		tabs.setSelected(t);
		if (!t.equals(ctl.state().getTab()))
		{
			ctl.state().setTab(t);
			ctl.save();
		}
		showCurrent();
	}

	@Override
	public void openItem(int itemId, String name)
	{
		push(new Entry(ITEM, itemId, name, null));
	}

	@Override
	public void openHoldings()
	{
		openHolding(0);
	}

	@Override
	public void openHolding(int itemId)
	{
		this.<HoldingsScreen>screen(HOLDINGS).opened(itemId);
		push(new Entry(HOLDINGS, 0, null, null));
	}

	@Override
	public void openUnresolved()
	{
		push(new Entry(UNRESOLVED, 0, null, null));
	}

	@Override
	public void openUnresolvedDetail(String key)
	{
		push(new Entry(UNRESOLVED_DETAIL, 0, null, key));
	}

	@Override
	public void showUnresolvedDetail(String key)
	{
		if (!UNRESOLVED_DETAIL.equals(current.card))
		{
			openUnresolvedDetail(key);
			return;
		}
		current = new Entry(UNRESOLVED_DETAIL, 0, null, key);
		showCurrent();
	}

	@Override
	public void openUnresolvedGroup(String groupKey)
	{
		push(new Entry(UNRESOLVED_GROUP, 0, null, groupKey));
	}

	@Override
	public void openUnresolvedOlder()
	{
		push(new Entry(UNRESOLVED_OLDER, 0, null, null));
	}

	@Override
	public void openUnresolvedResolved()
	{
		push(new Entry(UNRESOLVED_RESOLVED, 0, null, null));
	}

	@Override
	public void openSwap(int itemId, String itemName, String historyKey)
	{
		push(new Entry(SWAP, itemId, itemName, historyKey));
	}

	@Override
	public void openTakeBack(int itemId, String itemName, String historyKey)
	{
		push(new Entry(TAKE_BACK, itemId, itemName, historyKey));
	}

	@Override
	public void openMakeFrom(int itemId, String itemName, String historyKey)
	{
		push(new Entry(MAKE_FROM, itemId, itemName, historyKey));
	}

	@Override
	public void openSettings()
	{
		push(new Entry(SETTINGS, 0, null, null));
	}

	@Override
	public void openCloud()
	{
		push(new Entry(CLOUD, 0, null, null));
	}

	@Override
	public void openData()
	{
		push(new Entry(DATA, 0, null, null));
	}

	@Override
	public void openOldName(String accountId)
	{
		String id = accountId;
		if (id == null)
		{
			AccountRef a = ctl.scopedAccount();
			id = a != null ? a.getId() : ctl.accounts().stream().filter(AccountRef::isLoggedIn).map(AccountRef::getId).findFirst().orElse(null);
		}
		if (id != null && !AccountScope.of(id).equals(ctl.scope()))
		{
			selectAccount(id, false);
		}
		openData();
		if (id != null)
		{
			this.<DataScreen>screen(DATA).openOldName(id);
		}
	}

	@Override
	public void openOfferSetup()
	{
		push(new Entry(OFFER_SETUP, 0, null, null));
	}

	@Override
	public void openCustomRecipes()
	{
		push(new Entry(CUSTOM_RECIPES, 0, null, null));
	}

	@Override
	public void openGeImport()
	{
		push(new Entry(GE_IMPORT, 0, null, null));
	}

	@Override
	public void back()
	{
		if (stack.isEmpty())
		{
			showTab(ctl.state().getTab());
			return;
		}
		boolean keyboard = focusOwner() != null;
		current = stack.pop();
		showCurrent();
		if (keyboard && current.focus != null)
		{
			// back to the row you came from; never when the player is typing in the game
			current.focus.requestFocusInWindow();
		}
	}

	/** What has the keyboard focus inside the sidebar, or null. */
	private Component focusOwner()
	{
		Component c = KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner();
		return c != null && SwingUtilities.isDescendingFrom(c, this) ? c : null;
	}

	@Override
	public void openMigration()
	{
		host.openMigration(ctl.scope().getAccountId());
	}

	@Override
	public void say(String message)
	{
		toast.show(message, true, null);
	}

	private void push(Entry e)
	{
		if (isSearching())
		{
			searchField.setTextQuietly("");
		}
		if (!sameAs(current, e))
		{
			current.focus = focusOwner();
			stack.push(current);
		}
		current = e;
		showCurrent();
	}

	private static boolean sameAs(Entry a, Entry b)
	{
		return a.card.equals(b.card) && a.itemId == b.itemId && Objects.equals(a.key, b.key);
	}

	private void showCurrent()
	{
		Entry e = current;
		tabs.setAway(!onTab());
		switch (e.card)
		{
			case ITEM:
				this.<ItemScreen>show(ITEM).show(e.itemId, e.itemName);
				break;
			case UNRESOLVED_DETAIL:
				this.<UnresolvedDetailScreen>show(UNRESOLVED_DETAIL).show(e.key);
				break;
			case UNRESOLVED_GROUP:
				this.<UnresolvedGroupScreen>show(UNRESOLVED_GROUP).show(e.key);
				break;
			case UNRESOLVED:
				this.<UnresolvedScreen>show(UNRESOLVED).opened();
				break;
			case DATA:
				this.<DataScreen>show(DATA).opened();
				break;
			case SWAP:
				this.<SwapScreen>show(SWAP).show(e.itemId, e.itemName, e.key);
				break;
			case TAKE_BACK:
				this.<TakeBackScreen>show(TAKE_BACK).show(e.itemId, e.key);
				break;
			case MAKE_FROM:
				this.<MakeFromScreen>show(MAKE_FROM).show(e.itemId, e.key);
				break;
			default:
				show(e.card).refresh();
				break;
		}
		revalidate();
		repaint();
	}

	/** On a tab itself, not on a page opened from it. */
	private boolean onTab()
	{
		return stack.isEmpty() && (TRADE.equals(current.card) || PROFIT.equals(current.card));
	}

	private void toast(ActionResult r)
	{
		Runnable undo = r.getUndo() == null ? null : () -> ctl.undo(r.getUndo());
		toast.show(r.getMessage(), r.isOk(), undo);
	}

	// ---- test / render hooks ---------------------------------------------------------------------------------

	String currentCard()
	{
		return isSearching() ? SEARCH : current.card;
	}

	int depth()
	{
		return stack.size();
	}

	Toast toastView()
	{
		return toast;
	}

	SearchField searchField()
	{
		return searchField;
	}

	TabStrip tabs()
	{
		return tabs;
	}

	MenuButton accountButton()
	{
		return account;
	}

	HeaderButton cloudButton()
	{
		return profile;
	}

	Component geChip()
	{
		return geChip;
	}
}
