package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.live.GeEvent;
import com.flippingutilities.v2.live.GeOfferTracker;
import com.flippingutilities.v2.live.SessionState;
import com.flippingutilities.v2.storage.fills.OfferSeen;
import com.flippingutilities.v2.storage.fills.RecordedAs;
import com.flippingutilities.v2.storage.fills.SlotSnapshot;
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
 * <li>The tracker starts from the account's {@code session.json}, read on the ledger thread. It stays there with the events
 * that come meanwhile ({@link LoginTracking}): they are recorded even if the account logs out before it is ready.</li>
 * <li>A few seconds after login the GE itself is read: slots emptied while logged out send no event, and none is sent at
 * all when the plugin is turned on while logged in.</li>
 * <li>Logins while 2.0 waits to start (its files are being read, or the previous one lets go) are carried on by
 * {@link #resume}, with their events; {@link #keep} saves them when the client closes first.</li>
 * <li>Seasonal worlds have their own GE under the same account: nothing there is tracked or recorded.</li>
 * </ul>
 * Client thread only. Nothing here blocks: the runtime copies and queues.
 */
@Slf4j
public final class GeRecorder
{
	/** Before the GE is read after a login (it loads a little late). */
	public static final int LOGIN_SLOTS_DELAY_MS = 3_000;
	/** The GE is read again after this when the game was loading (a world hop, a new area). */
	static final int READ_AGAIN_MS = 600;
	/** At most this many GE events of nobody known wait for a login (the login burst is 8 to 16). */
	static final int MAX_EARLY_EVENTS = 256;
	/** The tracker's state is saved at least this often while logged in (its session time), besides at every change. */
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

	/** A GE event that came before anything could track it, with what was known of it then. */
	@Value
	private static class Early
	{
		GeEvent event;
		boolean offline;
		long at;
		/** The account logged in when it came (null: not known yet). */
		String account;
	}

	/** A login while 2.0 wasn't running yet, over before it was. */
	@Value
	private static class Visit
	{
		String account;
		String name;
		long at;
		List<Early> events;
		long left;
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
	/** The tracker while the ledger thread has it, else null. */
	private LoginTracking waiting;
	/** The account recorded here, from the login until the logout (set before the tracker is ready). */
	private volatile String account;
	/** Bumped at each login and logout: what was read for an earlier login is dropped. */
	private int login;
	private int loginTick = -1;
	/** A login that came while 2.0 waits to start, or null: its events are {@link #early}. */
	private Visit deferred;
	private final List<Visit> missed = new ArrayList<>();
	private final List<Early> early = new ArrayList<>();
	private boolean saving;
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
		waiting = null;
		deferred = null;
		needSeed = false;
		if (accountId == null || game.seasonalWorld())
		{
			account = null;
			loginTick = -1;
			early.clear();
			return;
		}
		account = accountId;
		loginTick = tick;
		java.util.Arrays.fill(started, false);
		long at = clock.getAsLong();
		if (records.runtime() == null && records.kept() == null && records.starting())
		{
			// the login waits, and so do its offers: a tracker without session.json's ids and session would write over them
			deferred = new Visit(accountId, displayName, at, early, 0);
			return;
		}
		lastSaveAt = at;
		List<Early> before = new ArrayList<>(early);
		early.clear();
		// events of an account that isn't tracked (an ironman logged in before) are dropped
		before.removeIf(e -> e.account != null && !e.account.equals(accountId));
		V2Runtime r = records.runtime();
		int gen = login;
		if (r == null)
		{
			tracker = new GeOfferTracker(accountId, SessionState.EMPTY, clock, ids);
			before.forEach(e -> track(tracker, e.event, e.offline, e.at));
			surfaces.trackerChanged();
		}
		else
		{
			waiting = visit(r, accountId, displayName, at, before);
			askTracker(gen);
		}
		game.later(() -> readGe(gen, at), LOGIN_SLOTS_DELAY_MS);
	}

	private LoginTracking visit(V2Runtime r, String accountId, String displayName, long at, List<Early> events)
	{
		// asked before the login is recorded: the session as the last player left it
		LoginTracking w = r.track(accountId, clock, ids);
		r.onLogin(accountId, displayName, at);
		events.forEach(e -> w.event(e.event, e.offline, e.at));
		records.recorded();
		return w;
	}

	/** Takes the tracker over from the ledger thread, once that is done with every event given to it. */
	private void askTracker(int gen)
	{
		LoginTracking w = waiting;
		w.ready().thenAccept(x -> game.later(() ->
		{
			if (gen != login || waiting != w)
			{
				return; // logged out, or into another account, meanwhile
			}
			x.getResults().forEach(this::show);
			if (!w.isDone(x))
			{
				askTracker(gen);
				return;
			}
			waiting = null;
			tracker = x.getTracker();
			needSeed = !tracker.isSeeded();
			askSeed();
			surfaces.trackerChanged();
		}));
	}

	/** 2.0 started, or failed to: the logins that waited for it carry on, those that ended meanwhile first. */
	public void resume()
	{
		Visit d = deferred;
		deferred = null;
		for (Visit v : new ArrayList<>(missed))
		{
			missed.remove(v);
			replay(v, records.runtime(), records.kept());
		}
		if (d != null && d.account.equals(account))
		{
			// the offers that waited keep what was known of them: at the login's own tick, they are offline
			begin(d.account, d.name, loginTick);
		}
	}

	private void replay(Visit v, V2Runtime r, PendingRecorder kept)
	{
		if (r != null)
		{
			visit(r, v.account, v.name, v.at, v.events).logout(v.left);
			r.onLogout(v.account, v.left);
		}
		else if (kept != null)
		{
			GeOfferTracker t = new GeOfferTracker(v.account, SessionState.EMPTY, clock, ids);
			for (Early e : v.events)
			{
				GeOfferTracker.Result res = t.observe(e.event, e.offline, e.at);
				if (res != null && (res.getTrade() != null || res.getPlaced() != null))
				{
					kept.observe(v.account, res.getTrade() == null ? res.getPlaced() : res.seen());
				}
			}
		}
	}

	/** Logins wait for 2.0, with their offers. */
	public boolean hasWaiting()
	{
		return deferred != null || !missed.isEmpty();
	}

	/** The client closes, or the plugin is turned off, before 2.0 started: what waits for it is kept for its next start. */
	public void keep(PendingRecorder kept)
	{
		if (deferred != null)
		{
			leave(clock.getAsLong());
		}
		missed.forEach(v -> replay(v, null, kept));
		missed.clear();
	}

	private void leave(long now)
	{
		Visit d = deferred;
		deferred = null;
		List<Early> events = new ArrayList<>(early);
		events.removeIf(e -> e.account != null && !e.account.equals(d.account));
		early.clear();
		missed.add(new Visit(d.account, d.name, d.at, events, now));
	}

	public void logout()
	{
		String was = account;
		GeOfferTracker t = tracker;
		long now = clock.getAsLong();
		login++;
		tracker = null;
		account = null;
		loginTick = -1;
		needSeed = false;
		if (deferred != null)
		{
			leave(now);
		}
		early.clear();
		V2Runtime r = records.runtime();
		if (t != null)
		{
			t.stop(now);
			save(t, now); // before the logout: written with its time, in one write
		}
		else if (waiting != null)
		{
			waiting.logout(now);
		}
		waiting = null;
		if (r != null && was != null)
		{
			r.onLogout(was, now);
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

	/**
	 * The slots as they are, but empty where an order started since the login: what was there when it came is gone, and the new
	 * one is recorded by its events.
	 */
	private List<SlotSnapshot> atLogin(GrandExchangeOffer[] offers)
	{
		List<SlotSnapshot> out = new ArrayList<>(LiveTrades.slots(offers));
		for (int i = 0; i < out.size(); i++)
		{
			if (started[out.get(i).getSlot()])
			{
				out.set(i, SlotSnapshot.empty(out.get(i).getSlot()));
			}
		}
		return out;
	}

	/** The GE a few seconds after login. */
	private void readGe(int gen, long at)
	{
		if (gen != login)
		{
			return;
		}
		GrandExchangeOffer[] offers = game.state() == GameState.LOGGED_IN && account.equals(game.account()) ? game.offers() : null;
		if (offers == null)
		{
			// loading (a hop, a new area): what ended while logged out would stay open until the next login
			game.later(() -> readGe(gen, at), READ_AGAIN_MS);
			return;
		}
		GeOfferTracker t = tracker;
		if (t == null)
		{
			waiting.read(emptySlots(offers), shown(offers), clock.getAsLong());
		}
		else if (settle(t, offers))
		{
			surfaces.trackerChanged();
		}
		// what 2.0 has open and the GE no longer shows ended while logged out
		V2Runtime r = records.runtime();
		PendingRecorder kept = records.kept();
		if (r != null)
		{
			r.onLoginSlots(account, atLogin(offers), at);
		}
		else if (kept != null)
		{
			kept.loginSlots(account, atLogin(offers), at);
		}
	}

	/**
	 * Brings the tracker in line with the GE: orders of empty slots are dropped, and a slot whose event never came (the
	 * plugin was turned on while logged in) counts as changed while nobody watched. After a login burst nothing is new.
	 */
	private boolean settle(GeOfferTracker t, GrandExchangeOffer[] offers)
	{
		boolean changed = t.loginSlots(emptySlots(offers));
		for (GeEvent e : shown(offers))
		{
			changed |= track(t, e, true, clock.getAsLong());
		}
		return changed;
	}

	private List<GeEvent> shown(GrandExchangeOffer[] offers)
	{
		List<GeEvent> out = new ArrayList<>();
		for (int i = 0; i < Math.min(8, offers.length); i++)
		{
			GeEvent e = GeEvent.of(i, offers[i], game.tick());
			if (!e.isEmpty())
			{
				out.add(e);
			}
		}
		return out;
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

	/** Slots an order was seen starting in since the login. */
	private final boolean[] started = new boolean[8];

	/** Every {@code GrandExchangeOfferChanged}. */
	public void offerChanged(int slot, GrandExchangeOffer offer)
	{
		if (offer == null || game.seasonalWorld())
		{
			return;
		}
		GeEvent e = GeEvent.of(slot, offer, game.tick());
		boolean offline = offline(e, account != null, loginTick, game.state());
		long at = clock.getAsLong();
		started[slot] |= !offline && e.isStart();
		if (tracker != null)
		{
			track(tracker, e, offline, at);
		}
		else if (waiting != null)
		{
			waiting.event(e, offline, at);
			records.recorded();
		}
		else
		{
			if (account == null && early.size() >= MAX_EARLY_EVENTS)
			{
				early.remove(0); // logged in without a tracker (an ironman): the newest are enough
			}
			early.add(new Early(e, offline, at, game.account()));
		}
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
	private boolean track(GeOfferTracker t, GeEvent e, boolean offline, long at)
	{
		GeOfferTracker.Result res;
		try
		{
			res = t.observe(e, offline, at);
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
		else if (res.getPlaced() != null)
		{
			placed(t.account(), res.getPlaced());
		}
		saveSoon();
		show(res);
		return true;
	}

	private void show(GeOfferTracker.Result res)
	{
		try
		{
			surfaces.tracked(res);
		}
		catch (RuntimeException x)
		{
			log.warn("the live surfaces failed on an offer", x); // it is recorded already
		}
	}

	private void placed(String of, OfferSeen offer)
	{
		V2Runtime r = records.runtime();
		PendingRecorder kept = records.kept();
		if (r != null)
		{
			r.observe(of, offer);
		}
		else if (kept != null)
		{
			kept.observe(of, offer);
		}
	}

	private void record(String of, GeOfferTracker.Result res)
	{
		V2Runtime r = records.runtime();
		PendingRecorder kept = records.kept();
		if (r != null)
		{
			String id = res.getTrade().getId();
			r.observe(of, res.seen()).thenAccept(as ->
			{
				if (as != null && !as.isAsSeen(id))
				{
					game.later(() -> renamed(of, id, as));
				}
			});
			records.recorded();
		}
		else if (kept != null)
		{
			kept.observe(of, res.seen());
		}
	}

	/** Once for everything that changed in this pass of the client thread: an order placed is nowhere else yet. */
	private void saveSoon()
	{
		if (!saving)
		{
			saving = true;
			game.later(() ->
			{
				saving = false;
				if (tracker != null && tracker.isDirty())
				{
					save(tracker, clock.getAsLong());
				}
			});
		}
	}

	/** The runtime recorded an order under the id its first part has. */
	private void renamed(String of, String id, RecordedAs as)
	{
		GeOfferTracker t = tracker;
		if (t != null && t.account().equals(of) && t.recordedAs(id, as))
		{
			saveSoon();
			surfaces.trackerChanged();
		}
	}

	// ------------------------------------------------------------------ session

	/** Each game tick: session time, and once a minute the tracker's state. */
	public void tick()
	{
		GeOfferTracker t = tracker;
		if (t == null)
		{
			return;
		}
		long now = clock.getAsLong();
		t.tick(now);
		if (now - lastSaveAt >= SAVE_EVERY_MS)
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

	/**
	 * The runtime changed: an account upgraded at this login may have its v1 session now, and offers that waited their trade
	 * ids. Any thread.
	 */
	public void runtimeChanged()
	{
		if (needSeed)
		{
			game.later(this::askSeed);
		}
		V2Runtime r = records.runtime();
		String of = account;
		if (r != null && of != null)
		{
			r.takeRenamed(of).forEach((id, as) -> game.later(() -> renamed(of, id, as)));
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
