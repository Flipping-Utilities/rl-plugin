package com.flippingutilities.ui.login;

import com.flippingutilities.controller.FlippingPlugin;
import com.flippingutilities.osrscloud.OsrsCloudSession;
import com.flippingutilities.osrscloud.SiteApi;
import com.flippingutilities.osrscloud.SiteSession;
import com.flippingutilities.v2.sync.SyncV2Status;
import com.flippingutilities.ui.uiutilities.CustomColors;
import net.runelite.client.ui.FontManager;
import net.runelite.client.ui.ColorScheme;
import net.runelite.client.util.LinkBrowser;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.border.CompoundBorder;
import javax.swing.border.EmptyBorder;
import javax.swing.border.MatteBorder;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.FlowLayout;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * The osrs.cloud part of the login panel: "Log in with osrs.cloud (Discord)" (device login), then who is connected
 * and how the trade sync is doing. Sits above the legacy Flopper token login, which keeps working alongside it.
 * Every update happens on the EDT; the handler's callbacks are bounced to it.
 */
public class SiteLoginPanel extends JPanel
{
	private final OsrsCloudSession handler;
	private final FlippingPlugin plugin;
	private final JLabel status = new JLabel();
	private final JLabel code = new JLabel("", JLabel.CENTER);
	private final JPanel buttons = new JPanel(new FlowLayout(FlowLayout.CENTER, 8, 0));
	private final JButton login = LoginButtons.filled(new JButton("Log in with osrs.cloud (Discord)"), CustomColors.DISCORD_BLURPLE, Color.WHITE);
	private final JButton openPage = new JButton("Open login page");
	private final JButton cancel = new JButton("Cancel");
	private final JButton syncNow = new JButton("Sync now");
	private final JButton logout = new JButton("Log out");
	/** Refreshes the "synced Xs ago" text. A swing timer runs on the EDT and is stopped by {@link #dispose()}. */
	private final Timer refreshTimer = new Timer(1000, e -> refresh());
	/** Sign-in and sync status changes arrive on the osrs.cloud thread. */
	private final Runnable statusListener = () -> SwingUtilities.invokeLater(this::refresh);
	private CompletableFuture<Void> pendingLogin;
	private String verificationUrl;
	private String loginError;

	public SiteLoginPanel(OsrsCloudSession handler, FlippingPlugin plugin)
	{
		super(new BorderLayout(0, 6));
		this.handler = handler;
		this.plugin = plugin;
		setBackground(ColorScheme.DARK_GRAY_COLOR);
		setBorder(new CompoundBorder(new MatteBorder(0, 0, 1, 0, ColorScheme.MEDIUM_GRAY_COLOR), new EmptyBorder(12, 20, 12, 20)));

		JLabel title = new JLabel("osrs.cloud", JLabel.CENTER);
		title.setFont(FontManager.getRunescapeBoldFont());
		title.setForeground(CustomColors.CHEESE);
		add(title, BorderLayout.NORTH);

		status.setFont(FontManager.getRunescapeFont());
		status.setForeground(ColorScheme.LIGHT_GRAY_COLOR);
		status.setHorizontalAlignment(JLabel.CENTER);
		status.setName("osrsCloudStatus");
		code.setFont(FontManager.getRunescapeBoldFont());
		code.setForeground(ColorScheme.GRAND_EXCHANGE_PRICE);
		code.setName("osrsCloudCode");
		code.getAccessibleContext().setAccessibleName("osrs.cloud login code");
		JPanel middle = new JPanel(new BorderLayout(0, 4));
		middle.setOpaque(false);
		middle.add(status, BorderLayout.NORTH);
		middle.add(code, BorderLayout.CENTER);
		add(middle, BorderLayout.CENTER);

		buttons.setOpaque(false);
		add(buttons, BorderLayout.SOUTH);

		login.setName("osrsCloudLogin");
		login.setToolTipText("Log in on osrs.cloud with Discord to sync your trades and live slots");
		login.addActionListener(e -> startLogin());
		openPage.setToolTipText("Open the osrs.cloud page where you approve this login");
		openPage.addActionListener(e -> {
			if (verificationUrl != null)
			{
				LinkBrowser.browse(verificationUrl);
			}
		});
		cancel.addActionListener(e -> {
			handler.cancelDeviceLogin();
			pendingLogin = null;
			refresh();
		});
		syncNow.setToolTipText("Sync your trades with osrs.cloud now");
		syncNow.addActionListener(e -> handler.syncNow());
		logout.setToolTipText("Stop syncing with osrs.cloud on this computer");
		logout.addActionListener(e -> {
			int result = JOptionPane.showOptionDialog(logout,
				"Your trades stay on osrs.cloud. Log in again to resume syncing.",
				"Log out of osrs.cloud?", JOptionPane.YES_NO_OPTION, JOptionPane.QUESTION_MESSAGE,
				null, new String[]{"Log out", "Cancel"}, "Cancel");
			if (result == JOptionPane.YES_OPTION)
			{
				handler.logout();
			}
		});

		handler.addStatusListener(statusListener);
		refresh();
		refreshTimer.start();
	}

