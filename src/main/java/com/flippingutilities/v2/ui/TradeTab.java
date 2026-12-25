package com.flippingutilities.v2.ui;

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
import javax.swing.border.EmptyBorder;

/**
 * Trade tab: the GE offers grouped by what they need, the watchlist as a table, and how the session goes pinned at the
 * bottom, out of their way. Built for a glance: what needs the player is on top, bigger and amber; what is fine is small
 * and below.
 */
public class TradeTab extends Screen
{
	private final FirstRunCards firstRun;
	private TradeSnapshot snapshot;
	private FirstRunState upgrade;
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
		body.add(firstRun.failed);
		body.add(firstRun.card);
		firstRun.dismissed = this::arrange;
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
		load("trade", () -> ctl.sources().getLive().trade(ctl.scope(), now), s -> bind(s, now));
		load("firstRun", () -> ctl.sources().getMigration().firstRun(ctl.scope()), this::bindFirstRun);
	}

	@Override
	void busyChanged()
	{
		// (when it is done the tab is read again, and has the outcome)
		if (ctl.busy() != null)
		{
			arrange();
		}
	}

	private void bindFirstRun(FirstRunState s)
	{
		upgrade = s;
		arrange();
	}

	/** Where there is nothing to list yet, the first-start card says why and what to do: no second text under it. */
	private void arrange()
	{
		if (snapshot == null || upgrade == null)
		{
			return;
		}
		boolean none = snapshot.activeSlots() == 0;
		boolean watching = !snapshot.getWatchlist().isEmpty();
		firstRun.bind(upgrade, !none || watching, snapshot.isLive());
		boolean told = firstRun.isInPlaceOfEmpty() || snapshot.isLoading();
		boolean known = snapshot.isLive() || !none;
		offersHeader.setVisible(!known && !told);
		offers.setVisible(known && !(told && none));
		offersNote.setVisible(none && !firstRun.isInPlaceOfEmpty());
		watchEmptyHeader.setVisible(!watching && !told);
		watchEmpty.setVisible(!watching && !told);
		body.revalidate();
	}

	void bind(TradeSnapshot s, long now)
	{
		snapshot = s;
		skeleton.setVisible(false);
		boolean canSort = ctl.sources().getUnresolved() != UnresolvedSource.NONE;
		String player = s.isLive() ? player() : null;
		session.set(sessionModel(s, player), canSort ? nav::openUnresolved : null);
		boolean none = s.activeSlots() == 0;
		boolean known = s.isLive() || !none;
		offers.bind(s.getSlots(), now, player);
		offers.setVisible(known);
		offersHeader.setVisible(!known);
		offersNote.setVisible(none);
		if (none)
		{
			AccountRef a = ctl.scopedAccount();
			offersNote.rich(s.isLoading() ? "Your history is loading." : known ? "Place an offer on the Grand Exchange: it shows up here, with what it would make."
				: a == null ? "Log in to see your GE offers and what is left of your GE limits."
				: a.getDisplayName() + " is logged out. Log in to see its offers and what is left of its GE limits.");
		}
		boolean watching = !s.getWatchlist().isEmpty();
		watch.bind(s.getWatchlist(), s.isLive(), now, player);
		watch.setVisible(watching);
		watchEmptyHeader.setVisible(!watching);
		watchEmpty.setVisible(!watching);
		arrange();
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
		SessionText t = SessionText.of(snapshot.isLive(), s.getSessionProfit(), s.getFlips(), s.getMissingBuys(), s.getGpPerHour(), s.getLoggedInMs());
		return SessionBar.Model.builder().player(player).all(player == null ? "all sessions" : "all accounts")
			.session(t.getProfit()).sessionColor(t.getColor()).rate(t.getRate()).from(t.getFrom())
			.missing(s.getMissingBuys() == 0 ? null : (s.getMissingBuys() < 0 ? "some" : UiFormat.exact(s.getMissingBuys())) + " not counted")
			.today(!t.isStarted() && s.getToday() == 0 ? UiFormat.UNKNOWN : UiFormat.signedGp(s.getToday())).todayColor(Theme.profit(s.getToday()))
			.tip("<html>Session: profit since you logged in (or since Reset session), and per hour logged in<br>"
				+ "Today: profit of every session today</html>")
			.build();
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
