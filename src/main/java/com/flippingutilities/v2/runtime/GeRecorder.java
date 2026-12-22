package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.live.GeEvent;
import com.flippingutilities.v2.live.GeOfferTracker;
import com.flippingutilities.v2.live.SessionState;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.GameState;
import net.runelite.api.GrandExchangeOffer;

/**
 * From the game's GE events to 2.0's records, for the account logged in here: when an event counts, which account it is
 * of, and what waits. The account's {@link GeOfferTracker} screens the events and names the orders; what it keeps goes to
 * the {@link V2Runtime} (or, when 2.0 couldn't start, to the {@link PendingRecorder}).
 * <ul>
 * <li>Events before the login completed, or at its tick, happened while logged out; so did the empty slots a world hop or
 * a loading screen sends ({@link #offline}).</li>
 * <li>The tracker starts from the account's {@code session.json}, read on the ledger thread; events that come before it is
 * ready wait here, each with the account it came for.</li>
 * <li>A few seconds after login the GE itself is read: slots emptied while logged out send no event, and none is sent at
 * all when the plugin is turned on while logged in.</li>
 * <li>A login while 2.0 waits to start (a switch between the regular and hardcore history) is carried on by
 * {@link #resume}.</li>
 * <li>Seasonal worlds have their own GE under the same account: nothing there is tracked or recorded.</li>
 * </ul>
 * Client thread only. Nothing here blocks: the runtime copies and queues.
 */
@Slf4j
public final class GeRecorder
{
	/** Before the GE is read after a login (it loads a little late). */
	public static final int LOGIN_SLOTS_DELAY_MS = 3_000;
	/** At most this many GE events wait for the tracker (the login burst is 8 to 16). */
	static final int MAX_EARLY_EVENTS = 256;
	/** The tracker's state is saved this long after it changed, and at least this often while logged in. */
	static final long SAVE_AFTER_MS = 2_000;
	static final long SAVE_EVERY_MS = 60_000;

	/** The game client, as far as recording needs it (client thread). */
	public interface Game
	{
		GameState state();

		int tick();

		/** The logged-in account's hash, or null while it isn't known. */
		String account();

		boolean seasonalWorld();

		/** The 8 GE slots, or null. */
		GrandExchangeOffer[] offers();

		/** Runs {@code r} on the client thread, soon. */
		void later(Runnable r);

		void later(Runnable r, int delayMs);
	}

	/** Who records: exactly one of the two is there while an account can be recorded. */
	public interface Records
	{
		/** The running 2.0, or null. */
		V2Runtime runtime();

		/** What keeps offers for 2.0's next start when it couldn't start, or null. */
		PendingRecorder kept();

		/** 2.0 is about to start (the previous runtime still lets go). */
		boolean starting();

		/** Something was recorded (sync may go up now). */
		default void recorded()
		{
		}
	}

	/** The live surfaces: told after the tracker changed. */
	public interface Surfaces
	{
		void tracked(GeOfferTracker.Result r);

		/** The tracker came, went, or changed its session. */
		void trackerChanged();
	}

	/** A GE event that came before the tracker was ready, with what was known of it then. */
	@Value
	private static class Early
	{
		GeEvent event;
		boolean offline;
		/** The account logged in when it came (null: not known yet). */
		String account;
	}

	/** The session a reset replaced. */
	@Value
	public static class SessionUndo
	{
		String account;
		long start;
		long counted;
	}

	private final Game game;
	private final Records records;
	private final Surfaces surfaces;
	private final LongSupplier clock;
	private final Supplier<String> ids;

	private GeOfferTracker tracker;
	/** The account the tracker is for, from the login until the logout (set before the tracker is ready). */
	private volatile String account;
	/** Bumped at each login and logout: what was read for an earlier login is dropped. */
	private int login;
	private int loginTick = -1;
	/** A login that came while 2.0 waits to start: {account, display name}. */
	private String[] deferred;
	private final List<Early> early = new ArrayList<>();
	/** The GE is due to be read, but the tracker isn't ready: read when it is. */
	private Runnable readDue;
	private long lastSaveAt;
	/** The tracker waits for the upgrade's v1 session (read by the runtime listener's thread too). */
	private volatile boolean needSeed;
	private boolean seedAsking;

