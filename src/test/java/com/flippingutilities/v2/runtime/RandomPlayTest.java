package com.flippingutilities.v2.runtime;

import com.flippingutilities.SlowTests;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.runtime.GameSim.Order;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import net.runelite.api.GameState;
import net.runelite.api.GrandExchangeOfferState;
import org.junit.Test;
import org.junit.experimental.categories.Category;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Random play in the simulated game: every unit the plugin could see is recorded, once, and never as more orders than there
 * were. {@code -Dv2.recording.seed=N} (or {@code seeds=a,b,c}, {@code steps=N}) replays; a failure names its seed and what
 * was done. {@code -Dv2.recording.from=N -Dv2.recording.count=M} plays a range and lists the seeds that failed.
 */
public class RandomPlayTest extends RecordingFixture
{
	/** Few slots, so orders follow each other in one. */
	private static final int SLOTS = 3;

	private CountDownLatch busy;
	private Random rnd;
	private StringBuilder log;
	/** Logged in. */
	private boolean in;
	private int item;
	/** Another PC's lines that sync hasn't brought yet: they come after the next login, which waits for them. */
	private final List<Late> late = new ArrayList<>();
	private final List<CompletableFuture<Void>> pulls = new ArrayList<>();

	private interface Late
	{
		void comeIn() throws Exception;
	}

	/** The buy and the sale that are placed again at once are of one item: units of a running buy are sold while it goes on. */
	private boolean oneItem;
	/** The order that was last in each slot. */
	private Order[] last;
	/**
	 * Half the seeds of a range: the account comes from a 1.x client with orders open, more goes on in 1.x (also orders with nothing
	 * filled there), the same item follows itself in a slot, and the account is rebuilt more often. Its choices are drawn apart, so
	 * the other seeds play what they always did.
	 */
	private boolean switching;
	private Random more;
	/**
	 * The offers 1.x's file has with nothing filled. One that is listed again at another price before 2.0 looks at the slots looks like
	 * the first one going on: 1.x keeps no listed price. (A login says nothing here: its client can crash before it is saved.)
	 */
	private Order[] unfilledIn1x;
	/** Orders that took the place of such a one: 2.0 may record what they got though nobody saw them run, or not. */
	private final java.util.Set<Order> maybe = new java.util.HashSet<>();
	/** Orders the lines in {@link #late} are about. */
	private final List<Order> lateOrders = new ArrayList<>();
	/**
	 * Orders of another PC that were recorded here before its lines came, because the site didn't answer in time: they can count twice
	 * (docs/v2/sync.md, "What remains").
	 */
	private final java.util.Set<Order> twice = new java.util.HashSet<>();
	/** When the oldest pull nobody answered yet was asked for, 0: none. */
	private long waitingSince;
	/** Trades the user removed in 1.x: 2.0 asks about each, and about nothing else. */
	private final java.util.Set<String> removed = new java.util.TreeSet<>();

	/**
	 * Seed 23 once recorded an order twice: its slot was empty at a login whose events still waited. Seed 3 (long play) took an
	 * order that was over for one placed before it, which had gone on and ended elsewhere; seed 27 an order that started right
	 * after the login for the last session's.
	 */
	@Test
	public void everyUnitSeenIsRecordedOnce() throws Exception
	{
		for (Object[] seed : seeds("v2.recording.seed", "v2.recording.seeds", 1, 3, 23, 31))
		{
			play((Long) seed[0], Integer.getInteger("v2.recording.steps", 60), false);
		}
	}

	/** An account that comes from 1.x and goes back to it now and then. */
	@Test
	public void everyUnitSeenIsRecordedOnceWhileSwitching() throws Exception
	{
		for (Object[] seed : seeds("v2.recording.seed", "v2.recording.seeds", 2, 4, 6))
		{
			play((Long) seed[0], Integer.getInteger("v2.recording.steps", 60), true);
		}
	}

	@Test
	@Category(SlowTests.class)
	public void everyUnitSeenIsRecordedOnceInLongPlay() throws Exception
	{
		if (Long.getLong("v2.recording.from") != null)
		{
			oneItem = Boolean.getBoolean("v2.recording.oneItem");
			range(Long.getLong("v2.recording.from"), Integer.getInteger("v2.recording.count", 100));
			return;
		}
		for (Object[] seed : seeds("v2.recording.seed", "v2.recording.seeds", 2, 3, 4, 5, 6, 7, 8, 9, 23, 27, 41, 42, 43, 527, 641, 709))
		{
			play((Long) seed[0], Integer.getInteger("v2.recording.steps", 150), false);
		}
	}

	/** The buys of an item go into the journal when it is offered, wherever they are then. */
	@Test
	@Category(SlowTests.class)
	public void everyUnitSeenIsRecordedOnceWhenAnItemIsBoughtAndSoldAtOnce() throws Exception
	{
		oneItem = true;
		for (Object[] seed : seeds("v2.recording.seed", "v2.recording.seeds", 1, 2, 3, 4, 23, 31))
		{
			play((Long) seed[0], Integer.getInteger("v2.recording.steps", 100), ((Long) seed[0]) % 2 == 0);
		}
	}

