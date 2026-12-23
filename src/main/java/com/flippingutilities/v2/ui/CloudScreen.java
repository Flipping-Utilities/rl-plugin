package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.BackHeader;
import com.flippingutilities.v2.ui.components.CheckRow;
import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.Glyph;
import com.flippingutilities.v2.ui.components.GroupHeader;
import com.flippingutilities.v2.ui.components.Notice;
import com.flippingutilities.v2.ui.components.SectionHeader;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.StatusCard;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Txt;
import com.flippingutilities.v2.ui.components.Ui;
import com.flippingutilities.v2.ui.components.WrapText;
import com.flippingutilities.v2.ui.model.CloudSnapshot;
import com.flippingutilities.v2.ui.model.CloudSource;
import com.flippingutilities.v2.ui.model.CloudSource.Option;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Rectangle;
import java.awt.event.FocusAdapter;
import java.awt.event.FocusEvent;
import java.util.Arrays;
import javax.swing.JPasswordField;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.border.Border;
import javax.swing.border.EmptyBorder;

/**
 * osrs.cloud: a card that says how it does and what to do about it (sign in with what is sent next to the button, approve
 * the code, sync), then a switch for each thing that is sent, and the older login of the Flopper Discord bot. Never shows
 * a token.
 */
public class CloudScreen extends Screen
{
	/** The Plugin Hub asks for these words wherever a plugin sends something. */
	static final String THIRD_PARTY = ", a 3rd party not controlled or verified by the RuneLite developers.";
	private static final String WHAT = "GE trades, offers and IP address";
	private static final String BOT_WHAT = "GE transactions and IP address";
	static final String SENT = "Signing in submits your " + WHAT + " to osrs.cloud" + THIRD_PARTY;
	static final String BOT_SENT = "Signing in submits your " + BOT_WHAT + " to Flipping Utilities" + THIRD_PARTY;

	private final StatusCard signedOut = new StatusCard(null);
	private final StatusCard signingIn = new StatusCard(null);
	private final Txt code = new Txt(Theme.bold().deriveFont(Theme.bold().getSize2D() * 2), Theme.TEXT);
	private final FlatButton signIn;
	private final FlatButton openPage;
	private final FlatButton cancel;
	private final FlatButton syncNow;
	private final StatusCard signedIn;
	private final Txt user = Txt.small("", Theme.LIGHT);
	private final Notice others = new Notice();
	private final SectionHeader sentHead = new SectionHeader("Sent to osrs.cloud");
	private final CheckRow trades;
	private final CheckRow offers;
	private final CheckRow health;
	private final Stack received = new Stack(2);
	private final CheckRow prices;
	private final GroupHeader botHead = new GroupHeader(null, "Flopper Discord bot", Theme.TEXT);
	private final Stack bot = new Stack(0);
	private final StatusCard botOut = new StatusCard(null);
	private final StatusCard botIn;
	private final JPasswordField token = new JPasswordField();
	private final WrapText botHow = WrapText.small("", Theme.TEXT);
	private final FlatButton botSignIn;
	private CloudSnapshot.Bot shownBot;

	public CloudScreen(SidebarController ctl, Nav nav)
	{
		super(ctl, nav);
		BackHeader header = new BackHeader("osrs.cloud", nav::back);
		header.setBorder(new EmptyBorder(4, Theme.PAD, 0, Theme.PAD));
		add(header, BorderLayout.NORTH);

		signIn = FlatButton.primary("Sign in with Discord", () -> act(() -> source().signIn()));
		signedOut.with(sent(SENT, WHAT), signIn);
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
		body.add(new Stack(2).with(sentHead, trades, offers, health));
		prices = option("Prices", "For item pages, instead of the wiki's", Option.CLOUD_PRICES);
		body.add(received.with(new SectionHeader("From osrs.cloud"), prices));

		botHead.air(8).onPress(() ->
		{
			openBot(!bot.isVisible());
			SwingUtilities.invokeLater(() -> bot.scrollRectToVisible(new Rectangle(0, 0, bot.getWidth(), bot.getHeight())));
		});
		botHead.open(false);
		bot.setVisible(false);
		token.getAccessibleContext().setAccessibleName("Token from the Flopper bot");
		token.setPreferredSize(new Dimension(0, 26));
		token.setBackground(Theme.DEEP);
		token.setBorder(field(Theme.CHIP_EDGE));
		token.addFocusListener(new FocusAdapter()
		{
			@Override
			public void focusGained(FocusEvent e)
			{
				token.setBorder(field(Theme.FOCUS));
			}

			@Override
			public void focusLost(FocusEvent e)
			{
				token.setBorder(field(Theme.CHIP_EDGE));
			}
		});
		token.addActionListener(e -> signInBot());
		botSignIn = FlatButton.outline("Sign in to the bot", this::signInBot);
		botOut.with(sent(BOT_SENT, BOT_WHAT), botHow, Ui.row(null, token, botSignIn, 4));
		botIn = new StatusCard(FlatButton.outline("Sign out", () -> act(() -> source().signOutBot())));
		body.add(botHead);
		body.add(bot.with(botOut, botIn));
	}

