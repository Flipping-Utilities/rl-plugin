package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.BackHeader;
import com.flippingutilities.v2.ui.components.CheckRow;
import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.Glyph;
import com.flippingutilities.v2.ui.components.Notice;
import com.flippingutilities.v2.ui.components.SectionHeader;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.StatusCard;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Txt;
import com.flippingutilities.v2.ui.components.Ui;
import com.flippingutilities.v2.ui.components.WrapText;
import com.flippingutilities.v2.ui.model.AccountRef;
import com.flippingutilities.v2.ui.model.CloudSnapshot;
import com.flippingutilities.v2.ui.model.CloudSource;
import com.flippingutilities.v2.ui.model.CloudSource.Option;
import java.awt.BorderLayout;
import java.awt.Dimension;
import javax.swing.SwingConstants;
import javax.swing.border.EmptyBorder;

/**
 * osrs.cloud: a card that says how it does and what to do about it (sign in with what is sent next to the button, approve
 * the code, sync), then a switch for each thing that is sent. Never shows a token.
 */
public class CloudScreen extends Screen
{
	/** The Plugin Hub asks for these words wherever a plugin sends something. */
	static final String THIRD_PARTY = ", a 3rd party not controlled or verified by the RuneLite developers.";
	private static final String WHAT = "GE trades, offers and IP address";
	static final String SENT = "Signing in submits your " + WHAT + " to osrs.cloud" + THIRD_PARTY;
	/** An order that an old version and this one both record can count twice. */
	static final String EVERY_PC = "Several computers? Restart RuneLite on each one first, so they all have this version.";

	private final StatusCard signedOut = new StatusCard(null);
	private final StatusCard signingIn = new StatusCard(null);
	private final Txt code = new Txt(Theme.bold().deriveFont(Theme.bold().getSize2D() * 2), Theme.TEXT);
	/** The names stand above the button that starts sending them. */
	private final CloudAccounts toSend;
	private final CloudAccounts synced;
	private final FlatButton signIn;
	private final FlatButton openPage;
	private final FlatButton cancel;
	private final FlatButton syncNow;
	private final StatusCard signedIn;
	private final Txt user = Txt.small("", Theme.LIGHT);
	private final Notice others = new Notice();
	private final SectionHeader accountsHead = new SectionHeader("Accounts on this computer");
	private final SectionHeader sentHead = new SectionHeader("Sent to osrs.cloud");
	private final CheckRow trades;
	private final CheckRow offers;
	private final CheckRow health;
	private final Stack received = new Stack(2);
	private final CheckRow prices;

	public CloudScreen(SidebarController ctl, Nav nav)
	{
		super(ctl, nav);
		BackHeader header = new BackHeader("osrs.cloud", nav::back);
		header.setBorder(new EmptyBorder(4, Theme.PAD, 0, Theme.PAD));
		add(header, BorderLayout.NORTH);

		signIn = FlatButton.primary("Sign in with Discord", () -> act(() -> source().signIn()));
		toSend = new CloudAccounts("These accounts are synced. Switch one off to keep it on this computer:", this::sync, id -> { }, () -> nav.openOldName(null));
		synced = new CloudAccounts(null, this::sync, id -> act(() -> source().sendAgain(id)), () -> nav.openOldName(null));
		signedOut.with(sent(SENT, WHAT), WrapText.small(EVERY_PC, Theme.LIGHT), toSend, signIn);
		body.add(signedOut);

		openPage = FlatButton.primary("Open the page again", () -> source().openSignInPage());
		code.align(SwingConstants.CENTER).setPreferredSize(new Dimension(0, 40));
		cancel = FlatButton.outline("Cancel", () -> act(() -> source().cancelSignIn()));
		signingIn.with(code, openPage, cancel);
		body.add(signingIn);

		syncNow = FlatButton.outline("Sync now", this::sync);
		signedIn = new StatusCard(syncNow);
		signedIn.with(others, StatusCard.line(user, FlatButton.outline("Sign out", () -> act(() -> source().signOut()))));
		body.add(signedIn);

		trades = option("Trades", "To the site and your other computers", Option.SYNC_TRADES);
		offers = option("Live offers", "Your GE slots as you play", Option.SHARE_OFFERS);
		health = option("Health report", "Anonymous: errors and load times", Option.HEALTH_REPORT);
		body.add(Ui.spacer(2));
		body.add(new Stack(2).with(accountsHead, synced));
		body.add(new Stack(2).with(sentHead, trades, offers, health));
		prices = option("Prices", "For item pages, instead of the wiki's", Option.CLOUD_PRICES);
		body.add(received.with(new SectionHeader("From osrs.cloud"), prices));
	}

