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
 * it ("Looks right" confirms and ends the v1 dual-write), plus the reassurance that 1.x keeps working until then.
 */
final class FirstRunCards
{
	static final String[] WHATS_NEW = {
		"Price buttons on the GE offer screen, with what you'd make",
		"Slots show when you're {outbid}, idle or done",
		"A chat message for every finished flip",
		"Search any item for its chart and your history",
	};

	final Stack whatsNew = Ui.card(Theme.INFO_BG, Theme.INFO_EDGE, 6, 6);
	final Stack banner = Ui.card(Theme.BANNER_BG, Theme.BANNER_EDGE, 4, 6);
	final WrapText bannerNote = WrapText.small("Until you confirm, your old file keeps being updated, so going back to 1.x loses nothing.", Theme.DIM);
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
		for (String line : WHATS_NEW)
		{
			List<Seg> segs = new ArrayList<>();
			for (Seg s : Seg.rich(line, Theme.TEXT))
			{
				segs.add(s.getText().equals("outbid") ? Seg.of("outbid", Theme.RED) : s);
			}
			whatsNew.add(new WrapText(Theme.small(), Theme.TEXT).bullet(true).segs(segs));
		}
		whatsNew.add(Ui.spacer(2));
		whatsNew.add(Ui.buttons(
			FlatButton.primary("Show me", () ->
			{
				dismissWhatsNew();
				nav.say("Open the Grand Exchange: price buttons appear on the offer screen");
			}),
			FlatButton.ghost("Got it", this::dismissWhatsNew)));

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
		banner.add(Ui.buttons(
			FlatButton.primary("Looks right", () -> ctl.act(() -> ctl.sources().getMigration().confirm(ctl.scope()))),
			FlatButton.ghost("Review…", this::review)));
		whatsNew.setVisible(false);
		banner.setVisible(false);
		bannerNote.setVisible(false);
	}

	private FirstRunState.Banner current;

	void bind(FirstRunState s)
	{
		boolean showNew = s.isShowWhatsNew() && !SidebarViewState.WHATS_NEW_VERSION.equals(ctl.state().getWhatsNewSeen());
		whatsNew.setVisible(showNew);
		current = s.getBanner();
		banner.setVisible(current != null);
		bannerNote.setVisible(current != null);
		if (current != null)
		{
			delta.segs(Seg.of("All time: ", Theme.TEXT), Seg.of(UiFormat.gp(current.getV1AllTime()), Theme.DIM),
				Seg.of(" -> ", Theme.TEXT), Seg.of(UiFormat.gp(current.getV2AllTime()), Theme.profit(current.getV2AllTime())));
		}
	}

	private void dismissWhatsNew()
	{
		ctl.state().setWhatsNewSeen(SidebarViewState.WHATS_NEW_VERSION);
		ctl.save();
		whatsNew.setVisible(false);
		whatsNew.getParent().revalidate();
	}

	private void review()
	{
		if (current != null && current.isLarge())
		{
			nav.say("The full review opens in the migration window");
			return;
		}
		ctl.state().period(Period.ALL);
		ctl.save();
		nav.showTab(SidebarViewState.TAB_PROFIT);
	}
}