	public GeRecorder(Game game, Records records, Surfaces surfaces)
	{
		this(game, records, surfaces, System::currentTimeMillis, () -> UUID.randomUUID().toString());
	}

	GeRecorder(Game game, Records records, Surfaces surfaces, LongSupplier clock, Supplier<String> ids)
	{
		this.game = game;
		this.records = records;
		this.surfaces = surfaces;
		this.clock = clock;
		this.ids = ids;
	}

	/** The logged-in account's tracker (slots, session), or null while there is none. */
	public GeOfferTracker tracker()
	{
		return tracker;
	}

	/** The account recorded here, from its login to its logout, or null. Any thread. */
	public String account()
	{
		return account;
	}

	// ------------------------------------------------------------------ login, logout

	/** The account logged in ({@code null}: its hash isn't known; nothing can be recorded for it). */
	public void login(String accountId, String displayName)
	{
		begin(accountId, displayName, game.tick());
	}

	private void begin(String accountId, String displayName, int tick)
	{
		login++;
		tracker = null;
		deferred = null;
		readDue = null;
		if (accountId == null || game.seasonalWorld())
		{
			account = null;
			loginTick = -1;
			early.clear();
			return;
		}
		account = accountId;
		loginTick = tick;
		V2Runtime r = records.runtime();
		PendingRecorder kept = records.kept();
		if (r == null && kept == null && records.starting())
		{
			// an empty tracker would lose session.json's ids and session, then write over it: the login waits, and so do
			// the offers
			deferred = new String[]{accountId, displayName};
			return;
		}
		int gen = login;
		long at = clock.getAsLong();
		lastSaveAt = at;
		if (r == null)
		{
			install(gen, SessionState.EMPTY, null);
		}
		else
		{
			// asked before the login is recorded: the session as the last player left it
			r.loadSession(accountId).whenComplete((s, e) -> game.later(() -> install(gen, s == null ? SessionState.EMPTY : s, r)));
			r.onLogin(accountId, displayName, at);
		}
		game.later(() -> readGe(gen, r, kept, at), LOGIN_SLOTS_DELAY_MS);
	}

	/** 2.0 started, or failed to: a login that waited for it carries on, if the account is still logged in. */
	public void resume()
	{
		String[] d = deferred;
		deferred = null;
		if (d != null && game.state() == GameState.LOGGED_IN && d[0].equals(game.account()))
		{
			// the offers that waited keep what was known of them: at the login's own tick, they are offline
			begin(d[0], d[1], loginTick);
		}
	}

	public void logout()
	{
		String was = account;
		GeOfferTracker t = tracker;
		login++;
		tracker = null;
		account = null;
		deferred = null;
		readDue = null;
		loginTick = -1;
		needSeed = false;
		early.clear();
		V2Runtime r = records.runtime();
		if (t != null)
		{
			long now = clock.getAsLong();
			t.stop(now);
			save(t, now); // before the logout: written with its time, in one write
		}
		if (r != null && was != null)
		{
			r.onLogout(was);
		}
	}

	/** The login screen shows and no account is recorded: what an untracked account's GE sent (an ironman's) goes. */
	public void loginScreen()
	{
		if (account == null)
		{
			early.clear();
		}
	}

	private void install(int gen, SessionState restored, V2Runtime r)
	{
		if (gen != login)
		{
			return; // logged out, or into another account, meanwhile
		}
		GeOfferTracker t = new GeOfferTracker(account, restored, clock, ids);
		tracker = t;
		List<Early> waiting = new ArrayList<>(early);
		early.clear();
		for (Early w : waiting)
		{
			// events of an account that isn't tracked (an ironman logged in before) are dropped
			if (w.account == null || w.account.equals(account))
			{
				track(t, w.event, w.offline);
			}
		}
		Runnable due = readDue;
		readDue = null;
		if (due != null)
		{
			due.run();
		}
		needSeed = r != null && !t.isSeeded();
		askSeed();
		surfaces.trackerChanged();
	}