	/** The words the Plugin Hub asks for, with what is sent standing out. */
	private static WrapText sent(String sentence, String what)
	{
		return WrapText.small(sentence.replace(what, "{" + what + "}"), Theme.LIGHT);
	}

	private CheckRow option(String name, String what, Option option)
	{
		return new CheckRow(name, what, on -> act(() -> source().set(option, on)));
	}

	private void sync(String accountId, boolean on)
	{
		act(() -> source().sync(accountId, on));
	}

	/** Whether an account is picked or logged in: {@link Nav#openOldName} has one to ask about. */
	private boolean canBeMine()
	{
		return ctl.scopedAccount() != null || ctl.accounts().stream().anyMatch(AccountRef::isLoggedIn);
	}

	private CloudSource source()
	{
		return ctl.sources().getCloud();
	}

	private void act(Runnable r)
	{
		r.run();
		refresh();
	}

	private void sync()
	{
		boolean off = source().cloud().getSync() == CloudSnapshot.Sync.OFF;
		act(() ->
		{
			if (off)
			{
				source().set(Option.SYNC_TRADES, true);
			}
			else
			{
				source().syncNow();
			}
		});
	}

	@Override
	public void refresh()
	{
		bind(source().cloud());
	}

	private void bind(CloudSnapshot c)
	{
		boolean out = c.getSignIn() == CloudSnapshot.SignIn.SIGNED_OUT;
		boolean focused = Ui.hasFocus(signedOut) && !out || Ui.hasFocus(signingIn) && (out || c.signedIn()) || Ui.hasFocus(signedIn) && !c.signedIn();
		signedOut.setVisible(out);
		if (out)
		{
			boolean problem = c.getProblem() != null;
			signedOut.set(problem ? Glyph.ALERT : null, problem ? CloudWords.problem(c.getProblem())
				: "Your flips on the site and on every computer you play on", CloudWords.detail(c), problem);
		}

		signingIn.setVisible(!out && !c.signedIn());
		boolean hasCode = c.getSignIn() == CloudSnapshot.SignIn.CODE;
		code.setVisible(hasCode);
		openPage.setVisible(hasCode);
		code.text(c.getCode() == null ? "" : c.getCode());
		signingIn.set(null, hasCode ? "Approve this code in your browser before " + CloudWords.clock(c.getCodeExpiresAt(), ctl.sources().zone())
			: "Asking osrs.cloud for a code…", null, false);

		if (out)
		{
			toSend.bind(c, canBeMine());
		}
		signedIn.setVisible(c.signedIn());
		accountsHead.setVisible(c.signedIn());
		synced.setVisible(c.signedIn());
		sentHead.set(c.signedIn() ? "Sent to osrs.cloud" : "Without signing in", null);
		trades.setVisible(c.signedIn());
		offers.setVisible(c.signedIn());
		received.setVisible(c.signedIn());
		if (c.signedIn())
		{
			synced.bind(c, canBeMine());
			signedIn.set(CloudWords.glyph(c), CloudWords.state(c, ctl.sources().now()), CloudWords.detail(c), CloudWords.attention(c));
			user.text(c.getUserName() == null ? "Signed in" : "Signed in as " + c.getUserName());
			int n = c.getOthersAccounts().size();
			others.set(Glyph.ALERT, Theme.WARN, n == 0 ? null : String.join(", ", c.getOthersAccounts()) + (n == 1 ? " isn't" : " aren't")
				+ " synced: another osrs.cloud user has " + (n == 1 ? "it." : "them."));
			CloudSnapshot.Sync sync = c.getSync();
			syncNow.setText(sync == CloudSnapshot.Sync.OFF ? "Turn on"
				: sync == CloudSnapshot.Sync.OFFLINE || sync == CloudSnapshot.Sync.SITE_ERROR ? "Try now" : "Sync now");
			// a new plugin comes with a restart, not with another try
			syncNow.setVisible(sync != CloudSnapshot.Sync.PLUGIN_TOO_OLD);
		}
		trades.set(c.isSyncTrades());
		offers.set(c.isShareOffers());
		prices.set(c.isCloudPrices());
		health.set(c.isHealthReport());
		if (focused)
		{
			// the card that had the keyboard went: on to the main button of the one that came
			(out ? signIn : c.signedIn() ? syncNow : hasCode ? openPage : cancel).requestFocusInWindow();
		}
		revalidate();
		repaint();
	}

	CheckRow tradesRow()
	{
		return trades;
	}

	/** The list that shows. */
	CloudAccounts accounts()
	{
		return signedOut.isVisible() ? toSend : synced;
	}

	FlatButton syncNowButton()
	{
		return syncNow;
	}
}
