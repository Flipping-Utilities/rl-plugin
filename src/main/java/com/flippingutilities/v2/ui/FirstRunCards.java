package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.Glyph;
import com.flippingutilities.v2.ui.components.GroupHeader;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Txt;
import com.flippingutilities.v2.ui.components.Ui;
import com.flippingutilities.v2.ui.components.WrapText;
import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.FirstRunState;
import com.flippingutilities.v2.ui.model.FirstRunState.Upgrade;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Graphics;
import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.util.ArrayList;
import java.util.List;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.SwingConstants;
import net.runelite.client.util.LinkBrowser;

/**
 * The first start of 2.0, on top of the Trade tab. Somebody who comes from 1.x sees that the history is there (found, loading,
 * loaded, or why not), then where everything went; somebody new sees what to do first. One card at a time, and none once it
 * was read. What it says of a history comes from the upgrade itself ({@link FirstRunState}).
 */
final class FirstRunCards
{
	static final String[] WHATS_NEW = {
		"Price buttons in the GE offer screen",
		"Offers that need a look come first",
		"A chat line with the profit of each flip",
		"A chart and your history for any item",
	};
	private static final int SHOWN = 3;

	/** Storage notices: another client writes the account, saving fails, deletions wait for a decision. */
	final Stack notices = Ui.card(Theme.BANNER_BG, Theme.BANNER_EDGE, 4, 6);
	/** Histories that couldn't be loaded. */
	final Stack failed = new Stack(4);
	/** The history, or the first steps of somebody new. */
	final Stack card = new Stack(0);
	private final SidebarController ctl;
	private final Nav nav;
	private FirstRunState shown;
	private boolean where;
	private boolean news;
	private boolean all;
	private Txt percent;
	private Txt count;
	private ProgressLine bar;
	/** The bar never goes back: a big history is counted, then written. */
	private double reached;
	private boolean inPlaceOfEmpty;

	FirstRunCards(SidebarController ctl, Nav nav)
	{
		this.ctl = ctl;
		this.nav = nav;
		notices.setVisible(false);
		failed.setVisible(false);
		card.setVisible(false);
	}

	/** The card takes the place of the empty offers and watchlist (nothing is tracked yet). */
	boolean isInPlaceOfEmpty()
	{
		return card.isVisible() && inPlaceOfEmpty;
	}

	private Upgrade inView(Upgrade.State state)
	{
		return shown.getMine().stream().filter(u -> u.getState() == state).findFirst().orElse(null);
	}

	/** @param trading there are offers or watched items, so this isn't somebody's first look */
	void bind(FirstRunState s, boolean trading, boolean live)
	{
		bindNotices(s.getNotices());
		Upgrade loading = s.getMine().stream().filter(u -> u.getState() == Upgrade.State.LOADING).findFirst().orElse(null);
		if (loading != null && bar != null && shown != null && without(shown).equals(without(s)))
		{
			// every second while it loads: only the figures change
			shown = s;
			progress(loading);
			return;
		}
		boolean steps = s.isNewUser() && !trading;
		boolean adds = DataScreen.ADDING.equals(ctl.busy());
		if (s.equals(shown) && steps == stepsShown && live == liveShown && adds == addsShown)
		{
			return;
		}
		shown = s;
		stepsShown = steps;
		addsShown = adds;
		liveShown = live;
		build();
	}

	private boolean stepsShown;
	/** An old name's history is being added: no upgrade says so until it is there. */
	private boolean addsShown;
	private boolean liveShown;

	private static FirstRunState without(FirstRunState s)
	{
		List<Upgrade> mine = new ArrayList<>();
		s.getMine().forEach(u -> mine.add(u.getState() == Upgrade.State.LOADING ? u.toBuilder().progress(0).offers(0).sinceYear(0).build() : u));
		return new FirstRunState(s.isKnown(), s.isWhatsNew(), mine, s.getWaiting(), s.getSends(), s.getNotices());
	}

