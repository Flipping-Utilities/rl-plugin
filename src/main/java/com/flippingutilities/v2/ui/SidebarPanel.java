package com.flippingutilities.v2.ui;

import com.flippingutilities.ui.uiutilities.Icons;
import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.Glyph;
import com.flippingutilities.v2.ui.components.MenuButton;
import com.flippingutilities.v2.ui.components.SearchField;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.TabStrip;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Toast;
import com.flippingutilities.v2.ui.components.Txt;
import com.flippingutilities.v2.ui.components.Ui;
import com.flippingutilities.v2.ui.geimport.GeImportScreen;
import com.flippingutilities.v2.ui.model.AccountRef;
import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.offer.OfferSetupScreen;
import com.flippingutilities.v2.ui.recipes.CustomRecipesScreen;
import java.awt.BasicStroke;
import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.event.ActionEvent;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.swing.AbstractAction;
import javax.swing.Icon;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.KeyStroke;
import javax.swing.Timer;
import javax.swing.border.EmptyBorder;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.ui.PluginPanel;

/**
 * The Flipping Utilities 2.0 side panel (mockup 07): account row with the profile button, an always-visible
 * "Search any item…" field, two tabs (Trade · Profit) and drill-in pages with a back. Data comes from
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
	static final String UNRESOLVED_OLDER = "unresolvedOlder";
	static final String UNRESOLVED_RESOLVED = "unresolvedResolved";
	static final String SWAP = "swap";
	static final String ABOUT = "about";
	static final String SEARCH = "search";
	static final String OFFER_SETUP = "offerSetup";
	static final String CUSTOM_RECIPES = "customRecipes";
	static final String GE_IMPORT = "geImport";
	private static final int MINUTE_TICKS = 60;

	private final SidebarController ctl;
	private final SidebarHost host;
	private final CardLayout cards = new CardLayout();
	private final JPanel deck = new JPanel(cards);
	private final Map<String, Screen> screens = new LinkedHashMap<>();
	private final TradeTab trade;
	private final ProfitTab profit;
	private final ItemScreen item;
	private final HoldingsScreen holdings;
	private final UnresolvedScreen unresolved;
	private final UnresolvedDetailScreen unresolvedDetail;
	private final UnresolvedOlderScreen unresolvedOlder;
	private final UnresolvedResolvedScreen unresolvedResolved;
	private final SwapScreen swap;
	private final AboutScreen about;
	private final SearchScreen search;
	private final MenuButton account = new MenuButton("");
	private final JLabel accountRing = new JLabel();
	private final JLabel profile = new JLabel();
	private final SearchField searchField = new SearchField("Search any item…");
	private final JPanel geChip;
	private final JLabel geChipIcon = new JLabel();
	private final Txt geChipName = Txt.small("", Theme.TEXT);
	private final TabStrip tabs = new TabStrip();
	private final JPanel tabsRow;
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

		trade = add(TRADE, new TradeTab(ctl, this));
		profit = add(PROFIT, new ProfitTab(ctl, this));
		item = add(ITEM, new ItemScreen(ctl, this));
		holdings = add(HOLDINGS, new HoldingsScreen(ctl, this));
		unresolved = add(UNRESOLVED, new UnresolvedScreen(ctl, this));
		unresolvedDetail = add(UNRESOLVED_DETAIL, new UnresolvedDetailScreen(ctl, this));
		unresolvedOlder = add(UNRESOLVED_OLDER, new UnresolvedOlderScreen(ctl, this));
		unresolvedResolved = add(UNRESOLVED_RESOLVED, new UnresolvedResolvedScreen(ctl, this));
		swap = add(SWAP, new SwapScreen(ctl, this));
		about = add(ABOUT, new AboutScreen(ctl, this, this.host));
		search = add(SEARCH, new SearchScreen(ctl, this));
		add(OFFER_SETUP, new OfferSetupScreen(ctl, this));
		add(CUSTOM_RECIPES, new CustomRecipesScreen(ctl, this));
		add(GE_IMPORT, new GeImportScreen(ctl, this));

		// Header: account row, search (or the GE chip), tabs.
		Stack header = new Stack(Theme.GAP, Theme.BG);
		header.setBorder(new EmptyBorder(6, Theme.PAD, 0, Theme.PAD));
		accountRing.setPreferredSize(new Dimension(20, 22));
		account.setToolTipText("Account");
		profile.setPreferredSize(new Dimension(22, 22));
		profile.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
		profile.addMouseListener(new MouseAdapter()
		{
			@Override
			public void mouseReleased(MouseEvent e)
			{
				SidebarPanel.this.host.openProfile();
				updateProfile();
			}
		});
		// a visible word, not a bare "…": the header's only menu-like control says where it goes
		FlatButton more = FlatButton.ghost("About", this::openAbout);
		more.setFont(Theme.small());
		more.setPreferredSize(new Dimension(more.getPreferredSize().width, 20));
		more.setToolTipText("About, community links, settings and the colour key");
		JPanel right = new JPanel(new BorderLayout(2, 0));
		right.setOpaque(false);
		right.add(profile, BorderLayout.WEST);
		right.add(more, BorderLayout.EAST);
		header.add(Ui.row(accountRing, account, right, 4));

		searchField.onChange(this::onSearch).onEnter(() -> search.openFirst());
		header.add(searchField);
		geChip = new JPanel(new BorderLayout(4, 0));
		geChip.setBackground(Theme.INFO_BG);
		geChip.setBorder(Theme.box(Theme.INFO_EDGE, 1, 4));
		geChipIcon.setPreferredSize(new Dimension(24, 20));
		JLabel geClear = new JLabel(Glyph.CROSS.icon(10, Theme.LIGHT));
		geClear.setToolTipText("Clear: back to search");
		geClear.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
		geClear.addMouseListener(new MouseAdapter()
		{
			@Override
			public void mouseReleased(MouseEvent e)
			{
				clearGeItem();
			}
		});
		JPanel geText = new Stack(0).with(geChipName, Txt.small("from your GE search", Theme.DIM));
		geChip.add(geChipIcon, BorderLayout.WEST);
		geChip.add(geText, BorderLayout.CENTER);
		geChip.add(geClear, BorderLayout.EAST);
		geChip.setVisible(false);
		header.add(geChip);

		tabs.add(TRADE, "Trade").add(PROFIT, "Profit");
		tabs.onSelect(this::showTab);
		tabsRow = new JPanel(new BorderLayout());
		tabsRow.setOpaque(false);
		tabsRow.add(tabs, BorderLayout.CENTER);
		header.add(tabsRow);
		add(header, BorderLayout.NORTH);

		JPanel center = new JPanel(new BorderLayout());
		center.setBackground(Theme.BG);
		deck.setBackground(Theme.BG);
		center.add(deck, BorderLayout.CENTER);
		JPanel toastHolder = new JPanel(new BorderLayout());
		toastHolder.setOpaque(false);
		toastHolder.setBorder(new EmptyBorder(0, Theme.PAD, Theme.PAD, Theme.PAD));
		toastHolder.add(toast, BorderLayout.CENTER);
		center.add(toastHolder, BorderLayout.SOUTH);
		add(center, BorderLayout.CENTER);

		ctl.onToast(this::toast);
		ctl.onAfterEdit(this::refreshVisible);
		bindKeys();

		timer = new Timer(1000, e -> tick());
		timer.setInitialDelay(0);

		String startTab = PROFIT.equals(ctl.state().getTab()) ? PROFIT : TRADE;
		current = new Entry(startTab, 0, null, null);
		tabs.setSelected(startTab);
		cards.show(deck, startTab);
		updateProfile();
	}

	private <S extends Screen> S add(String name, S screen)
	{
		screens.put(name, screen);
		deck.add(screen, name);
		return screen;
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
	}

	private void bind(KeyStroke key, String action)
	{
		getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(key, action);
	}

	// ---- lifecycle -------------------------------------------------------------------------------------------

	/** Start polling (call from {@code onActivate}, or when the panel becomes visible). */
	public void start()
	{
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
				+ " to review in Profit › Unresolved"));
		updateProfile();
	}

	Screen visible()
	{
		return isSearching() ? search : screens.get(current.card);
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
				account.option(a.getDisplayName() + (a.isLoggedIn() ? "  (logged in)" : ""), () -> selectAccount(a.getId(), false));
			}
			if (accounts.size() > 1)
			{
				account.option("All accounts", () -> selectAccount(null, true));
			}
		}
		AccountRef a = ctl.scopedAccount();
		account.setText(a == null ? (accounts.isEmpty() ? "No account yet" : "All accounts") : a.getDisplayName());
		account.setToolTipText(a == null ? (accounts.isEmpty() ? "Log in to start tracking" : "Every account, each row says whose") : a.tooltip());
		accountRing.setIcon(new Ring(a != null && a.isLoggedIn()));
		accountRing.setToolTipText(a != null && a.isLoggedIn() ? "Logged in" : "Not logged in on this account");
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
		boolean in = host.signedIn();
		profile.setIcon(in ? Icons.USER_LOGGED_IN : Icons.USER);
		profile.setToolTipText(in ? "Signed in to osrs.cloud" : "Sign in to osrs.cloud (optional: sync and papi prices)");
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
			tabsRow.setVisible(stack.isEmpty() && (TRADE.equals(current.card) || PROFIT.equals(current.card)));
			cards.show(deck, current.card);
			screens.get(current.card).refresh();
			revalidate();
			return;
		}
		cards.show(deck, SEARCH);
		tabsRow.setVisible(false);
		search.setQuery(text);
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
		geChipName.text(name);
		geChipIcon.setIcon(null);
		if (ctl.sources().getIcons() != null)
		{
			ctl.sources().getIcons().apply(itemId, geChipIcon);
		}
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
	public void openAbout()
	{
		push(new Entry(ABOUT, 0, null, null));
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
		current = stack.pop();
		showCurrent();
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
		boolean top = stack.isEmpty() && (TRADE.equals(e.card) || PROFIT.equals(e.card));
		tabsRow.setVisible(top);
		cards.show(deck, e.card);
		switch (e.card)
		{
			case ITEM:
				item.show(e.itemId, e.itemName);
				break;
			case UNRESOLVED_DETAIL:
				unresolvedDetail.show(e.key);
				break;
			case UNRESOLVED:
				unresolved.opened();
				break;
			case SWAP:
				swap.show(e.itemId, e.key);
				break;
			default:
				screens.get(e.card).refresh();
				break;
		}
		revalidate();
		repaint();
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

	@SuppressWarnings("unchecked")
	<S extends Screen> S screen(String name)
	{
		return (S) screens.get(name);
	}

	Component geChip()
	{
		return geChip;
	}

	/** The logged-in ring next to the account name (filled when logged in; shape, not only colour). */
	private static final class Ring implements Icon
	{
		private final boolean on;

		Ring(boolean on)
		{
			this.on = on;
		}

		@Override
		public void paintIcon(Component c, Graphics g0, int x, int y)
		{
			Graphics2D g = (Graphics2D) g0.create();
			try
			{
				g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
				g.setStroke(new BasicStroke(2f));
				g.setColor(on ? Theme.TEXT : Theme.MID);
				g.drawOval(x + 2, y + 2, 14, 14);
				if (on)
				{
					g.fillOval(x + 6, y + 6, 6, 6);
				}
			}
			finally
			{
				g.dispose();
			}
		}

		@Override
		public int getIconWidth()
		{
			return 18;
		}

		@Override
		public int getIconHeight()
		{
			return 18;
		}
	}
}