	private void range(long from, int count) throws Exception
	{
		List<String> failed = new ArrayList<>();
		for (long s = from; s < from + count; s++)
		{
			try
			{
				play(s, Integer.getInteger("v2.recording.steps", 80), s % 2 == 0);
			}
			catch (AssertionError e)
			{
				failed.add("seed " + s);
				System.out.println("RANDOM PLAY FAILED " + e.getMessage());
			}
			catch (Exception e)
			{
				failed.add("seed " + s + " " + e);
				System.out.println("RANDOM PLAY FAILED seed " + s + " " + e + " " + log);
			}
		}
		System.out.println("RANDOM PLAY " + count + " seeds from " + from + ", failed " + failed);
		System.out.println("RANDOM PLAY did " + did);
		assertEquals(new ArrayList<String>(), failed);
	}

	/** How often what was played, over all seeds: a game that skips what it is for passes too. */
	private final Map<String, Integer> did = new java.util.TreeMap<>();

	private void count()
	{
		for (String what : new String[]{"doesn't answer", "brought back", "during the wait", "upgraded from 1.x", "nothing filled in 1.x", "the same item again", "rebuild", "goes on in 1.x", "place in 1.x", "shown", ", removed", "half a line", "ends on another PC", "ends in 1.x",
			"again at once", "(claimed)", "saved again", "crash", "hop", "another client", "login at", "SOLD", "BOUGHT", "CANCELLED"})
		{
			int n = 0;
			for (int i = log.indexOf(what); i >= 0; i = log.indexOf(what, i + 1))
			{
				n++;
			}
			did.merge(what, n, Integer::sum);
		}
	}

	private void play(long seed, int steps, boolean switching) throws Exception
	{
		tearDownClients();
		clients.clear();
		v1Seen.clear();
		// a long range would fill the disk
		for (int i = 0; ; i++)
		{
			try
			{
				com.google.common.io.MoreFiles.deleteRecursively(root, com.google.common.io.RecursiveDeleteOption.ALLOW_INSECURE);
				break;
			}
			catch (IOException e)
			{
				if (i == 20)
				{
					throw e;
				}
				Thread.sleep(100); // a client that just closed is still removing what a rebuild left
			}
		}
		setUpClients();
		this.switching = switching;
		more = new Random(~seed);
		log = new StringBuilder("seed " + seed + (switching ? ", switching" : ""));
		late.clear();
		lateOrders.clear();
		pulls.clear();
		waitingSince = 0;
		unfilledIn1x = new Order[SLOTS];
		if (switching)
		{
			beginIn1x();
		}
		else
		{
			beginUpgraded();
		}
		rnd = new Random(seed);
		item = 1000;
		last = new Order[SLOTS];
		unfilledIn1x = new Order[SLOTS];
		maybe.clear();
		twice.clear();
		removed.clear();
		in = false;
		busy = null;
		oldFile = null;
		claimed = false;
		ofOldFile = null;
		claims = new Random(seed * 31);
		if (seed % 4 == 2 || seed % 4 == 1)
		{
			oldFile();
		}
		if (!switching && rnd.nextBoolean())
		{
			// one order open all the time: the GE is never empty at a login
			login();
			game.place(7, 9999, true, 1_000_000, 5);
			game.fill(7, 10);
			rest();
			logout();
		}
		for (int step = 0; step < steps; step++)
		{
			if (in && waitingSince > 0 && more.nextInt(6) == 0)
			{
				now.addAndGet(Math.max(0, waitingSince + more.nextInt((int) V2Runtime.OTHER_PCS_MS) - now.get()));
				log.append("\n").append(step).append(" in  (during the wait for the other PCs) ");
				closeSomehow(more.nextBoolean() ? 1 : 3);
				continue;
			}
			now.addAndGet(1 + rnd.nextInt(120_000));
			log.append("\n").append(step).append(in ? " in  " : " out ");
			if (in && waitingSince > 0 && busy == null && now.get() - waitingSince >= V2Runtime.OTHER_PCS_MS)
			{
				if (more.nextInt(4) == 0)
				{
					log.append("(the site doesn't answer) ");
					noAnswer();
				}
				else
				{
					pulled();
				}
			}
			step(rnd.nextInt(SLOTS), rnd.nextInt(100));
			if (busy != null && rnd.nextInt(4) == 0)
			{
				free();
			}
			if (oldFile != null && claims.nextInt(12) == 0)
			{
				claim();
			}
		}
		pause();
		if (!in)
		{
			// what a crashed client still buffered is journaled when the account is played again
			login();
		}
		pulled();
		rest();
		logout();
		for (int i = 0; i < 3; i++)
		{
			// what a closed client left, and a 1.x save that waits for it, ask for the other PCs' lines first
			writer().rt.checkV1Soon();
			settle();
			pulled();
			rest();
		}
		count();
		check();
	}

	/** An account upgraded once, copied for every seed: the upgrade took half the time. */
	private Path upgraded;
	private String upgradedName;