	private static Border field(Color edge)
	{
		return Theme.box(edge, 2, 5);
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

	private void openBot(boolean open)
	{
		bot.setVisible(open);
		botHead.open(open);
		noteBot();
		revalidate();
	}

	/** How the bot does, while the card that says it is folded away. */
	private void noteBot()
	{
		CloudSnapshot.Bot b = shownBot;
		botHead.note(b == null || bot.isVisible() ? null : b == CloudSnapshot.Bot.TROUBLE ? "can't be reached" : b.signedIn() ? "signed in"
			: b == CloudSnapshot.Bot.EXPIRED ? "sign in again" : "not signed in");
	}

	private void signInBot()
	{
		char[] typed = token.getPassword();
		String value = new String(typed).trim();
		Arrays.fill(typed, '\0');
		if (value.isEmpty())
		{
			token.requestFocusInWindow();
			return;
		}
		token.setText("");
		act(() -> source().signInBot(value));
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

		signedIn.setVisible(c.signedIn());
		sentHead.set(c.signedIn() ? "Sent to osrs.cloud" : "Without signing in", null);
		trades.setVisible(c.signedIn());
		offers.setVisible(c.signedIn());
		received.setVisible(c.signedIn());
		if (c.signedIn())
		{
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
		bindBot(c.getBot());
		if (focused)
		{
			// the card that had the keyboard went: on to the main button of the one that came
			(out ? signIn : c.signedIn() ? syncNow : hasCode ? openPage : cancel).requestFocusInWindow();
		}
		revalidate();
		repaint();
	}

	private void bindBot(CloudSnapshot.Bot b)
	{
		if (b != shownBot && (b == CloudSnapshot.Bot.FAILED || b == CloudSnapshot.Bot.EXPIRED))
		{
			openBot(true);
		}
		shownBot = b;
		noteBot();
		botOut.setVisible(!b.signedIn());
		botIn.setVisible(b.signedIn());
		botHow.rich(b == CloudSnapshot.Bot.FAILED || b == CloudSnapshot.Bot.EXPIRED ? "Paste a new token (type /login to the bot):"
			: "Type /login to the bot, paste its token:");
		botSignIn.disabled(b == CloudSnapshot.Bot.SIGNING_IN ? "Checking your token" : null);
		switch (b)
		{
			case SIGNING_IN:
				botOut.set(null, "Checking your token…", null, false);
				break;
			case FAILED:
				botOut.set(Glyph.ALERT, "That token didn't work", null, true);
				break;
			case EXPIRED:
				botOut.set(Glyph.ALERT, "This sign-in ran out", null, true);
				break;
			case WAITING:
				botIn.set(Glyph.CLOUD_ON, "Ready", "It gets your offers once you log in to the game.", false);
				break;
			case SENDING:
				botIn.set(Glyph.CLOUD_ON, "Gets your offers", "It messages you when one completes or is undercut.", false);
				break;
			case TROUBLE:
				botIn.set(Glyph.ALERT, "Can't be reached", "It is tried again by itself.", true);
				break;
			default:
				botOut.set(null, "A Discord message when an offer completes or is undercut", null, false);
		}
	}

	boolean botOpen()
	{
		return bot.isVisible();
	}

	GroupHeader botHeader()
	{
		return botHead;
	}

	JPasswordField tokenField()
	{
		return token;
	}

	CheckRow tradesRow()
	{
		return trades;
	}

	FlatButton syncNowButton()
	{
		return syncNow;
	}
}