	private void build()
	{
		failed.removeAll();
		card.removeAll();
		bar = null;
		inPlaceOfEmpty = false;
		FirstRunState s = shown;
		for (Upgrade u : s.getMine())
		{
			if (u.getState() == Upgrade.State.FAILED)
			{
				failed.add(failure(u));
			}
		}
		failed.setVisible(failed.getComponentCount() > 0);
		boolean unseen = s.isWhatsNew() && !SidebarViewState.WHATS_NEW_VERSION.equals(ctl.state().getWhatsNewSeen());
		List<Upgrade> loaded = new ArrayList<>();
		List<Upgrade> found = new ArrayList<>();
		s.getMine().stream().filter(u -> u.getState() == Upgrade.State.LOADED && (unseen || !u.isConfirmed())).forEach(loaded::add);
		s.getMine().stream().filter(u -> u.getState() == Upgrade.State.WAITING).forEach(found::add);
		Upgrade loading = inView(Upgrade.State.LOADING);
		if (loading != null)
		{
			loading(loading);
		}
		else if (addsShown)
		{
			adding();
		}
		else if (!loaded.isEmpty())
		{
			loaded(loaded, unseen);
		}
		else if (!found.isEmpty() || unseen && !s.getWaiting().isEmpty())
		{
			found(found, unseen);
		}
		else if (stepsShown)
		{
			steps();
		}
		else
		{
			card.setVisible(false);
			revalidate();
			return;
		}
		card.setVisible(true);
		revalidate();
	}

	private void revalidate()
	{
		if (card.getParent() != null)
		{
			card.getParent().revalidate();
			card.getParent().repaint();
		}
	}

	// ---- the history -------------------------------------------------------------------------------------------

	private void found(List<Upgrade> mine, boolean unseen)
	{
		boolean others = mine.isEmpty();
		inPlaceOfEmpty = !others;
		List<Upgrade> list = new ArrayList<>(mine);
		// an account 1.x never had here, or one whose name changed since: the others' histories are what it can look for
		if (others || unseen)
		{
			list.addAll(shown.getWaiting());
		}
		Stack c = history();
		c.add(title("Your 1.x history is safe"));
		accounts(c, list);
		c.add(WrapText.small(list.size() == 1 ? "Log in to " + list.get(0).getDisplayName() + " to load it." : "Each one loads when it logs in.", Theme.TEXT));
		if (others)
		{
			FlatButton ok = FlatButton.ghost("Got it", () -> dismiss(false));
			String id = ctl.scope().getAccountId();
			c.add(ctl.scope().isAll() || id == null ? Ui.buttons(ok) : Ui.buttons(ok, FlatButton.ghost("I was renamed", () -> nav.openOldName(id))));
		}
		card.add(c);
		if (unseen || !liveShown && !others)
		{
			guide(card, !others, unseen);
		}
	}

	private void loading(Upgrade u)
	{
		Stack c = history();
		percent = Txt.small("", Theme.TEXT).right();
		c.add(Ui.row(new Txt(Theme.bold(), Color.WHITE).text("Loading your 1.x history"), null, percent, 4));
		bar = new ProgressLine();
		c.add(bar);
		count = Txt.small("", Theme.TEXT);
		c.add(count);
		c.add(WrapText.small("Keep playing, new offers count too.", Theme.DETAIL));
		reached = 0;
		progress(u);
		card.add(c);
	}

	private void adding()
	{
		inPlaceOfEmpty = true;
		Stack c = history();
		c.add(new Txt(Theme.bold(), Color.WHITE).text("Adding your 1.x history"));
		c.add(WrapText.small("Keep playing, new offers count too.", Theme.DETAIL));
		card.add(c);
	}

	private void progress(Upgrade u)
	{
		reached = Math.max(reached, u.getProgress());
		bar.set(u.getProgress() < 0 ? -1 : reached);
		percent.text(u.getProgress() < 0 || u.isAddingUp() ? "" : (int) (100 * reached) + "%");
		count.text(u.isAddingUp() ? u.getDisplayName() + ": adding up the profit" : u.getOffers() == 0 ? u.getDisplayName() : u.getDisplayName() + ": " + holds(u));
	}

