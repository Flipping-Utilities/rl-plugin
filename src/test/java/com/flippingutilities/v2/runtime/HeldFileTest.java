package com.flippingutilities.v2.runtime;

import static org.junit.Assert.assertEquals;

import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.runtime.GameSim.Order;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import net.runelite.api.GrandExchangeOfferState;
import org.junit.Test;

/**
 * A login brings in a 1.x file that can't be read just then: another program holds it, or it is damaged. What the login shows, and what the
 * player does until the file is in, counts once.
 */
public class HeldFileTest extends RecordingFixture
{
	private static final int ITEM = 50_000, OTHER = 77;

	/** The account's 1.x history goes on under a new name, with an order open in the first slot. */
	private Order open(int filled) throws Exception
	{
		begin(76);
		login();
		logout();
		name = "Renamed Since";
		V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.startEmpty(name);
		x.place(OTHER, true, 3, 9, 3, now.addAndGet(60_000));
		x.changed(0, null, now.addAndGet(600), false);
		x.logout();
		login();
		logout();
		now.addAndGet(600_000);
		x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.login(name);
		x.shows(game.slots, now.addAndGet(600));
		Order o = new Order(ITEM, true, 10, 100);
		game.slots[0] = o;
		game.orders.add(o);
		x.changed(0, o, now.addAndGet(600), false);
		if (filled > 0)
		{
			has(o, filled);
			x.changed(0, o, now.addAndGet(600), false);
		}
		x.logout();
		now.addAndGet(600_000);
		return o;
	}

	private static void has(Order o, int filled)
	{
		o.filled = filled;
		o.spent = filled * 100L;
		o.state = filled == o.total ? GrandExchangeOfferState.BOUGHT : o.state;
	}

	private void looks() throws Exception
	{
		now.addAndGet(120_000);
		c.rt.tickNow().join();
		c.rt.checkV1Soon();
		settle();
	}

	private void startsAgain() throws Exception
	{
		c = client();
		c.rt.ready().join();
		plugIn(c);
		looks();
	}

	/**
	 * in/out: a login, a logout. m: a minute passes. free: the file can be read. collect, order, fill3: in the first slot. restart, kill: of
	 * the client. rebuild.
	 */
	private void when(String unread, int filledIn1x, int filledSince, String steps) throws Exception
	{
		String what = unread + ", " + filledIn1x + " in 1.x, " + filledSince + " since: " + steps;
		has(open(filledIn1x), filledSince);
		Path f = root.resolve(name + ".json");
		byte[] saved = Files.readAllBytes(f);
		FileChannel held = null;
		if (unread.equals("held"))
		{
			held = FileChannel.open(f, StandardOpenOption.READ, StandardOpenOption.WRITE);
			held.lock(); // (on Windows nobody else can read it then)
		}
		else
		{
			Files.write(f, Arrays.copyOf(saved, saved.length / 2));
			v1MayChange(f);
		}
		boolean in = false;
		for (String s : (steps + " free m out m").split(" "))
		{
			now.addAndGet(20_000);
			if (s.equals("in"))
			{
				login();
				in = true;
			}
			else if (s.equals("out") && in)
			{
				logout();
				in = false;
			}
			else if (s.equals("m"))
			{
				looks();
			}
			else if (s.equals("free") && held != null)
			{
				held.close();
				held = null;
			}
			else if (s.equals("free") && unread.equals("damaged"))
			{
				Files.write(f, saved);
				v1MayChange(f);
			}
			else if (s.equals("collect"))
			{
				game.collect(0);
			}
			else if (s.equals("order"))
			{
				game.place(0, ITEM, true, 10, 100);
			}
			else if (s.startsWith("fill"))
			{
				game.fill(0, Integer.parseInt(s.substring(4)));
			}
			else if (s.equals("restart"))
			{
				logout();
				in = false;
				close(c);
				startsAgain();
			}
			else if (s.equals("kill"))
			{
				crash(c);
				game.close();
				in = false;
				startsAgain();
			}
			else if (s.equals("rebuild"))
			{
				c.rt.rebuild(A, MigrationMode.RECALC, null, null).join();
				settle();
			}
			if (in)
			{
				rest();
			}
		}
		long want = game.orders.stream().filter(o -> o.item == ITEM).mapToLong(o -> o.filled).sum();
		assertUnits(what, want, ITEM);
		assertUnits(what, 3, OTHER);
		close(c);
		startsAgain();
		assertUnits(what + ", started again", want, ITEM);
		c.rt.rebuild(A, MigrationMode.RECALC, null, null).join();
		settle();
		assertUnits(what + ", rebuilt", want, ITEM);
		login();
		logout();
		assertUnits(what + ", the next login", want, ITEM);
		tearDownClients();
		clients.clear();
		setUpClients();
	}

	/** 1.x had the order open, and the login shows it as over. That is known until the file is in, whatever happens to the client. */
	@Test
	public void anOrderIsOverAtTheLogin() throws Exception
	{
		for (String unread : new String[]{"held", "damaged"})
		{
			when(unread, 4, 10, "in m");
			when(unread, 4, 10, "in kill in");
			when(unread, 0, 10, "in collect order fill3 restart in fill1");
			when(unread, 4, 10, "in collect order fill3 rebuild");
		}
	}

	/** Collected, and placed again on mobile the same way: two orders. */
	@Test
	public void theSameAgainOnMobile() throws Exception
	{
		for (String unread : new String[]{"held", "damaged"})
		{
			when(unread, 4, 10, "in collect out order fill6 in");
			when(unread, 0, 10, "in collect out order fill6 in fill2 restart in");
		}
	}

	/** It is still the order 1.x had open: one. */
	@Test
	public void anOrderThatGoesOn() throws Exception
	{
		for (String unread : new String[]{"held", "damaged"})
		{
			when(unread, 4, 6, "in m");
			when(unread, 0, 6, "in out m in fill1");
			when(unread, 4, 6, "in kill in fill4");
			when(unread, 4, 6, "in restart in fill2 rebuild");
		}
	}

	/** The account's own file is damaged, and the good one put back with the same size and time. */
	@Test
	public void theOwnFileIsPutBackAsItWas() throws Exception
	{
		for (boolean restarted : new boolean[]{false, true})
		{
			begin(76);
			login();
			logout();
			V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
			x.login(name);
			x.place(ITEM, true, 7, 100, 7, now.addAndGet(60_000));
			x.changed(0, null, now.addAndGet(600), false);
			x.logout();
			Path f = root.resolve(name + ".json");
			byte[] saved = Files.readAllBytes(f);
			FileTime then = FileTime.fromMillis(Files.getLastModifiedTime(f).toMillis());
			Files.write(f, new byte[saved.length]);
			Files.setLastModifiedTime(f, then);
			v1MayChange(f);
			looks();
			if (restarted)
			{
				close(c);
				startsAgain();
			}
			login();
			logout();
			looks();
			assertUnits("damaged", 0, ITEM);
			Files.write(f, saved);
			Files.setLastModifiedTime(f, then);
			v1MayChange(f);
			looks();
			assertUnits("whole again" + (restarted ? ", after a restart" : ""), 7, ITEM);
			tearDownClients();
			clients.clear();
			setUpClients();
		}
	}
}
