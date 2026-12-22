package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.live.GeOfferTracker;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.runelite.api.GameState;
import net.runelite.api.GrandExchangeOffer;
import net.runelite.api.GrandExchangeOfferState;

/**
 * The game as {@link GeRecorder} sees it: one account's 8 GE slots, and the events the client sends about them with
 * their quirks (README "Documenting RL events"): every event twice, a buying/selling event with every unit filled before
 * the bought/sold one, every slot empty and then as it is at login and at a world hop.
 */
final class GameSim implements GeRecorder.Game
{
	/** One GE order. */
	static final class Order implements GrandExchangeOffer
	{
		final int item;
		final boolean buy;
		final int total;
		final int price;
		int filled;
		GrandExchangeOfferState state;
		/** Units the plugin was shown while it could record them. */
		int seen;
		/** The plugin has seen the order before. */
		boolean known;
		/** A crash may have lost that the plugin saw it start: whether a fill nobody watched is recorded is open. */
		boolean unsure;

		Order(int item, boolean buy, int total, int price)
		{
			this.item = item;
			this.buy = buy;
			this.total = total;
			this.price = price;
			this.state = buy ? GrandExchangeOfferState.BUYING : GrandExchangeOfferState.SELLING;
		}

		boolean active()
		{
			return state == GrandExchangeOfferState.BUYING || state == GrandExchangeOfferState.SELLING;
		}

		/** The order as the client shows it now (the game's object is reused: events copy it). */
		Order copy()
		{
			Order o = new Order(item, buy, total, price);
			o.filled = filled;
			o.state = state;
			return o;
		}

		@Override
		public int getQuantitySold()
		{
			return filled;
		}

		@Override
		public int getItemId()
		{
			return item;
		}

		@Override
		public int getTotalQuantity()
		{
			return total;
		}

		@Override
		public long getPrice()
		{
			return price;
		}

		@Override
		public long getSpent()
		{
			return (long) filled * price;
		}

		@Override
		public GrandExchangeOfferState getState()
		{
			return state;
		}

		@Override
		public String toString()
		{
			return (buy ? "buy " : "sell ") + filled + "/" + total + " of " + item + " @" + price + " " + state;
		}
	}

	private static final Order EMPTY = new Order(0, true, 0, 0);

	static
	{
		EMPTY.state = GrandExchangeOfferState.EMPTY;
	}

	/** One task for the client thread. */
	private static final class Later
	{
		final long due;
		final Runnable run;

		Later(long due, Runnable run)
		{
			this.due = due;
			this.run = run;
		}
	}

	final String account;
	final AtomicLong now;
	final Order[] slots = new Order[8];
	/** Every order ever placed. */
	final List<Order> orders = new ArrayList<>();
	GameState state = GameState.LOGIN_SCREEN;
	int tick = 1;
	boolean seasonal;
	/** While true the client's slots read empty (the GE hasn't loaded). */
	boolean loading;
	/** The plugin that is on in this client, or null. */
	GeRecorder plugin;
	/** What the live surfaces were told. */
	final List<GeOfferTracker.Result> shown = new ArrayList<>();
	private final ConcurrentLinkedQueue<Later> queue = new ConcurrentLinkedQueue<>();
	private final AtomicInteger ids = new AtomicInteger();

	GameSim(String account, AtomicLong now)
	{
		this.account = account;
		this.now = now;
	}

	/** Turns the plugin on over {@code records}. */
	GeRecorder plugIn(GeRecorder.Records records, String idPrefix)
	{
		queue.clear();
		plugin = new GeRecorder(this, records, new GeRecorder.Surfaces()
		{
			@Override
			public void tracked(GeOfferTracker.Result r)
			{
				shown.add(r);
			}

			@Override
			public void trackerChanged()
			{
			}
		}, now::get, () -> idPrefix + ids.incrementAndGet());
		return plugin;
	}

	// ------------------------------------------------------------------ the client

	@Override
	public GameState state()
	{
		return state;
	}

	@Override
	public int tick()
	{
		return tick;
	}

	@Override
	public String account()
	{
		return state == GameState.LOGIN_SCREEN ? null : account;
	}

	@Override
	public boolean seasonalWorld()
	{
		return seasonal;
	}