	/** The GE a few seconds after login. */
	private void readGe(int gen, V2Runtime r, PendingRecorder kept, long at)
	{
		if (gen != login || game.state() != GameState.LOGGED_IN || !account.equals(game.account()))
		{
			return;
		}
		GeOfferTracker t = tracker;
		if (t == null)
		{
			// the events that wait for it come first: a slot they filled and emptied since would end its order here
			readDue = () -> readGe(gen, r, kept, at);
			return;
		}
		GrandExchangeOffer[] offers = game.offers();
		if (settle(t, offers))
		{
			surfaces.trackerChanged();
		}
		// what 2.0 has open and the GE no longer shows ended while logged out
		if (r != null)
		{
			r.onLoginSlots(account, LiveTrades.slots(offers), at);
		}
		else if (kept != null)
		{
			kept.loginSlots(account, LiveTrades.slots(offers), at);
		}
	}

	/**
	 * Brings the tracker in line with the GE: orders of empty slots are dropped, and a slot whose event never came (the
	 * plugin was turned on while logged in) counts as changed while nobody watched. After a login burst nothing is new.
	 */
	private boolean settle(GeOfferTracker t, GrandExchangeOffer[] offers)
	{
		if (offers == null)
		{
			return false;
		}
		boolean changed = t.loginSlots(emptySlots(offers));
		for (int i = 0; i < Math.min(8, offers.length); i++)
		{
			GeEvent e = GeEvent.of(i, offers[i], game.tick());
			changed |= !e.isEmpty() && track(t, e, true);
		}
		return changed;
	}

	/** Which of the 8 slots show no offer. */
	static boolean[] emptySlots(GrandExchangeOffer[] offers)
	{
		boolean[] out = new boolean[8];
		for (int i = 0; i < 8; i++)
		{
			out[i] = i >= offers.length || GeEvent.of(i, offers[i], -1).isEmpty();
		}
		return out;
	}

	// ------------------------------------------------------------------ events

	/** Every {@code GrandExchangeOfferChanged}. */
	public void offerChanged(int slot, GrandExchangeOffer offer)
	{
		if (offer == null || game.seasonalWorld())
		{
			return;
		}
		GeEvent e = GeEvent.of(slot, offer, game.tick());
		boolean offline = offline(e, account != null, loginTick, game.state());
		GeOfferTracker t = tracker;
		if (t == null)
		{
			if (early.size() >= MAX_EARLY_EVENTS)
			{
				early.remove(0); // logged in without a tracker (an ironman): the newest are enough
			}
			early.add(new Early(e, offline, game.account()));
			return;
		}
		track(t, e, offline);
	}

	/**
	 * The event tells what happened while nobody watched: it came before the login completed or at its tick (the game
	 * sends every slot then). A world hop (or a loading screen) sends every slot empty while the game isn't logged in:
	 * those aren't collects (RuneLite's GrandExchangePlugin drops them too), and the orders sent again after are repeats.
	 */
	public static boolean offline(GeEvent e, boolean loggedIn, int loginTick, GameState state)
	{
		return !loggedIn || e.getTick() == loginTick || (e.isEmpty() && state != GameState.LOGGED_IN);
	}

	/** @return false when the event was screened out */
	private boolean track(GeOfferTracker t, GeEvent e, boolean offline)
	{
		GeOfferTracker.Result res;
		try
		{
			res = t.observe(e, offline);
		}
		catch (RuntimeException x)
		{
			log.warn("the GE tracker failed on an event of slot {}", e.getSlot(), x);
			return false;
		}
		if (res == null)
		{
			return false;
		}
		if (res.getTrade() != null)
		{
			record(t.account(), res);
		}
		try
		{
			surfaces.tracked(res);
		}
		catch (RuntimeException x)
		{
			log.warn("the live surfaces failed on an offer", x); // it is recorded already
		}
		return true;
	}