	private void beginUpgraded() throws Exception
	{
		if (upgraded == null)
		{
			begin(100);
			close(c);
			upgradedName = name;
			upgraded = Files.createTempDirectory("random-play-");
			copy(root, upgraded);
			clients.clear();
		}
		copy(upgraded, root);
		name = upgradedName;
		v1MayChange(root.resolve(name + ".json"));
		game = new GameSim(A, now);
		c = started();
		c.rt.ready().join();
		plugIn(c);
	}

	/** The account was played in 1.x until now, and its orders are open; some end before 2.0's first login, which upgrades it. */
	private void beginIn1x() throws Exception
	{
		name = seed(100, 0, A);
		game = new GameSim(A, now);
		V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.login(name);
		for (int i = 0; i < SLOTS; i++)
		{
			int total = 2 + more.nextInt(20);
			Order o = game.place(i, 500 + i, more.nextBoolean(), total, 6 + more.nextInt(90));
			in1xNow(x, i);
			int filled = more.nextInt(3) == 0 ? 0 : 1 + more.nextInt(total);
			if (filled > 0)
			{
				game.fill(i, filled);
				in1xNow(x, i);
			}
			log.append(", ").append(i).append(' ').append(o);
		}
		closed(x);
		now.addAndGet(600_000);
		for (int i = 0; i < SLOTS; i++)
		{
			if (game.slots[i].active() && more.nextBoolean())
			{
				if (more.nextBoolean())
				{
					game.fill(i, 1 + more.nextInt(game.slots[i].total));
				}
				else
				{
					game.cancel(i);
				}
				log.append(", then ").append(i).append(' ').append(game.slots[i]);
			}
		}
		c = started();
		plugIn(c);
		game.login(name, more.nextBoolean(), more.nextBoolean());
		log.append(", upgraded from 1.x");
		awaitUpgraded(c, name);
		pulled();
		rest();
		logout();
	}

	/** The 1.x client logs out, and its file says which orders it saw open. */
	private void closed(V1ClientSim x)
	{
		for (int i = 0; i < SLOTS; i++)
		{
			Order o = game.slots[i];
			unfilledIn1x[i] = null;
			if (o != null && o.active() && x.sawOpen(i, o.placedAt))
			{
				o.known = true;
				unfilledIn1x[i] = o.filled == 0 ? o : null;
			}
		}
		x.logout();
	}

	/**
	 * The item that was last in the slot, on the same side: 1.x takes the unfinished one before it out of its history then. Another
	 * quantity, unless what is recorded of the first says that it ended: else nobody could tell the two apart. Null: another item.
	 */
	private Order sameItem(int slot) throws Exception
	{
		Order o = last[slot];
		if (!switching || o == null || busy != null || more.nextInt(3) > 0)
		{
			return null;
		}
		boolean ended = o.seen > 0 && trades(writer(), o.item).stream().noneMatch(t -> t.getState() == TradeState.ACTIVE);
		log.append("(the same item again) ");
		return new Order(o.item, o.buy, ended && more.nextBoolean() ? o.total : 31 + more.nextInt(1_000_000), o.price);
	}

	/** Sync is on in this client: a login waits for the other PCs' lines, when there are any on their way. */
	@Override
	void plugIn(Client on)
	{
		super.plugIn(on);
		on.rt.setOtherPcs(new V2Runtime.OtherPcs()
		{
			@Override
			public CompletableFuture<?> pull()
			{
				CompletableFuture<Void> f = new CompletableFuture<>();
				pulls.add(f);
				waitingSince = waitingSince == 0 ? now.get() : waitingSince;
				return f;
			}

			@Override
			public void push()
			{
			}
		});
	}

	/** A client of a player who syncs, as V2Integration starts it: what an earlier session left waits for this one's pull. */
	private Client started()
	{
		return clientWith(V2Runtime::expectOtherPcs);
	}

	/** The wait is over without the other PC's lines: they come with a later pull. */
	private void noAnswer()
	{
		twice.addAll(lateOrders);
		for (CompletableFuture<Void> f : pulls)
		{
			f.complete(null);
		}
		pulls.clear();
		waitingSince = 0;
	}

	private void pulled() throws Exception
	{
		lateOrders.clear();
		for (Late l : late)
		{
			l.comeIn();
		}
		late.clear();
		for (CompletableFuture<Void> f : pulls)
		{
			f.complete(null);
		}
		pulls.clear();
		waitingSince = 0;
	}