	@Override
	public GrandExchangeOffer[] offers()
	{
		GrandExchangeOffer[] out = new GrandExchangeOffer[8];
		for (int i = 0; i < 8; i++)
		{
			out[i] = loading || slots[i] == null ? EMPTY : slots[i];
		}
		return out;
	}

	@Override
	public void later(Runnable r)
	{
		queue.add(new Later(now.get(), r));
	}

	@Override
	public void later(Runnable r, int delayMs)
	{
		queue.add(new Later(now.get() + delayMs, r));
	}

	/** Runs what is due on the client thread. */
	void pump()
	{
		boolean ran = true;
		while (ran)
		{
			ran = false;
			for (Iterator<Later> it = queue.iterator(); it.hasNext(); )
			{
				Later l = it.next();
				if (l.due <= now.get())
				{
					it.remove();
					l.run.run();
					ran = true;
				}
			}
		}
	}

	void ticks(int n)
	{
		for (int i = 0; i < n; i++)
		{
			tick++;
			now.addAndGet(600);
			pump();
			if (plugin != null && state == GameState.LOGGED_IN)
			{
				plugin.tick();
			}
		}
	}

	/** The game shows a slot: every event comes twice. */
	void send(int slot)
	{
		Order o = slots[slot];
		show(o);
		for (int i = 0; i < 2 && plugin != null; i++)
		{
			plugin.offerChanged(slot, o == null ? EMPTY : o.copy());
		}
	}

	/** What the plugin can record of an order it is shown now: a finished order it never saw before stays unknown. */
	private void show(Order o)
	{
		if (o == null || plugin == null || seasonal)
		{
			return;
		}
		if (o.known || o.active() || state == GameState.LOGGED_IN && plugin.account() != null && plugin.tracker() != null)
		{
			o.known = true;
			o.seen = Math.max(o.seen, o.filled);
		}
	}

	void sendEmpties()
	{
		for (int i = 0; i < 8 && plugin != null; i++)
		{
			plugin.offerChanged(i, EMPTY);
		}
	}

	// ------------------------------------------------------------------ the player

	/** @param slot a free slot */
	Order place(int slot, int item, boolean buy, int total, int price)
	{
		Order o = new Order(item, buy, total, price);
		slots[slot] = o;
		orders.add(o);
		if (state == GameState.LOGGED_IN)
		{
			send(slot);
		}
		return o;
	}

	void fill(int slot, int units)
	{
		Order o = slots[slot];
		o.filled = Math.min(o.total, o.filled + units);
		boolean done = o.filled == o.total;
		if (state == GameState.LOGGED_IN)
		{
			send(slot);
		}
		if (done)
		{
			o.state = o.buy ? GrandExchangeOfferState.BOUGHT : GrandExchangeOfferState.SOLD;
			if (state == GameState.LOGGED_IN)
			{
				send(slot);
			}
		}
	}

	void cancel(int slot)
	{
		Order o = slots[slot];
		o.state = o.buy ? GrandExchangeOfferState.CANCELLED_BUY : GrandExchangeOfferState.CANCELLED_SELL;
		if (state == GameState.LOGGED_IN)
		{
			send(slot);
		}
	}

	void collect(int slot)
	{
		slots[slot] = null;
		if (state == GameState.LOGGED_IN)
		{
			send(slot);
		}
	}

	/** Logs in: every slot empty, then as it is, before and at the tick the login completes. */
	void login(String name, boolean burstFirst)
	{
		state = GameState.LOGGING_IN;
		tick++;
		sendEmpties();
		state = GameState.LOADING;
		tick++;
		if (burstFirst)
		{
			sendAll();
		}
		state = GameState.LOGGED_IN;
		tick++;
		if (plugin != null)
		{
			plugin.login(account, name);
		}
		if (!burstFirst)
		{
			sendAll();
		}
	}

	private void sendAll()
	{
		for (int i = 0; i < 8; i++)
		{
			if (slots[i] != null)
			{
				send(i);
			}
		}
	}

	/** Hops to another world: every slot empty while the game isn't logged in, then as it is. */
	void hop()
	{
		state = GameState.HOPPING;
		tick++;
		sendEmpties();
		state = GameState.LOADING;
		tick++;
		sendEmpties();
		sendAll();
		state = GameState.LOGGED_IN;
		tick++;
	}

	void logout()
	{
		state = GameState.LOGIN_SCREEN;
		if (plugin != null)
		{
			plugin.logout();
			plugin.loginScreen();
		}
	}
}
