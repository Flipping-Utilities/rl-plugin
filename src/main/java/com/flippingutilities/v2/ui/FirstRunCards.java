package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Txt;
import com.flippingutilities.v2.ui.components.Ui;
import com.flippingutilities.v2.ui.components.WrapText;
import com.flippingutilities.v2.ui.model.FirstRunState;
import com.flippingutilities.v2.ui.model.Period;
import java.util.ArrayList;
import java.util.List;

/**
 * First 2.0 launch (B4, UX 3.6): the What's new card leads with the loop features; the migration is one line under
 * it ("Looks right" records that the user saw the new numbers; "Review…" offers the other ways to count a large
 * history). The 1.x file is kept as it was at the upgrade either way.
 * One card at a time: the profit confirmation waits until What's new is dismissed, so the slots stay near the top.
 */
final class FirstRunCards
{
	static final String[] WHATS_NEW = {
		"Open the Grand Exchange: the offer screen has price buttons now",
		"{Outbid} and idle offers come first",
		"A chat message for each finished flip",
		"Charts and your history for any item",
	};

	final Stack whatsNew = Ui.card(Theme.INFO_BG, Theme.INFO_EDGE, 6, 6);
	final Stack banner = Ui.card(Theme.BANNER_BG, Theme.BANNER_EDGE, 4, 6);
	/** Mockup 05-A: a large history waits for its setup (stats stay on 1.x); or 05-D's "Couldn't finish". */
	final Stack setup = Ui.card(Theme.BANNER_BG, Theme.BANNER_EDGE, 4, 6);
	/** Storage notices: another client writes the account, saving fails, deletions wait for a decision. */
	final Stack notices = Ui.card(Theme.BANNER_BG, Theme.BANNER_EDGE, 4, 6);
	private final Txt setupTitle = new Txt(Theme.bold(), Theme.WARN);
	private final WrapText setupText = WrapText.small("", Theme.TEXT);
	private final JPanelHolder setupButtons = new JPanelHolder();
	private FirstRunState.Setup currentSetup;
	final WrapText bannerNote = WrapText.small("Your 1.x file is kept as it was. Before going back to 1.x, Settings › Data can"
		+ " write your 2.0 trades into it.", Theme.DIM);
	private final Txt delta = Txt.small("", Theme.TEXT);
	private final WrapText why = WrapText.small("Each sale's profit is fixed when it happens, using the buys before it. "
		+ "1.x re-matched buys and sells for every period you picked, so the same flip could show different profit. "
		+ "The difference is mostly sales that 1.x couldn't match.", Theme.LIGHT);
	private final SidebarController ctl;
	private final Nav nav;