	private void record(String of, GeOfferTracker.Result res)
	{
		V2Runtime r = records.runtime();
		PendingRecorder kept = records.kept();
		// offline (atMin 0): filled at some point since the last logout (the runtime knows when that was)
		if (r != null)
		{
			String id = res.getTrade().getId();
			r.observe(of, res.getTrade(), res.getAtMin(), res.getAtMax(), res.getQuality()).thenAccept(as ->
			{
				if (as != null && !as.equals(id))
				{
					game.later(() -> renamed(of, id, as));
				}
			});
			records.recorded();
		}
		else if (kept != null)
		{
			kept.observe(of, res.getTrade(), res.getAtMin(), res.getAtMax(), res.getQuality());
		}
	}

	/** The runtime recorded an order under the id its first part has. */
	private void renamed(String of, String id, String as)
	{
		GeOfferTracker t = tracker;
		if (t != null && t.account().equals(of) && t.recordedAs(id, as))
		{
			surfaces.trackerChanged();
		}
	}

	// ------------------------------------------------------------------ session

	/** Each game tick: session time, and the tracker's state saved shortly after it changed (or once a minute). */
	public void tick()
	{
		GeOfferTracker t = tracker;
		if (t == null)
		{
			return;
		}
		long now = clock.getAsLong();
		t.tick(now);
		if ((t.isDirty() && now - lastSaveAt >= SAVE_AFTER_MS) || now - lastSaveAt >= SAVE_EVERY_MS)
		{
			save(t, now);
		}
	}

	private void save(GeOfferTracker t, long now)
	{
		lastSaveAt = now;
		SessionState s = t.takeState();
		V2Runtime r = records.runtime();
		if (r != null)
		{
			r.saveSession(t.account(), s);
		}
	}

	/** The runtime changed: an account upgraded at this login may have its v1 session now. Any thread. */
	public void runtimeChanged()
	{
		if (needSeed)
		{
			game.later(this::askSeed);
		}
	}

	/** The v1 session of an account upgraded at this login arrives once the upgrade wrote it. */
	private void askSeed()
	{
		V2Runtime r = records.runtime();
		GeOfferTracker t = tracker;
		if (!needSeed || seedAsking || r == null || t == null)
		{
			return;
		}
		int gen = login;
		seedAsking = true;
		r.liveSeed(t.account()).whenComplete((seed, e) -> game.later(() ->
		{
			seedAsking = false;
			if (gen != login || tracker != t || seed == null)
			{
				return;
			}
			needSeed = false;
			t.seed(seed);
			save(t, clock.getAsLong());
			surfaces.trackerChanged();
		}));
	}

	/**
	 * "Reset session" of the logged-in account: its session starts now.
	 *
	 * @return the session it replaced, for {@link #restoreSession}, or null when no account is recorded here
	 */
	public SessionUndo resetSession()
	{
		GeOfferTracker t = tracker;
		if (t == null)
		{
			return null;
		}
		long now = clock.getAsLong();
		SessionUndo before = new SessionUndo(t.account(), t.sessionStart(), t.sessionMs(now));
		t.resetSession(now);
		save(t, now);
		surfaces.trackerChanged();
		return before;
	}

	/** Undo of {@link #resetSession}: only while the same account is still logged in (else false). */
	public boolean restoreSession(SessionUndo before)
	{
		GeOfferTracker t = tracker;
		if (t == null || before == null || !t.account().equals(before.account))
		{
			return false;
		}
		long now = clock.getAsLong();
		t.restoreSession(before.start, before.counted, now);
		save(t, now);
		surfaces.trackerChanged();
		return true;
	}
}