	private static void copy(Path from, Path to) throws IOException
	{
		List<Path> files;
		try (Stream<Path> s = Files.walk(from))
		{
			files = s.collect(Collectors.toList());
		}
		for (Path f : files)
		{
			Path t = to.resolve(from.relativize(f).toString());
			if (Files.isDirectory(f))
			{
				Files.createDirectories(t);
			}
			else if (!f.getFileName().toString().endsWith(".lock"))
			{
				Files.copy(f, t, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
			}
		}
	}

	private void step(int slot, int what) throws Exception
	{
		for (int i = 0; i < SLOTS; i++)
		{
			last[i] = game.slots[i] == null ? last[i] : game.slots[i];
		}
		Order o = game.slots[slot];
		if (switching && !in && more.nextInt(5) == 0)
		{
			in1x(slot, o);
		}
		else if (switching && !in && more.nextInt(40) == 0)
		{
			deletedAndBroughtBack();
		}
		else if (switching && removed.isEmpty() && more.nextInt(25) == 0)
		{
			rebuild();
		}
		else if (what < 45)
		{
			trade(slot, o);
		}
		else if (what < 49 && !in && o != null && o.active() && (!o.buy || o.price > 7))
		{
			log.append("cancelled and listed again at another price ").append(slot);
			game.slots[slot] = null;
			// what an order from a 1.x client paid shows this isn't it (1.x doesn't keep the listed price): fills are up to 2 gp
			// better than listed, so 5 gp away can't be the same one. A buy at a few gp can't go 5 gp down: nobody could tell
			Order again = game.place(slot, o.item, o.buy, o.total, o.buy ? o.price - 5 : o.price + 5);
			if (unfilledIn1x[slot] == o)
			{
				unfilledIn1x[slot] = again;
				maybe.add(again);
			}
			fill(slot, rnd.nextInt(o.total));
		}
		else if (what < 53 && !in)
		{
			in1x(slot, o);
		}
		else if (what < 62 && !in)
		{
			endsElsewhere(slot, o);
		}
		else if (what < 53 && o != null && o.active())
		{
			boolean late = rnd.nextInt(3) == 0 && o.filled < o.total - 1;
			log.append("cancel ").append(slot).append(late ? ", its last fill shows after" : "");
			game.cancel(slot);
			if (late)
			{
				o.filled++;
				o.spent += o.price;
				game.send(slot);
			}
		}
		else if (what < 59 && in)
		{
			log.append("hop");
			game.hop();
		}
		else if (what < 62 && in)
		{
			log.append("an area loads");
			game.state = GameState.LOADING;
			game.ticks(1 + rnd.nextInt(6));
			game.state = GameState.LOGGED_IN;
		}
		else if (what < 80)
		{
			if (in)
			{
				log.append("logout");
				if (rnd.nextInt(3) > 0)
				{
					pause();
				}
				game.logout();
				in = false;
			}
			else
			{
				loginSomehow();
			}
		}
		else if (what < 88)
		{
			closeSomehow();
		}
		else if (what < 93 && !in)
		{
			log.append("another client");
			pause();
			if (live().size() < 2)
			{
				started();
			}
			c = live().get(0) == c ? live().get(1) : live().get(0);
			plugIn(c);
		}
		else if (what < 98)
		{
			log.append("rest");
			pause();
		}
		else if (removed.isEmpty())
		{
			rebuild();
		}
	}

	/** The account is deleted on the Data page, and brought back, sometimes after a restart or by another client. */
	private void deletedAndBroughtBack() throws Exception
	{
		boolean fileToo = more.nextBoolean();
		log.append("deleted ").append(fileToo ? "with its 1.x file " : "");
		pause();
		String key = writer().rt.deleteAccount(A, fileToo).join();
		settle();
		assertEquals(log.toString(), java.util.Collections.emptySet(), writer().rt.upgradedAccounts());
		if (more.nextBoolean())
		{
			log.append("then ");
			closeSomehow(more.nextInt(4));
			c.rt.ready().join();
			settle();
		}
		writer().rt.bringBack(key).join();
		settle();
		log.append(" and brought back");
	}

	/** Half the seeds: a 1.x file under a name nobody logs in with any more. Its choices are drawn apart, too. */
	private String oldFile;
	private Random claims;
	private boolean claimed;
	/** What the account has from it, by trade, once it had it. */
	private Map<String, Long> ofOldFile;
	private byte[] oldBytes;
	private com.flippingutilities.v2.storage.v1.V1BackupFile.Content inOldFile;

	private void oldFile() throws Exception
	{
		String old = seed(6, 25, A);
		Path f = root.resolve(old + ".json");
		com.google.gson.JsonObject o = new com.google.gson.JsonParser()
			.parse(new String(Files.readAllBytes(f), java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject();
		o.remove("accountId");
		oldBytes = o.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
		Files.write(f, oldBytes);
		v1MayChange(f);
		oldFile = old + ".json";
		inOldFile = new com.flippingutilities.v2.storage.v1.V1BackupFile.Content(
			new com.flippingutilities.v2.storage.v1.V1Source(oldFile, net.runelite.client.util.Filepath.Unchecked.getRooted(f)));
	}

	private static java.util.Set<String> running(V2Runtime rt)
	{
		java.util.Set<String> out = new java.util.HashSet<>();
		rt.read(() ->
		{
			rt.profile().account(A).loadAll(e ->
			{
				if (e.getRecord() instanceof TradeRecord)
				{
					TradeRecord t = (TradeRecord) e.getRecord();
					if (t.getState() == TradeState.ACTIVE)
					{
						out.add(t.getId());
					}
					else
					{
						out.remove(t.getId());
					}
				}
			});
			return null;
		}).join();
		return out;
	}

	/** The account gets the history under the old name: what was played stays. */
	private void claim() throws Exception
	{
		if (!removed.isEmpty() || in && live().size() > 1)
		{
			return;
		}
		pause();
		V2Runtime rt = writer().rt;
		if (claimed)
		{
			// a 1.x client that had it open all the time saves its copy: nobody else is offered it, and nothing counts twice
			log.append(" (the old file is saved again)");
			Path f = root.resolve(oldFile);
			if (!oldFile.equals(rt.read(() -> rt.accountRuntime(A).v1.fileName()).join()))
			{
				Files.write(f, oldBytes);
				Files.setLastModifiedTime(f, java.nio.file.attribute.FileTime.fromMillis(now.get()));
				v1MayChange(f);
			}
			now.addAndGet(60_000);
			rt.tickNow().join();
			settle();
			assertEquals(log.toString(), 0, rt.claimable().size());
			return;
		}
		rt.folderOpWaitMs = live().size() > 1 ? V2Runtime.FOLDER_OP_WAIT_MS : 0;
		log.append(" (claimed)");
		rt.tickNow().join();
		await("offered", () -> rt.claimable().stream().anyMatch(x -> x.getFile().equals(oldFile) && x.getOrders() != null));
		Map<String, Long> had = filled(rt, A);
		java.util.Set<String> running = running(rt);
		rt.claim(oldFile, A).join();
		settle();
		Map<String, Long> now = filled(rt, A);
		Map<String, Long> kept = new java.util.TreeMap<>(now);
		kept.keySet().retainAll(had.keySet());
		// up to an hour of a running order's units are kept back before they are journaled: a claim does that at once
		// (also of one that came after an ended one under its id: they are one here, seed 600070)
		java.util.Set<String> after = running(rt);
		kept.replaceAll((id, units) -> (running.contains(id) || after.stream().anyMatch(r -> r.startsWith(id + "."))) && units > had.get(id) ? had.get(id) : units);
		assertEquals("claimed, had, " + log, new java.util.TreeMap<>(had), kept);
		now.keySet().removeIf(id -> !inOldFile.has(id));
		assertTrue("claimed, " + now.size() + " trades, " + log, now.size() > 15);
		ofOldFile = now;
		claimed = true;
	}

	/** The account has a 1.x file of its own, and the claimed one stands in as a copy: what its own lacks isn't asked about. */
	private boolean standsIn()
	{
		return com.flippingutilities.v2.storage.v1.V1Archive.standsIn(net.runelite.client.util.Filepath.Unchecked.getRooted(root), A);
	}

	private void rebuild() throws Exception
	{
		// the review's Apply: the 1.x file as it is now, and what 2.0 recorded since the upgrade (it waits for the answers
		// about what was removed in 1.x)
		log.append("rebuild");
		pause();
		// it waits for the other clients to let go of the folder
		writer().rt.folderOpWaitMs = live().size() > 1 ? V2Runtime.FOLDER_OP_WAIT_MS : 0;
		assertTrue(writer().rt.rebuild(A, com.flippingutilities.v2.migration.MigrationMode.RECALC, null, null).join());
		settle();
	}

	private void trade(int slot, Order o) throws Exception
	{
		Order same = o == null && in ? sameItem(slot) : null;
		if (same != null)
		{
			Order placed = game.place(slot, same.item, same.buy, same.total, same.price);
			placed.known = true;
			log.append("place ").append(slot).append(" ").append(placed);
		}
		else if (o == null)
		{
			// three offers are placed over and over; only while watched, or nobody can tell them apart
			boolean again = in && rnd.nextInt(10) < 6;
			int kind = rnd.nextInt(3);
			Order placed = again ? game.place(slot, oneItem ? 2000 : 2000 + kind, kind != 1, 10, 50)
				: game.place(slot, item++, rnd.nextBoolean(), 1 + rnd.nextInt(30), 1 + rnd.nextInt(90));
			placed.known |= in;
			log.append("place ").append(slot).append(" ").append(placed);
		}
		else if (o.active())
		{
			fill(slot, 1 + rnd.nextInt(o.total));
			log.append("fill ").append(slot).append(" ").append(o);
		}
		else
		{
			log.append("collect ").append(slot).append(" ").append(o);
			game.collect(slot);
		}
	}

	private void fill(int slot, int units)
	{
		Order o = game.slots[slot];
		int better = rnd.nextInt(3);
		game.fill(slot, units, o.buy ? Math.max(1, o.price - better) : o.price + better);
	}

	private void loginSomehow() throws Exception
	{
		if (busy == null && rnd.nextInt(5) == 0)
		{
			log.append("(the ledger thread is busy) ");
			busy = busy(c);
		}
		boolean first = rnd.nextBoolean();
		boolean late = rnd.nextBoolean();
		log.append("login at ").append(now.get());
		game.login(name, first, late);
		in = true;
		if (rnd.nextInt(3) > 0)
		{
			pause();
			return;
		}
		if (rnd.nextBoolean())
		{
			free();
			c.rt.read(() -> null).join();
			game.ticks(rnd.nextInt(3));
		}
		for (int i = 0; i < SLOTS; i++)
		{
			if (game.slots[i] != null && !game.slots[i].active() && rnd.nextBoolean())
			{
				log.append(", collect ").append(i).append(" at once");
				game.collect(i);
			}
			else if (game.slots[i] == null && last[i] != null && rnd.nextBoolean())
			{
				// the same offer as was in the slot before, seen from its start: the GE isn't read yet
				Order o = last[i];
				game.ticks(1); // nobody is that fast: the login's own tick shows what was there
				game.place(i, o.item, o.buy, o.total, o.price).known = true;
				if (rnd.nextBoolean())
				{
					fill(i, 1 + rnd.nextInt(o.total));
				}
				log.append(", again at once ").append(i).append(' ').append(game.slots[i]);
			}
		}
	}

	/** The client closes, with or without a logout, or crashes; the player logs in again later. */
	private void closeSomehow() throws Exception
	{
		closeSomehow(rnd.nextInt(4));
	}

	private void closeSomehow(int how) throws Exception
	{
		log.append(new String[]{"restart", "closed while logged in", "crash", "crash at once"}[how]);
		if (how == 3)
		{
			free();
			c.rt.read(() -> null).join(); // what was seen reached the runtime
		}
		else if (how != 1)
		{
			pause();
		}
		if (in && how == 0)
		{
			game.logout();
		}
		free();
		game.close();
		in = false;
		if (how >= 2)
		{
			crash(c);
			if (rnd.nextInt(3) == 0)
			{
				log.append(", half a line written");
				tear();
			}
		}
		else
		{
			close(c);
		}
		c = started();
		plugIn(c);
	}

	/** The crash cut the last write into the account's inbox short. */
	private void tear() throws IOException
	{
		Path dir = root.resolve("accounts").resolve(A);
		if (!Files.isDirectory(dir))
		{
			return;
		}
		try (Stream<Path> s = Files.list(dir))
		{
			Path inbox = s.filter(f -> f.getFileName().toString().matches("inbox-\\d+\\.jsonl")).max(java.util.Comparator.comparing(Path::toString))
				.orElse(null);
			if (inbox != null)
			{
				Files.write(inbox, "{\"r\":[{\"k\":\"t\",\"id\":\"ha".getBytes(java.nio.charset.StandardCharsets.UTF_8),
					java.nio.file.StandardOpenOption.APPEND);
			}
		}
	}

	/** A 1.x client opens and logs in: it records what it is shown. */
	private V1ClientSim open1x(V1ClientSim.Flavour flavour)
	{
		V1ClientSim x = new V1ClientSim("1.x", flavour, root, GSON);
		x.login(name);
		for (int i : x.shows(game.slots, now.addAndGet(600)))
		{
			Order o = game.slots[i];
			o.seen = o.filled;
			o.known = true;
			log.append(" shown ").append(i).append(' ').append(o);
		}
		return x;
	}

	/** An order in a slot changes in front of the 1.x client. */
	private void in1xNow(V1ClientSim x, int slot)
	{
		Order o = game.slots[slot];
		if (x.changed(slot, o, now.addAndGet(600), false))
		{
			o.seen = o.filled;
			o.known = true;
		}
	}

	/**
	 * Nobody saw the same offer placed again in a slot (at another price, or elsewhere): when 1.x is the first to show it, nobody
	 * can tell the two apart (1.x keeps no listed price, and no start when it wasn't there).
	 */
	private boolean unclear()
	{
		for (Order o : game.slots)
		{
			if (o != null && !o.known && game.orders.stream().anyMatch(p -> p != o && p.item == o.item && p.buy == o.buy && p.total == o.total))
			{
				return true;
			}
		}
		return false;
	}

	/** The user removes a finished offer from the history in 1.x. */
	private void remove(V1ClientSim x) throws Exception
	{
		Map<String, String> ids = writer().rt.read(() -> writer().rt.accountRuntime(A).v1.orderIds()).join();
		Map<String, String> there = new LinkedHashMap<>();
		x.finished().forEach(id -> there.put(id, ids.getOrDefault(id, id)));
		java.util.Set<String> known = recordedIds(writer());
		there.values().removeIf(id -> !known.contains(id));
		if (!there.isEmpty())
		{
			String uuid = new ArrayList<>(there.keySet()).get(rnd.nextInt(there.size()));
			x.delete(uuid);
			if (!claimed || !standsIn())
			{
				removed.add(there.get(uuid));
			}
			log.append(", removed ").append(there.get(uuid));
		}
	}

	private java.util.Set<String> recordedIds(Client w)
	{
		return filled(w.rt, A).keySet();
	}

	/** A 1.x client of the profile (the Plugin Hub release, or a beta's Classic mode): it places an order, or one goes on in it. */
	private void in1x(int slot, Order o) throws Exception
	{
		pause();
		pulled();
		// (a range plays what players have: Classic mode was only in betas of 2.0 that were never released)
		V1ClientSim.Flavour flavour = V1ClientSim.Flavour.values()[rnd.nextInt(2)];
		flavour = Long.getLong("v2.recording.from") != null ? V1ClientSim.Flavour.RELEASED : flavour;
		// Classic mode of an earlier beta takes an order it finds for the last one its file has in that slot, when that can be:
		// the file then has one order, and nobody can tell. The release gives each snapshot an id of its own
		if (unclear())
		{
			return;
		}
		Order same = o == null ? sameItem(slot) : null;
		flavour = switching ? V1ClientSim.Flavour.RELEASED : flavour;
		log.append(o == null ? flavour : V1ClientSim.Flavour.RELEASED).append(": ");
		V1ClientSim x = open1x(o == null ? flavour : V1ClientSim.Flavour.RELEASED);
		if (o == null)
		{
			int total = 2 + rnd.nextInt(20);
			Order g = same != null ? game.place(slot, same.item, same.buy, same.total, same.price)
				: game.place(slot, item++, rnd.nextBoolean(), total, 6 + rnd.nextInt(90));
			log.append("place in 1.x ").append(slot).append(' ');
			in1xNow(x, slot);
			if (switching && more.nextInt(3) == 0)
			{
				log.append("(nothing filled in 1.x) ");
			}
			else
			{
				fill(slot, 1 + rnd.nextInt(Math.max(1, Math.min(g.total, total) - 1)));
				in1xNow(x, slot);
			}
			log.append(g);
		}
		else if (o.active() && o.total - o.filled > 1)
		{
			fill(slot, 1 + rnd.nextInt(o.total - o.filled));
			in1xNow(x, slot);
			log.append(" goes on in 1.x ").append(slot).append(" ").append(o);
		}
		else if (rnd.nextInt(4) == 0)
		{
			remove(x);
		}
		closed(x);
		writer().rt.checkV1Soon();
		settle();
	}

	/**
	 * The player goes on with the account on another PC (whose journal lines sync brings here) or in a 1.x client of this
	 * profile: an order known here ends there, and usually the same offer is placed again in its slot. Whether the other side
	 * recorded the second one is random; it recorded how the first one ended, or a newer order in its slot.
	 */
	private void endsElsewhere(int slot, Order o) throws Exception
	{
		if (o == null || !o.active() || !o.known || o.filled == 0)
		{
			return;
		}
		pause();
		pulled(); // that PC has all of this
		TradeRecord t = null;
		for (TradeRecord x : trades(writer(), o.item))
		{
			t = x.getState() == TradeState.ACTIVE && x.getSlot() != null && x.getSlot() == slot ? x : t;
		}
		if (t == null || t.getCreatedAt() < o.placedAt)
		{
			// 2.0 hasn't recorded any of it: nothing to go on with there. An older one open in the slot (it ended on mobile, and a
			// crash lost the start of this one): the other PC would go on with that, and nobody could tell
			return;
		}
		if (unclear())
		{
			return;
		}
		// the release: Classic mode of an earlier beta gives the second order the first one's id, so its file has only one
		V1ClientSim x = rnd.nextBoolean() ? open1x(V1ClientSim.Flavour.RELEASED) : null;
		log.append("ends ").append(x == null ? "on another PC " : "in 1.x ").append(slot).append(' ').append(o);
		int next = rnd.nextInt(6);
		// nobody recorded how it ended, only what came next (a 1.x client that is open sees it)
		boolean unseen = next > 1 && rnd.nextInt(4) == 0 && x == null;
		int more = rnd.nextInt(o.total - o.filled + 1);
		o.filled += more;
		o.spent += (long) more * o.price;
		boolean full = o.filled == o.total;
		o.state = GrandExchangeOfferState.valueOf(full ? o.buy ? "BOUGHT" : "SOLD" : o.buy ? "CANCELLED_BUY" : "CANCELLED_SELL");
		now.addAndGet(60_000);
		if (!unseen)
		{
			o.seen = o.filled;
			if (x == null)
			{
				TradeRecord ended = t.toBuilder().filledQty(o.filled).spent(o.spent)
					.state(full ? TradeState.COMPLETE : TradeState.CANCELLED).updatedAt(now.get()).build();
				long units = o.filled - t.getFilledQty();
				long spent = o.spent - t.getSpent();
				comeIn(() -> synced(ended, units, spent), o);
				if (!late.isEmpty())
				{
					log.append(" (its lines come after the next login)");
				}
			}
			else
			{
				in1xNow(x, slot);
			}
		}
		log.append(" -> ").append(o).append(unseen ? " (unseen)" : "");
		if (next > 0)
		{
			game.slots[slot] = null; // else it waits to be collected
			if (x != null)
			{
				x.changed(slot, null, now.addAndGet(600), false);
			}
		}
		if (next > 1)
		{
			again(slot, o, x, unseen);
		}
		if (x != null)
		{
			closed(x);
			writer().rt.checkV1Soon();
		}
		settle();
	}

	/** The same offer in the same slot, placed there. */
	private void again(int slot, Order o, V1ClientSim x, boolean recorded) throws Exception
	{
		now.addAndGet(60_000);
		Order second = new Order(o.item, o.buy, o.total, o.price);
		int filled = recorded ? 1 + rnd.nextInt(o.total) : rnd.nextInt(o.total + 1);
		second.filled = filled;
		second.spent = (long) filled * o.price;
		if (filled == o.total)
		{
			second.state = o.buy ? GrandExchangeOfferState.BOUGHT : GrandExchangeOfferState.SOLD;
		}
		recorded |= rnd.nextBoolean();
		log.append(", again ").append(second).append(recorded ? " (recorded)" : "");
		game.slots[slot] = second;
		game.orders.add(second);
		if (unfilledIn1x[slot] == o)
		{
			unfilledIn1x[slot] = second; // the one 1.x's file has unfilled looks like this one, and like the one after it (seed 400471)
			maybe.add(second);
		}
		if (!recorded || filled == 0)
		{
			return;
		}
		second.seen = filled;
		second.known = true;
		if (x == null)
		{
			TradeRecord placed = TradeRecord.builder().id("pc" + game.orders.size()).account(A).itemId(o.item).buy(o.buy).slot(slot)
				.offerPrice((long) o.price).totalQty(o.total).filledQty(filled).spent(second.spent)
				.state(filled == o.total ? TradeState.COMPLETE : TradeState.ACTIVE).createdAt(now.get() - 1000)
				.updatedAt(now.get()).source("plugin").build();
			comeIn(() -> synced(placed, filled, placed.getSpent()), second); // (the order can have gone on when they come)
			return;
		}
		second.filled = 0;
		second.spent = 0;
		second.state = o.buy ? GrandExchangeOfferState.BUYING : GrandExchangeOfferState.SELLING;
		in1xNow(x, slot);
		second.filled = filled;
		second.spent = (long) filled * o.price;
		second.state = filled < o.total ? second.state : o.buy ? GrandExchangeOfferState.BOUGHT : GrandExchangeOfferState.SOLD;
		in1xNow(x, slot);
	}

	/** Lines another PC journaled, as sync brings them. */
	private void synced(TradeRecord t, long units, long spent) throws Exception
	{
		List<LedgerRecord> lines = new ArrayList<>();
		lines.add(t);
		if (units > 0)
		{
			int[] seq = {0};
			writer().rt.read(() ->
			{
				writer().rt.profile().account(A).loadItem(t.getItemId(), e ->
				{
					if (e.getRecord() instanceof FillRecord && ((FillRecord) e.getRecord()).getTradeId().equals(t.getId()))
					{
						seq[0] = Math.max(seq[0], ((FillRecord) e.getRecord()).getSeq() + 1);
					}
				});
				return null;
			}).join();
			lines.add(FillRecord.builder().tradeId(t.getId()).seq(seq[0]).account(A).itemId(t.getItemId()).buy(t.isBuy()).qty(units)
				.spent(spent).atMin(t.getUpdatedAt()).atMax(t.getUpdatedAt()).quality(Quality.LIVE).build());
		}
		writer().rt.engine().append(A, lines).join();
	}

	private void free()
	{
		if (busy != null)
		{
			busy.countDown();
			busy = null;
		}
	}

	private void pause() throws Exception
	{
		free();
		if (in || late.isEmpty())
		{
			pulled();
		}
		rest();
	}

	/** Lines another PC journaled: here now, or only after the next login. */
	private void comeIn(Late l, Order of) throws Exception
	{
		if (late.isEmpty() && rnd.nextBoolean())
		{
			l.comeIn();
			return;
		}
		late.add(l);
		lateOrders.add(of);
	}

	private void check() throws Exception
	{
		Client w = writer();
		assertEquals("asked about, " + log, removed, w.rt.pendingDeletions(A).join().getTrades().stream().map(TradeRecord::getId)
			.collect(Collectors.toCollection(java.util.TreeSet::new)));
		if (ofOldFile != null)
		{
			Map<String, Long> now = filled(w.rt, A);
			now.keySet().retainAll(ofOldFile.keySet());
			assertEquals((claimed ? "claimed, " : "not claimed, ") + log, claimed ? ofOldFile : new java.util.HashMap<>(), now);
		}
		Map<Integer, Long> got = recorded(w);
		Map<Integer, List<Order>> byItem = new LinkedHashMap<>();
		game.orders.forEach(o -> byItem.computeIfAbsent(o.item, k -> new ArrayList<>()).add(o));
		for (Map.Entry<Integer, List<Order>> e : byItem.entrySet())
		{
			long seen = e.getValue().stream().mapToLong(o -> o.seen).sum();
			long units = got.getOrDefault(e.getKey(), 0L);
			int trades = trades(w, e.getKey()).size();
			// exactly what such an order got, or nothing of it: each of them by itself (seed 600292)
			java.util.Set<Long> perhaps = new java.util.HashSet<>(java.util.Collections.singleton(seen));
			e.getValue().stream().filter(o -> maybe.contains(o) && o.seen == 0)
				.forEach(o -> new ArrayList<>(perhaps).forEach(sum -> perhaps.add(sum + o.filled)));
			seen = perhaps.contains(units) ? units : seen;
			// what was recorded here before the other PC's lines came, on top of those, and no more
			long again = e.getValue().stream().filter(twice::contains).mapToLong(o -> o.filled).sum();
			int more = (int) e.getValue().stream().filter(twice::contains).count();
			trades -= Math.min(more, Math.max(0, trades - e.getValue().size()));
			seen = units > seen && units <= seen + again ? units : seen;
			if (seen != units || trades > e.getValue().size())
			{
				log.append("\njournal:").append(lines(w, e.getKey()));
			}
			assertEquals(e.getValue() + ", " + log, seen, units);
			assertTrue(e.getValue() + ", " + trades + " trades, " + log, trades <= e.getValue().size());
		}
		assertFalse(game.orders.isEmpty());
	}
}