	public void dispose()
	{
		handler.removeStatusListener(statusListener);
		refreshTimer.stop();
		handler.cancelDeviceLogin();
	}

	private void startLogin()
	{
		boolean consent = JOptionPane.showOptionDialog(this,
			"Logging in to osrs.cloud will submit your GE trades, offers and IP address to osrs.cloud,\n"
				+ "a 3rd party not controlled or verified by the RuneLite developers",
			"Are you sure?", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE,
			null, new String[]{"Yes", "No"}, "No") == JOptionPane.YES_OPTION;
		if (!consent)
		{
			return;
		}
		// agreeing to submit trades is the opt-in for "Sync trades with osrs.cloud" (Privacy & sync, off by default)
		if (!plugin.getConfig().syncTrades())
		{
			plugin.getConfigManager().setConfiguration(FlippingPlugin.CONFIG_GROUP, "syncTrades", true);
		}
		loginError = null;
		verificationUrl = null;
		code.setText("");
		CompletableFuture<Void> login = handler.startDeviceLogin(deviceCode -> SwingUtilities.invokeLater(() -> showCode(deviceCode)));
		pendingLogin = login;
		login.whenComplete((ok, error) -> SwingUtilities.invokeLater(() -> {
			if (pendingLogin != login)
			{
				return;
			}
			pendingLogin = null;
			if (error != null && !(unwrap(error) instanceof CancellationException))
			{
				Throwable cause = unwrap(error);
				loginError = cause.getMessage() != null ? cause.getMessage() : cause.toString();
			}
			code.setText("");
			refresh();
		}));
		refresh();
	}

	private void showCode(SiteApi.DeviceCode deviceCode)
	{
		verificationUrl = deviceCode.getVerification_uri_complete() != null
			? deviceCode.getVerification_uri_complete()
			: com.flippingutilities.v2.settings.OsrsCloudHosts.site(plugin.getConfig().siteUrl()) + "/plugin-login?code=" + deviceCode.getUser_code();
		code.setText(deviceCode.getUser_code());
		LinkBrowser.browse(verificationUrl);
		refresh();
	}

	private static Throwable unwrap(Throwable e)
	{
		return e instanceof CompletionException && e.getCause() != null ? e.getCause() : e;
	}

	void refresh()
	{
		buttons.removeAll();
		if (pendingLogin != null)
		{
			status.setText(html(code.getText().isEmpty()
				? "Starting the login..."
				: "Approve this code on the page that opened in your browser:"));
			buttons.add(openPage);
			buttons.add(cancel);
			openPage.setEnabled(verificationUrl != null);
		}
		else if (!handler.isLoggedIn())
		{
			String reason = loginError != null ? loginError : handler.getAuth().getLastLogoutReason();
			status.setText(html(reason != null
				? "<span style='color:#ff6347'>" + escape(reason) + "</span>"
				: "Sync your trade history and live offers with osrs.cloud"));
			buttons.add(login);
		}
		else
		{
			SiteSession session = handler.getAuth().getSession();
			String who = session.getUserName() != null ? session.getUserName() : "your osrs.cloud account";
			status.setText(html("Connected as <b>" + escape(who) + "</b><br>" + syncText()));
			if (plugin.getConfig().syncTrades())
			{
				buttons.add(syncNow);
			}
			buttons.add(logout);
		}
		buttons.revalidate();
		buttons.repaint();
	}

	private String syncText()
	{
		if (!plugin.getConfig().syncTrades())
		{
			return "Trade sync is off in the plugin settings";
		}
		SyncV2Status s = handler.syncStatus();
		if (s == null)
		{
			return "Trades sync once the trade history is loaded";
		}
		StringBuilder text = new StringBuilder();
		switch (s.getState())
		{
			case IDLE:
				text.append(s.getDetail() != null ? "Trades sync soon: " + escape(s.getDetail()) : "Syncing your trades...");
				break;
			case WRITER:
			case FOLLOWER:
			case SYNCED:
				text.append("Trades in sync with osrs.cloud");
				break;
			case OFFLINE:
				text.append("<span style='color:#ff6347'>Sync problem: ").append(escape(s.getDetail()))
					.append("</span><br>Retrying; your trades are kept until they go up");
				break;
			case INCOMPATIBLE:
			case UNAUTHORIZED:
			default:
				text.append("<span style='color:#ff6347'>").append(escape(s.getDetail() != null ? s.getDetail() : s.getState().name()))
					.append("</span>");
				break;
		}
		long otherUser = s.getAccounts().values().stream().filter(a -> a == SyncV2Status.AccountState.OTHER_USER).count();
		if (otherUser > 0)
		{
			text.append("<br>Not synced: ").append(otherUser).append(otherUser == 1 ? " account is" : " accounts are")
				.append(" linked to another osrs.cloud user");
		}
		if (s.getRefusedForGood() > 0)
		{
			text.append("<br>").append(s.getRefusedForGood()).append(" lines refused by osrs.cloud (see the RuneLite log)");
		}
		return text.toString();
	}

	private static String html(String body)
	{
		return "<html><div style='text-align:center'>" + body + "</div></html>";
	}

	private static String escape(String s)
	{
		return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
	}
}
