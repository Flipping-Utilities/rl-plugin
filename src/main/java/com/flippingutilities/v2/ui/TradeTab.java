package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.Glyph;
import com.flippingutilities.v2.ui.components.GroupHeader;
import com.flippingutilities.v2.ui.components.SessionBar;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.TradeSkeleton;
import com.flippingutilities.v2.ui.components.WrapText;
import com.flippingutilities.v2.ui.model.AccountRef;
import com.flippingutilities.v2.ui.model.FirstRunState;
import com.flippingutilities.v2.ui.model.SessionStrip;
import com.flippingutilities.v2.ui.model.TradeSnapshot;
import com.flippingutilities.v2.ui.model.UnresolvedSource;
import java.awt.BorderLayout;
import java.util.HashMap;
import java.util.Map;
import javax.swing.border.EmptyBorder;

/**
 * Trade tab: the GE offers grouped by what they need, the watchlist as a table, and how the session goes pinned at the
 * bottom, out of their way. Built for a glance: what needs the player is on top, bigger and amber; what is fine is small
 * and below.
 */
public class TradeTab extends Screen
{
	private final FirstRunCards firstRun;
	private final SessionBar session = new SessionBar();
	private final TradeSkeleton skeleton = new TradeSkeleton();
	private final OfferList offers;
	/** Heads the note of an account whose offers can't be seen. */
	private final GroupHeader offersHeader = new GroupHeader(null, "Offers", Theme.TEXT);
	/** In place of the offers when there are none: where they come from. */
	private final WrapText offersNote = WrapText.small("", Theme.DETAIL);
	private final WatchTable watch;
	private final GroupHeader watchEmptyHeader = new GroupHeader(null, "Watchlist", Theme.TEXT).air(4);
	private final WrapText watchEmpty = WrapText.small("Items you trade or star are listed here, with their margin after tax and how"
		+ " many you can still buy. Search for any item above.", Theme.DETAIL);

	public TradeTab(SidebarController ctl, Nav nav)
	{
		super(ctl, nav);
		firstRun = new FirstRunCards(ctl, nav);
		offers = new OfferList(ctl.sources().getIcons(), nav);
		watch = new WatchTable(ctl, nav);
		body.setBorder(new EmptyBorder(1, Theme.PAD, 6, Theme.PAD));
		body.add(firstRun.notices);
		body.add(firstRun.whatsNew);
		body.add(firstRun.setup);
		body.add(firstRun.banner);
		body.add(firstRun.bannerNote);
		body.add(skeleton);
		body.add(new Stack(1).with(offersHeader, offers, offersNote, watch, watchEmptyHeader, watchEmpty));
		add(session, BorderLayout.SOUTH);
		// until the first read lands nothing here is known to be empty
		offersHeader.setVisible(false);
		offers.setVisible(false);
		offersNote.setVisible(false);
		watch.setVisible(false);
		watchEmptyHeader.setVisible(false);
		watchEmpty.setVisible(false);
	}

	@Override
	public void refresh()
	{
		long now = ctl.sources().now();
		ctl.load("trade", () -> ctl.sources().getLive().trade(ctl.scope(), now), s -> bind(s, now));
		ctl.load("firstRun", () -> ctl.sources().getMigration().firstRun(ctl.scope()), this::bindFirstRun);
	}

	private void bindFirstRun(FirstRunState s)
	{
		firstRun.bind(s);
		body.revalidate();
	}

	void bind(TradeSnapshot s, long now)
	{
		skeleton.setVisible(false);
		boolean canSort = ctl.sources().getUnresolved() != UnresolvedSource.NONE;
		String player = s.isLive() ? player() : null;
		session.set(sessionModel(s, player), canSort ? nav::openUnresolved : null);
		boolean none = s.activeSlots() == 0;
		boolean known = s.isLive() || !none;
		Map<Integer, Long> wikiSell = new HashMap<>();
		s.getWatchlist().forEach(w -> wikiSell.put(w.getItemId(), w.getWikiSell()));
		offers.bind(s.getSlots(), now, player, wikiSell::get);
		offers.setVisible(known);
		offersHeader.setVisible(!known);
		offersNote.setVisible(none);
		if (none)
		{
			AccountRef a = ctl.scopedAccount();
			offersNote.rich(known ? "Place an offer on the Grand Exchange: it shows up here, with what it would make."
				: a == null ? "Log in to see your GE offers and what is left of your GE limits."
				: a.getDisplayName() + " is logged out. Log in to see its offers and what is left of its GE limits.");
		}
		boolean watching = !s.getWatchlist().isEmpty();
		watch.bind(s.getWatchlist(), s.isLive(), now, player);
		watch.setVisible(watching);
		watchEmptyHeader.setVisible(!watching);
		watchEmpty.setVisible(!watching);
	}

	/** Whose offers these are, when all accounts are shown together; else null, the account button says it. */
	private String player()
	{
		return !ctl.scope().isAll() ? null
			: ctl.accounts().stream().filter(AccountRef::isLoggedIn).map(AccountRef::getDisplayName).findFirst().orElse(null);
	}

	/** The three numbers and the words that tie them together: so many flips in so long is that much an hour. */
	static SessionBar.Model sessionModel(TradeSnapshot snapshot, String player)
	{
		SessionStrip s = snapshot.getSession();
		long profit = s.getSessionProfit();
		boolean started = snapshot.isLive() && (profit != 0 || s.getFlips() > 0 || s.getMissingBuys() != 0 || s.getLoggedInMs() > 0);
		boolean traded = profit != 0 || s.getFlips() > 0;
		return SessionBar.Model.builder().player(player).all(player == null ? "all sessions" : "all accounts")
			.session(started ? UiFormat.signedGp(profit) : UiFormat.UNKNOWN).sessionColor(Theme.profit(profit))
			.rate(started && traded && s.getGpPerHour() != null ? UiFormat.signedGp(s.getGpPerHour()) + "/h" : "")
			.from(from(snapshot, started, traded))
			.missing(s.getMissingBuys() == 0 ? null : (s.getMissingBuys() < 0 ? "some" : UiFormat.exact(s.getMissingBuys())) + " not counted")
			.today(!started && s.getToday() == 0 ? UiFormat.UNKNOWN : UiFormat.signedGp(s.getToday())).todayColor(Theme.profit(s.getToday()))
			.tip("<html>Session: profit since you logged in (or since Reset session), and per hour logged in<br>"
				+ "Today: profit of every session today</html>")
			.build();
	}

	private static String from(TradeSnapshot snapshot, boolean started, boolean traded)
	{
		SessionStrip s = snapshot.getSession();
		if (!snapshot.isLive())
		{
			return "logged out";
		}
		if (!started)
		{
			return "starts with your first offer";
		}
		String time = s.getLoggedInMs() < 60_000 ? "" : " in " + UiFormat.duration(s.getLoggedInMs());
		if (!traded)
		{
			return "no sales" + time;
		}
		// a source that doesn't count flips still knows the profit
		return s.getFlips() == 0 ? "since you logged in" : UiFormat.plural(s.getFlips(), "flip", "flips") + time;
	}

	/**
	 * A toast stands in the session bar's place while it shows, so the lists above keep their height: no row is sliced and
	 * nothing moves.
	 */
	@Override
	void toastShown(boolean shown)
	{
		session.setVisible(!shown);
	}

	OfferList offers()
	{
		return offers;
	}

	WatchTable watch()
	{
		return watch;
	}

	SessionBar session()
	{
		return session;
	}
}