	private void loaded(List<Upgrade> list, boolean unseen)
	{
		List<Upgrade> waiting = new ArrayList<>(shown.getWaiting());
		shown.getMine().stream().filter(u -> u.getState() == Upgrade.State.WAITING).forEach(waiting::add);
		Stack c = history();
		c.add(title(!waiting.isEmpty() && ctl.scope().isAll() ? list.size() + " of " + (list.size() + waiting.size()) + " accounts loaded"
			: unseen || list.size() > 1 || list.get(0).getOldName() != null ? "Your 1.x history is here" : list.get(0).getDisplayName() + " is loaded"));
		for (Upgrade u : list.subList(0, all ? list.size() : Math.min(SHOWN, list.size())))
		{
			if (u.getOldName() != null)
			{
				// the figures are the old history's: the account can have more
				c.add(WrapText.small((ctl.scope().isAll() ? u.getDisplayName() + ", old name: " : "Old name: ") + u.getOldName(), Theme.TEXT));
			}
			c.add(Ui.row(Txt.small(u.getOldName() != null ? "Its profit" : ctl.scope().isAll() ? u.getDisplayName() : "All time", Theme.TEXT), figures(u), null, 8));
		}
		more(c, list.size());
		c.add(WrapText.small(moved(list) + "Your 1.x file is kept.", Theme.DETAIL));
		list.stream().filter(u -> u.getBackupOf() != null).forEach(u -> c.add(WrapText.small(fromBackup(u.getDisplayName(), u.getBackupOf()), Theme.WARN)));
		if (!waiting.isEmpty())
		{
			int n = waiting.size();
			WrapText later = WrapText.small(n == 1 ? waiting.get(0).getDisplayName() + " loads when it logs in." : n + " more accounts load when they log in.", Theme.DETAIL);
			boolean canBeMine = !ctl.scope().isAll() && list.stream().allMatch(u -> u.getOldName() == null);
			c.add(canBeMine ? Ui.row(null, later, FlatButton.link("Renamed?", () -> nav.openOldName(ctl.scope().getAccountId())), 6) : later);
		}
		if (shown.getSends() != null && unseen)
		{
			c.add(sends(shown.getSends()));
		}
		if (unseen)
		{
			guide(c, true, true);
		}
		c.add(Ui.spacer(2));
		boolean unconfirmed = list.stream().anyMatch(u -> !u.isConfirmed());
		FlatButton ok = FlatButton.primary("Got it", () -> dismiss(unconfirmed));
		c.add(!ctl.scope().isAll() ? Ui.buttons(ok, FlatButton.ghost("Compare with 1.x", nav::openMigration)) : Ui.buttons(ok));
		card.add(c);
		card.add(Ui.spacer(6));
	}

	/** The 1.x file couldn't be read, 1.x's own backup of it could. */
	static String fromBackup(String name, String saved)
	{
		return name + ".json is damaged. Its backup from " + saved + " was loaded instead; trades 1.x saved after that aren't in it. Both files are kept.";
	}

	/** Why the total isn't what 1.x showed, or nothing when it is. */
	private static String moved(List<Upgrade> list)
	{
		if (list.stream().noneMatch(u -> !u.isKept() && u.getV1AllTime() != u.getV2AllTime()))
		{
			return "";
		}
		long by = list.get(0).getV2AllTime() - list.get(0).getV1AllTime();
		return (list.size() > 1 ? "" : UiFormat.gp(Math.abs(by)) + (by < 0 ? " less: " : " more: ")) + "2.0 matches a sale only with buys made before it. ";
	}

