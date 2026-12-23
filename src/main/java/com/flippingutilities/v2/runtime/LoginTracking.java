package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.live.GeEvent;
import com.flippingutilities.v2.live.GeOfferTracker;
import com.flippingutilities.v2.live.SessionState;
import com.flippingutilities.v2.storage.fills.OfferSeen;
import com.flippingutilities.v2.storage.fills.RecordedAs;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import lombok.Value;

/**
 * The GE tracker of a login until the client thread has it. The tracker starts from {@code session.json}, which only the
 * ledger thread reads, and that thread can be busy for a while (an upgrade, a long history opening). The login's events
 * don't wait in the client for it: each goes to the ledger thread as it comes and is tracked and recorded there, in order
 * with the login and the logout. So nothing is lost when the player logs out, or the client closes, before the tracker
 * is ready.
 * <p>
 * {@link #ready} hands the tracker over once the ledger thread is done with every event it was given; until then the
 * ledger thread owns it. Methods: client thread.
 */
final class LoginTracking
{
	/** The runtime, for this account. */
	interface Ledger
	{
		/** Runs it on the ledger thread, after what was given before. */
		void run(Runnable r);

		/** The account's session as its last player left it. Ledger thread. */
		SessionState session();

		/** Records an offer now; what it is recorded as, or null while it waits. Ledger thread. */
		RecordedAs record(OfferSeen offer);

		/** Saves the tracker's state now. Ledger thread. */
		void save(SessionState state);
	}

	/** The tracker, and what the events it saw on the ledger thread did, for the live surfaces. */
	@Value
	static class Ready
	{
		GeOfferTracker tracker;
		List<GeOfferTracker.Result> results;
		int handled;
	}

	private final Ledger ledger;
	private GeOfferTracker tracker;
	private List<GeOfferTracker.Result> results = new ArrayList<>();
	/** What the ledger thread is done with, and what it was given. */
	private int handled;
	private int given;

	LoginTracking(String account, Ledger ledger, LongSupplier clock, Supplier<String> ids)
	{
		this.ledger = ledger;
		ledger.run(() -> tracker = new GeOfferTracker(account, ledger.session(), clock, ids));
	}

	private void give(Runnable r)
	{
		given++;
		ledger.run(() ->
		{
			try
			{
				r.run();
			}
			finally
			{
				handled++;
			}
		});
	}

	void event(GeEvent e, boolean offline, long at)
	{
		give(() -> track(e, offline, at));
	}

	/** What the GE shows a few seconds after the login. */
	void read(boolean[] empty, List<GeEvent> shown, long at)
	{
		give(() ->
		{
			tracker.loginSlots(empty);
			shown.forEach(e -> track(e, true, at));
		});
	}

	private void track(GeEvent e, boolean offline, long at)
	{
		GeOfferTracker.Result r = tracker.observe(e, offline, at);
		if (r == null)
		{
			return;
		}
		if (r.getTrade() != null)
		{
			String id = r.getTrade().getId();
			RecordedAs as = ledger.record(r.seen());
			if (as != null && !as.isAsSeen(id))
			{
				tracker.recordedAs(id, as);
			}
		}
		else if (r.getPlaced() != null)
		{
			ledger.record(r.getPlaced());
		}
		ledger.save(tracker.takeState(at));
		results.add(r);
	}

	/** The account logged out before the tracker was handed over. */
	void logout(long at)
	{
		ledger.run(() ->
		{
			tracker.stop(at);
			ledger.save(tracker.takeState(at));
		});
	}

	/** Completes on the ledger thread; the tracker is the client's when {@link #isDone} says so, else ask again. */
	CompletableFuture<Ready> ready()
	{
		CompletableFuture<Ready> f = new CompletableFuture<>();
		ledger.run(() ->
		{
			List<GeOfferTracker.Result> done = results;
			results = new ArrayList<>();
			f.complete(new Ready(tracker, done, handled));
		});
		return f;
	}

	/** No event was given since: the ledger thread is done with the tracker. */
	boolean isDone(Ready r)
	{
		return r.handled == given;
	}
}