	FirstRunCards(SidebarController ctl, Nav nav)
	{
		this.ctl = ctl;
		this.nav = nav;
		Txt title = new Txt(Theme.bold(), java.awt.Color.WHITE).text("What's new in 2.0");
		whatsNew.add(title);
		// folded until "Show me": the offers under the card stay in sight, also in the small fixed-mode window
		WrapText summary = WrapText.small("Price buttons, outbid offers, charts", Theme.LIGHT);
		Stack news = new Stack(2);
		news.setVisible(false);
		for (String line : WHATS_NEW)
		{
			List<Seg> segs = new ArrayList<>();
			for (Seg s : Seg.rich(line, Theme.TEXT))
			{
				segs.add(s.getText().equals("Outbid") ? Seg.of("Outbid", Theme.WARN) : s);
			}
			news.add(new WrapText(Theme.small(), Theme.TEXT).bullet(true).segs(segs));
		}
		whatsNew.add(summary);
		whatsNew.add(news);
		FlatButton show = FlatButton.primary("Show me", null);
		javax.swing.JPanel buttons = Ui.buttons(show, FlatButton.ghost("Got it", this::dismissWhatsNew));
		show.onClick(() ->
		{
			summary.setVisible(false);
			news.setVisible(true);
			buttons.remove(show);
			whatsNew.revalidate();
		});
		whatsNew.add(buttons);

		banner.add(WrapText.small("Profit is now locked per sale, so it no longer changes with the period.", Theme.TEXT));
		FlatButton whyLink = FlatButton.link("Why?", () ->
		{
			why.setVisible(!why.isVisible());
			banner.revalidate();
		});
		javax.swing.JPanel whyHolder = new javax.swing.JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 4, 0));
		whyHolder.setOpaque(false);
		whyHolder.add(whyLink);
		banner.add(Ui.row(delta, whyHolder, null, 0));
		why.setVisible(false);
		banner.add(why);
		banner.add(WrapText.small("Your 1.x file is kept as it was at the upgrade.", Theme.LIGHT));
		banner.add(Ui.buttons(
			FlatButton.primary("Looks right", () -> ctl.act(() -> ctl.sources().getMigration().confirm(ctl.scope()))),
			FlatButton.ghost("Review…", this::review)));
		setup.add(setupTitle);
		setup.add(setupText);
		setup.add(setupButtons.panel);
		setup.setVisible(false);
		notices.setVisible(false);
		whatsNew.setVisible(false);
		banner.setVisible(false);
		bannerNote.setVisible(false);
	}

	private FirstRunState.Banner current;

	void bind(FirstRunState s)
	{
		bindNotices(s.getNotices());
		boolean showNew = s.isShowWhatsNew() && !SidebarViewState.WHATS_NEW_VERSION.equals(ctl.state().getWhatsNewSeen());
		whatsNew.setVisible(showNew);
		FirstRunState.Setup x = s.getSetup();
		setup.setVisible(x != null);
		// this binds every second while the Trade tab shows: the buttons are only rebuilt when the setup changed,
		// so the pointer and focus on them survive
		boolean changed = !java.util.Objects.equals(x, currentSetup);
		currentSetup = x;
		if (x != null && changed)
		{
			setupButtons.panel.removeAll();
			if (x.isFailed())
			{
				setupTitle.text("Couldn't finish", Theme.WARN);
				setupText.rich("2.0 records this account from an empty history meanwhile; your 1.x file is kept.");
				setupButtons.panel.add(FlatButton.link("Retry", () -> ctl.act(() -> ctl.sources().getMigration().retry(ctl.scope()))));
				setupButtons.panel.add(FlatButton.link("Copy details", () -> java.awt.Toolkit.getDefaultToolkit().getSystemClipboard()
					.setContents(new java.awt.datatransfer.StringSelection(x.getDetails() == null ? String.valueOf(x.getError()) : x.getDetails()), null)));
			}
			else
			{
				setupTitle.text("New ledger ready", Theme.WARN);
				setupText.rich(x.getDisplayName() + ": " + UiFormat.qty(x.getOrders()) + " offers"
					+ (x.getSinceYear() > 0 ? " since " + x.getSinceYear() : "") + ".");
				setupButtons.panel.add(FlatButton.link("Set up", nav::openMigration));
				setupButtons.panel.add(FlatButton.link("Later", () ->
				{
					setup.setVisible(false);
					setup.getParent().revalidate();
				}));
			}
			setupButtons.panel.revalidate();
		}
		current = s.getBanner();
		banner.setVisible(current != null && !showNew);
		bannerNote.setVisible(false);
		if (current != null)
		{
			delta.segs(Seg.of("All time: ", Theme.TEXT), Seg.of(UiFormat.gp(current.getV1AllTime()), Theme.DIM),
				Seg.of(" -> ", Theme.TEXT), Seg.of(UiFormat.gp(current.getV2AllTime()), Theme.profit(current.getV2AllTime())));
		}
	}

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
					})));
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

	private void dismissWhatsNew()
	{
		ctl.state().setWhatsNewSeen(SidebarViewState.WHATS_NEW_VERSION);
		ctl.save();
		whatsNew.setVisible(false);
		banner.setVisible(current != null);
		whatsNew.getParent().revalidate();
	}

	private void review()
	{
		if (current != null && current.isLarge())
		{
			nav.openMigration();
			return;
		}
		ctl.state().period(Period.ALL);
		ctl.save();
		nav.showTab(SidebarViewState.TAB_PROFIT);
	}
}