	private Stack failure(Upgrade u)
	{
		Stack c = Ui.card(Theme.BANNER_BG, Theme.BANNER_EDGE, 5, 6);
		c.add(Ui.row(new JLabel(Glyph.ALERT.icon(11, Theme.WARN)), new Txt(Theme.bold(), Theme.WARN).text(u.getDisplayName() + ": 1.x file didn't load"), null, 4));
		c.add(WrapText.small(u.isDiskFull() ? "The disk is full. Free some space, then try again. The file is still there, unchanged."
			: "The file is still there, unchanged. New trades count; the old ones do once it loads.", Theme.TEXT));
		c.add(Ui.buttons(FlatButton.primary("Try again", () -> ctl.act(() -> ctl.sources().getMigration().retry(u.getAccountId()))), FlatButton.ghost("Get help", () ->
		{
			Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(u.getDetails() == null ? String.valueOf(u.getError()) : u.getDetails()), null);
			LinkBrowser.browse(SettingsScreen.DISCORD);
			nav.say("Details copied: paste them in our Discord");
		})));
		return c;
	}

	private static Txt figures(Upgrade u)
	{
		Txt t = Txt.regular("", Theme.TEXT).right();
		if (u.getV1AllTime() == u.getV2AllTime() || u.isKept())
		{
			return t.segs(Seg.of(UiFormat.signedGp(u.getV1AllTime()), Theme.profit(u.getV1AllTime())), Seg.of("  as in 1.x", Theme.DETAIL, Theme.small()));
		}
		return t.segs(Seg.of(UiFormat.signedGp(u.getV2AllTime()), Theme.profit(u.getV2AllTime())),
			Seg.of("  1.x: " + UiFormat.signedGp(u.getV1AllTime()), Theme.DETAIL, Theme.small()));
	}

	private void accounts(Stack c, List<Upgrade> list)
	{
		for (Upgrade u : list.subList(0, all ? list.size() : Math.min(SHOWN, list.size())))
		{
			c.add(Ui.row(Txt.regular(u.getDisplayName(), Theme.TEXT), Txt.small(list.size() == 1 ? holds(u) : offers(u), Theme.DETAIL).right(), null, 6));
		}
		more(c, list.size());
	}

	private void more(Stack c, int n)
	{
		if (n > SHOWN && !all)
		{
			c.add(left(FlatButton.link((n - SHOWN) + " more", () ->
			{
				all = true;
				build();
			})));
		}
	}

	private static String holds(Upgrade u)
	{
		return offers(u) + (u.getSinceYear() == 0 ? "" : " since " + u.getSinceYear());
	}

	private static String offers(Upgrade u)
	{
		return u.getOffers() == 0 ? "" : UiFormat.plural(u.getOffers(), "offer", "offers");
	}

	private void dismiss(boolean confirm)
	{
		ctl.state().setWhatsNewSeen(SidebarViewState.WHATS_NEW_VERSION);
		ctl.save();
		card.setVisible(false);
		shown = null;
		if (confirm)
		{
			ctl.act(() -> ctl.sources().getMigration().confirm(ctl.scope()));
		}
		dismissed.run();
		revalidate();
	}

	Runnable dismissed = () -> { };

	// ---- where it is, what is new ------------------------------------------------------------------------------

	/** Open where there is nothing else to look at yet, folded above somebody's offers. */
	private void guide(Stack to, boolean withWhere, boolean withNews)
	{
		if (inPlaceOfEmpty)
		{
			if (withWhere)
			{
				to.add(new GroupHeader(null, "Where is it now?", Theme.TEXT).air(6));
				to.add(new WhereGuide(ctl, nav));
			}
			if (withNews)
			{
				to.add(new GroupHeader(null, "New in 2.0", Theme.TEXT).air(6));
				to.add(newsRows());
			}
			return;
		}
		if (withWhere)
		{
			fold(to, "Where is it now?", new WhereGuide(ctl, nav), where, () -> where = !where);
		}
		if (withNews)
		{
			fold(to, "New in 2.0", newsRows(), news, () -> news = !news);
		}
	}

	private void fold(Stack to, String title, Stack rows, boolean open, Runnable toggle)
	{
		GroupHeader h = new GroupHeader(null, title, Theme.TEXT).air(5).open(open);
		rows.setVisible(open);
		h.onPress(() ->
		{
			toggle.run();
			rows.setVisible(!rows.isVisible());
			h.open(rows.isVisible());
			revalidate();
		});
		to.add(h);
		to.add(rows);
	}

	private static Stack newsRows()
	{
		Stack rows = new Stack(2);
		for (String line : WHATS_NEW)
		{
			rows.add(WrapText.small(line, Theme.TEXT).bullet(true));
		}
		return rows;
	}

	// ---- somebody new ------------------------------------------------------------------------------------------

	private void steps()
	{
		inPlaceOfEmpty = true;
		Stack c = history();
		c.add(new Txt(Theme.bold(), Color.WHITE).text("Your first flip"));
		step(c, liveShown ? null : "1", liveShown ? "Logged in" : "Log in to the game");
		step(c, "2", "Offer to buy an item at the Grand Exchange. Buttons there fill in a price");
		step(c, "3", "Sell it for more. Profit shows what you made after tax");
		card.add(c);
	}

	private static void step(Stack c, String n, String text)
	{
		JComponent mark = n == null ? new JLabel(Glyph.CHECK.icon(11, Theme.INFO)) : Txt.regular(n, Theme.INFO).align(SwingConstants.CENTER);
		JPanel slot = new JPanel(new BorderLayout());
		slot.setOpaque(false);
		slot.setPreferredSize(new Dimension(14, 14));
		slot.add(mark, BorderLayout.NORTH);
		c.add(Ui.row(slot, WrapText.small(text, n == null ? Theme.DETAIL : Theme.TEXT), null, 3));
	}

	// ---- pieces ------------------------------------------------------------------------------------------------

	private static Stack history()
	{
		Stack s = Ui.card(Theme.INFO_BG, Theme.INFO_EDGE, 6, 6);
		return s;
	}

	private static JComponent title(String text)
	{
		return Ui.row(new JLabel(Glyph.DONE.icon(13, Theme.INFO)), new Txt(Theme.bold(), Color.WHITE).text(text), null, 5);
	}

	private static JComponent sends(FirstRunState.Sends s)
	{
		String what = s.isTrades() && s.isOffers() ? "your trades and GE offers" : s.isTrades() ? "your trades" : "your GE offers";
		return Ui.row(new JLabel(Glyph.CLOUD_ON.icon(12, Theme.INFO)), WrapText.small("osrs.cloud is on: it gets " + what, Theme.DETAIL), null, 4);
	}

	private static JComponent left(JComponent c)
	{
		JPanel p = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
		p.setOpaque(false);
		p.add(c);
		return p;
	}

	/** Thin progress bar; empty while there is no estimate. */
	private static final class ProgressLine extends JComponent
	{
		private double fraction = -1;

		void set(double f)
		{
			if (f != fraction)
			{
				fraction = f;
				repaint();
			}
		}

		@Override
		public Dimension getPreferredSize()
		{
			return new Dimension(0, 8);
		}

		@Override
		protected void paintComponent(Graphics g)
		{
			g.setColor(Theme.CARD);
			g.fillRect(0, 2, getWidth(), 4);
			g.setColor(Theme.INFO);
			g.fillRect(0, 2, (int) (getWidth() * Math.max(0, Math.min(1, fraction))), 4);
		}
	}

	// ---- storage notices ---------------------------------------------------------------------------------------

	private List<FirstRunState.Notice> shownNotices = java.util.Collections.emptyList();

	private void bindNotices(List<FirstRunState.Notice> list)
	{
		if (list.equals(shownNotices))
		{
			return;
		}
		shownNotices = list;
		notices.removeAll();
		for (FirstRunState.Notice n : list)
		{
			notices.add(new Txt(Theme.bold(), Theme.WARN).text(title(n), Theme.WARN));
			notices.add(WrapText.small(text(n), Theme.TEXT));
			if (n.getKind() == FirstRunState.Notice.Kind.DELETIONS_PENDING)
			{
				JPanelHolder b = new JPanelHolder();
				String id = n.getAccountId();
				// keeping is one click; deleting goes through the list, trade by trade (review m3)
				b.panel.add(FlatButton.link("Keep them", () -> ctl.act(() -> ctl.sources().getMigration().resolveDeletions(id, false))));
				b.panel.add(FlatButton.link("Review...", () -> ctl.load("deletions-" + id,
					() -> ctl.sources().getMigration().reviewDeletions(id), review ->
					{
						if (review == null)
						{
							return;
						}
						java.util.Set<String> delete = DeletionReviewDialog.ask(notices, review);
						if (delete != null)
						{
							ctl.act(() -> ctl.sources().getMigration().resolveDeletions(id, delete));
						}
					}, () -> ctl.say(ActionResult.failed(SidebarController.NOT_READ)))));
				notices.add(b.panel);
			}
			else if (n.getKind() == FirstRunState.Notice.Kind.ONE_X_SAVED)
			{
				JPanelHolder b = new JPanelHolder();
				String id = n.getAccountId();
				b.panel.add(FlatButton.link("Write my 2.0 trades into it", () ->
				{
					if (javax.swing.JOptionPane.showConfirmDialog(notices, "Close every RuneLite client running an older version"
							+ " of Flipping Utilities first: one still open keeps its own copy and overwrites the file.\n\n"
							+ "Write " + n.getDisplayName() + "'s 2.0 trades into " + n.getDetail() + " now?",
						"Write the 1.x file", javax.swing.JOptionPane.OK_CANCEL_OPTION) == javax.swing.JOptionPane.OK_OPTION)
					{
						ctl.act(() -> ctl.sources().getMigration().writeV1Copy(id));
					}
				}));
				b.panel.add(FlatButton.link("Dismiss", () -> ctl.act(() -> ctl.sources().getMigration().dismissV1Notice(id))));
				notices.add(b.panel);
			}
			else if (n.getKind() == FirstRunState.Notice.Kind.ONE_X_FILE_SHRANK)
			{
				JPanelHolder b = new JPanelHolder();
				String id = n.getAccountId();
				b.panel.add(FlatButton.link("Restore it again", () -> ctl.act(() -> ctl.sources().getMigration().restoreV1File(id))));
				b.panel.add(FlatButton.link("Dismiss", () -> ctl.act(() -> ctl.sources().getMigration().dismissV1Notice(id))));
				notices.add(b.panel);
			}
			else if (n.getKind() == FirstRunState.Notice.Kind.CHOICES_LOST || n.getKind() == FirstRunState.Notice.Kind.NOT_CALCULATED)
			{
				JPanelHolder b = new JPanelHolder();
				String id = n.getAccountId();
				b.panel.add(FlatButton.link("Dismiss", () -> ctl.act(() -> ctl.sources().getMigration().dismissV1Notice(id))));
				notices.add(b.panel);
			}
		}
		notices.setVisible(!list.isEmpty());
		notices.revalidate();
	}

	static String title(FirstRunState.Notice n)
	{
		switch (n.getKind())
		{
			case OTHER_CLIENT:
				return "Waiting for another client";
			case SAVE_FAILING:
				return "Couldn't save";
			case NEWER_VERSION:
				return "Written by a newer version";
			case ONE_X_SAVED:
				return "Going back to 1.x?";
			case ONE_X_FILE_SHRANK:
				return "The 1.x file got shorter";
			case CHOICES_LOST:
				return "Some choices have no effect";
			case NOT_CALCULATED:
				return "Not calculated again";
			case HISTORY_ELSEWHERE:
				return "Your 1.x history is in another account";
			default:
				return "Trades removed outside 2.0";
		}
	}

	static String text(FirstRunState.Notice n)
	{
		String who = n.getDisplayName();
		switch (n.getKind())
		{
			case OTHER_CLIENT:
				return who + " is still logged in, or closing, in another RuneLite client. Trades made here are kept"
					+ (n.getCount() > 0 ? " (" + UiFormat.plural(n.getCount(), "trade", "trades") + " so far)" : "")
					+ " and recorded as soon as it lets go.";
			case SAVE_FAILING:
				return who + "'s history couldn't be saved" + (n.getDetail() == null ? "" : " (" + n.getDetail() + ")")
					+ ". Nothing is lost: it stays in memory and saving is retried.";
			case NEWER_VERSION:
				return who + " was saved by a newer version of Flipping Utilities, running in another RuneLite client on"
					+ " this profile. This version only shows it: trades made here are kept for the newer version, which"
					+ " records them. Update the plugin in this client to record it here again.";
			case ONE_X_SAVED:
				return "A 1.x client saved " + who + " (" + n.getDetail() + "); its trades are in 2.0 now. The 1.x file"
					+ " doesn't have the trades made in 2.0: write them into it if you go back to 1.x.";
			case ONE_X_FILE_SHRANK:
				return "A 1.x client that was open when you restored " + n.getDetail() + " saved its own shorter copy over it. Nothing"
					+ " is lost: 2.0 has all of " + who + "'s trades, and a copy of the full file. Close every RuneLite client running"
					+ " an older version of the plugin, then restore it again.";
			case CHOICES_LOST:
				return UiFormat.qty(n.getCount()) + " of your choices for " + who + (n.getCount() == 1 ? " doesn't" : " don't")
					+ " fit the history as it is calculated now: a deleted trade, a matched sale or an answer. "
					+ (n.getCount() == 1 ? "It is" : "They are") + " kept, and can count again when it is calculated another way.";
			case NOT_CALCULATED:
				return who + "'s history is as it was. " + n.getDetail();
			case HISTORY_ELSEWHERE:
				return "All trades 1.x saved as " + who + " were added to " + n.getDetail() + ". If that's wrong, take them out of " + n.getDetail()
					+ " on the computer where you added them: Backup and data, 1.x history of an old name. They load here then.";
			default:
				return UiFormat.qty(n.getCount()) + " trade" + (n.getCount() == 1 ? " was" : "s were") + " removed from "
					+ (n.getDetail() == null ? who + "'s 1.x file" : n.getDetail()) + " outside 2.0 (1.x, or the file"
					+ " was replaced). 2.0 still has them.";
		}
	}

	/** Left-aligned row of link buttons that can be refilled. */
	private static final class JPanelHolder
	{
		final javax.swing.JPanel panel = new javax.swing.JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 4, 0));

		JPanelHolder()
		{
			panel.setOpaque(false);
		}
	}
}
