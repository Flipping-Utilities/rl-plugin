package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.SameOrder;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.runtime.GameSim.Order;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * The player changes PC, and the other PC's lines come here by sync just after the login: what the GE shows waits for them
 * ({@link V2Runtime.OtherPcs}), or an order placed there would count twice. {@code MultiPcSyncTest} has the same with two PCs
 * and a site.
 */
public class OtherPcsTest extends RecordingFixture
{
	private static final int ITEM = 100;

	private final List<CompletableFuture<Void>> pulls = new ArrayList<>();
	private int pushes;
	/** Sync is on and the site answers. */
	private boolean online = true;

	private void sync(Client on)
	{
		on.rt.addListener(x ->
		{
			// as V2Integration
			if (game.plugin != null && c == on)
			{
				game.plugin.runtimeChanged();
			}
		});
		on.rt.setOtherPcs(new V2Runtime.OtherPcs()
		{
			@Override
			public CompletableFuture<?> pull()
			{
				if (!online)
				{
					return null;
				}
				CompletableFuture<Void> f = new CompletableFuture<>();
				pulls.add(f);
				return f;
			}

			@Override
			public void push()
			{
				pushes++;
			}
		});
	}

	private void start(long seed) throws Exception
	{
		begin(seed);
		sync(c);
		login();
		answer();
		logout();
		now.addAndGet(600_000);
	}

	/** The last pull asked for is over. */
	private void answer() throws Exception
	{
		pulls.get(pulls.size() - 1).complete(null);
		rest();
	}

	private void runs(int slot, int filled)
	{
		game.slots[slot] = new Order(ITEM, true, 1000, 50);
		game.slots[slot].filled = filled;
		game.slots[slot].spent = filled * 50;
	}

	/** The other PC placed the order and saw 300 of it. */
	private void linesComeIn(String id, int slot, int filled) throws Exception
	{
		linesComeIn(c, id, slot, filled);
	}

	private void linesComeIn(Client to, String id, int slot, int filled) throws Exception
	{
		long at = now.get() - 60_000;
		to.rt.engine().append(A, Arrays.asList(
			TradeRecord.builder().id(id).account(A).itemId(ITEM).buy(true).slot(slot).offerPrice(50L).totalQty(1000).filledQty(filled)
				.spent(filled * 50).state(TradeState.ACTIVE).createdAt(at - 1000).updatedAt(at).source("plugin").build(),
			FillRecord.builder().tradeId(id).seq(0).account(A).itemId(ITEM).buy(true).qty(filled).spent(filled * 50).atMin(at)
				.atMax(at).quality(Quality.LIVE).build())).join();
	}

	/** The order went on there, or to its end. */
	private void linesGoOn(Client to, String id, long had, long filled) throws Exception
	{
		long at = now.get() - 60_000;
		TradeRecord t = trades(to, ITEM).get(0);
		assertEquals(id, t.getId());
		to.rt.engine().append(A, Arrays.asList(
			t.toBuilder().filledQty(filled).spent(filled * 50).state(filled == t.getTotalQty() ? TradeState.COMPLETE : TradeState.ACTIVE)
				.updatedAt(at).build(),
			FillRecord.builder().tradeId(id).seq(1).account(A).itemId(ITEM).buy(true).qty(filled - had).spent((filled - had) * 50).atMin(at)
				.atMax(at).quality(Quality.LIVE).build())).join();
	}

	@Test
	public void anOrderPlacedThereCountsOnce() throws Exception
	{
		start(70);
		runs(0, 300);
		login();
		assertUnits("waits", 0, ITEM);
		assertEquals("the slots show it at once", 300, game.plugin.tracker().slot(0).getFilledQty());
		game.fill(0, 100);
		linesComeIn("pc-b-1", 0, 300);
		answer();
		assertEquals("the slot has the trade's id", "pc-b-1", game.plugin.tracker().slot(0).getId());
		game.fill(0, 600);
		game.collect(0);
		rest();
		logout();
		assertUnits("one order", 1000, ITEM);
		assertEquals(1, trades(c, ITEM).size());
	}

	/**
	 * A second client here closes while its login still waits for the other PC. The first client records what it left, and has asked for
	 * the other PC's lines long ago: it asks again first (seed 3101).
	 */
	@Test
	public void whatAClosedClientLeftWaitsForTheOtherPcToo() throws Exception
	{
		start(69);
		runs(0, 300);
		Client second = client();
		sync(second);
		plugIn(second);
		login();
		game.close();
		close(second);
		int asked = pulls.size();
		c.rt.foldOthersNowForTest().join();
		c.rt.read(() -> null).join();
		assertUnits("waits", 0, ITEM);
		assertEquals("asked again", asked + 1, pulls.size());
		linesComeIn("pc-b-1", 0, 300);
		answer();
		assertUnits("one order", 300, ITEM);
		assertEquals(1, trades(c, ITEM).size());
		// without an answer they are recorded all the same
		online = false;
		runs(1, 20);
		Client third = client();
		plugIn(third);
		third.rt.setOtherPcs(neverAnswers());
		login();
		game.close();
		close(third);
		c.rt.foldOthersNowForTest().join();
		rest();
		assertUnits("both", 320, ITEM);
	}

	/**
	 * The ledger thread is busy from the end of the wait until the logout. The order filled up before the GE was read: that read isn't
	 * recorded in front of what the login showed (seed 4047).
	 */
	@Test
	public void theLoginComesBeforeTheReadOfTheGe() throws Exception
	{
		start(67);
		runs(0, 180);
		linesComeIn("pc-b-1", 0, 180);
		game.login(name, true);
		c.rt.read(() -> null).join();
		java.util.concurrent.CountDownLatch busy = busy(c);
		pulls.get(pulls.size() - 1).complete(null);
		now.addAndGet(5_000);
		game.fill(0, 820);
		game.logout();
		busy.countDown();
		rest();
		assertUnits("one order", 1000, ITEM);
		assertEquals(1, trades(c, ITEM).size());
	}

	/**
	 * An order placed during the wait, then a crash. It ended on the other PC, which placed the same offer again. The next session
	 * records both what was left and what the slot shows, and the second isn't the first one further along (seed 3120).
	 */
	@Test
	public void theSameOfferAgainThereAfterACrashDuringTheWait() throws Exception
	{
		start(68);
		login();
		game.place(0, ITEM, true, 1000, 50);
		game.fill(0, 200);
		c.rt.read(() -> null).join();
		game.close();
		crash(c);
		now.addAndGet(600_000);
		runs(0, 300);
		c = client();
		sync(c);
		plugIn(c);
		login();
		linesComeIn("pc-b-2", 0, 300);
		answer();
		logout();
		assertUnits("two orders", 500, ITEM);
		assertEquals(2, trades(c, ITEM).size());
	}

	/**
	 * The end of an order nobody saw, the same offer placed again right after a login, a client that closes during the wait, then 1.x:
	 * what it saved is imported after what the closed client left, which says that a second order started (seeds 3216 and 527). So it is
	 * when 1.x saved a file under another name that says whose it is, and nobody logs in first.
	 */
	@Test
	public void whatWasLeftDuringTheWaitGoesBeforeA1xSave() throws Exception
	{
		leftBeforeA1xSave(false);
		leftBeforeA1xSave(true);
	}

	/** 1.x saves, and 2.0 looks at its files. */
	private void saved(V1ClientSim x, String file) throws Exception
	{
		x.logout();
		if (!file.equals(name))
		{
			java.nio.file.Path f = root.resolve(file + ".json");
			com.google.gson.JsonObject o = new com.google.gson.JsonParser().parse(
				new String(java.nio.file.Files.readAllBytes(f), java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject();
			o.addProperty("accountId", A);
			java.nio.file.Files.write(f, o.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
			v1MayChange(f);
		}
		looks();
	}

	private void looks() throws Exception
	{
		now.addAndGet(61_000);
		c.rt.tickNow().join();
		c.rt.checkV1Soon();
		settle();
	}

	private void leftBeforeA1xSave(boolean otherName) throws Exception
	{
		for (boolean loginFirst : otherName ? new boolean[]{false} : new boolean[]{true, false})
		{
			start(loginFirst ? 65 : 66);
			// an earlier offer of the slot in 1.x: it records what a login shows only then
			V1ClientSim before = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
			String file = otherName ? "Another Name" : name;
			if (otherName)
			{
				before.startEmpty(file);
			}
			before.login(file);
			before.changed(0, new Order(2_000, true, 5, 20), now.addAndGet(600), false);
			saved(before, file);
			now.addAndGet(600_000);
			login();
			game.place(0, ITEM, true, 1000, 50);
			game.fill(0, 210);
			answer();
			logout();
			game.fill(0, 90);
			game.slots[0] = null;
			now.addAndGet(600_000);
			game.login(name, true);
			game.ticks(1);
			game.place(0, ITEM, true, 1000, 50);
			game.fill(0, 250);
			c.rt.read(() -> null).join();
			game.close();
			close(c);
			now.addAndGet(600_000);
			c = clientWith(V2Runtime::expectOtherPcs);
			sync(c);
			plugIn(c);
			V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
			x.login(file);
			assertEquals(java.util.Collections.singletonList(0), x.shows(game.slots, now.addAndGet(600)));
			saved(x, file);
			if (loginFirst)
			{
				login();
			}
			answer();
			c.rt.foldOthersNowForTest().join();
			answer();
			looks();
			if (!loginFirst)
			{
				login();
				answer();
			}
			logout();
			assertUnits("both, " + file + ", " + (loginFirst ? "a login comes first" : "nobody logs in"), 460, ITEM);
			assertEquals(2, trades(c, ITEM).size());
			tearDownClients();
			clients.clear();
			setUpClients();
			pulls.clear();
		}
	}

	private static V2Runtime.OtherPcs neverAnswers()
	{
		return new V2Runtime.OtherPcs()
		{
			@Override
			public CompletableFuture<?> pull()
			{
				return new CompletableFuture<>();
			}

			@Override
			public void push()
			{
			}
		};
	}

	/** It was known here already, went on there, and shows more now: its fills are the other PC's to tell. */
	@Test
	public void anOrderPlacedHereThatWentOnThereCountsOnce() throws Exception
	{
		begin(71);
		sync(c);
		login();
		answer();
		game.place(0, ITEM, true, 1000, 50);
		game.fill(0, 200);
		rest();
		logout();
		TradeRecord t = trades(c, ITEM).get(0);
		now.addAndGet(600_000);
		runs(0, 300);
		login();
		long at = now.get() - 60_000;
		c.rt.engine().append(A, Arrays.asList(t.toBuilder().filledQty(300).spent(15_000).updatedAt(at).build(),
			FillRecord.builder().tradeId(t.getId()).seq(1).account(A).itemId(ITEM).buy(true).qty(100).spent(5_000).atMin(at).atMax(at)
				.quality(Quality.LIVE).build())).join();
		answer();
		game.fill(0, 700);
		rest();
		logout();
		assertUnits("one order", 1000, ITEM);
		assertEquals(1, trades(c, ITEM).size());
	}

	/** It ended there, and this PC would have closed it as "ended unseen" before the lines came. */
	@Test
	public void anOrderThatEndedThereKeepsItsEnd() throws Exception
	{
		begin(72);
		sync(c);
		login();
		answer();
		game.place(5, 555, true, 10, 50);
		game.fill(5, 1);
		game.place(0, ITEM, true, 1000, 50);
		game.fill(0, 200);
		rest();
		logout();
		TradeRecord t = trades(c, ITEM).get(0);
		now.addAndGet(600_000);
		game.slots[0] = null;
		login();
		long at = now.get() - 60_000;
		TradeRecord ended = t.toBuilder().filledQty(1000).spent(50_000).state(TradeState.COMPLETE).updatedAt(at).build();
		c.rt.engine().append(A, Arrays.asList(ended,
			FillRecord.builder().tradeId(t.getId()).seq(1).account(A).itemId(ITEM).buy(true).qty(800).spent(40_000).atMin(at).atMax(at)
				.quality(Quality.LIVE).build())).join();
		answer();
		TradeRecord noted = SameOrder.collected(ended, now.get());
		logout();
		assertUnits("all of it", 1000, ITEM);
		assertEquals("its end as the other PC saw it, and that the slot is without it now", noted, trades(c, ITEM).get(0));
		assertEquals("known, ended, noted", 3, linesOf(t.getId()));
		now.addAndGet(600_000);
		login();
		answer();
		logout();
		assertEquals("(noted once)", noted, trades(c, ITEM).get(0));
		assertEquals(3, linesOf(t.getId()));
	}

	/** How often a trade was written. */
	private int linesOf(String trade)
	{
		return c.rt.read(() ->
		{
			int[] n = {0};
			c.rt.ledgerStore().loadItem(A, ITEM, s -> n[0] += s.getRecord() instanceof TradeRecord && ((TradeRecord) s.getRecord()).getId().equals(trade) ? 1 : 0);
			return n[0];
		}).join();
	}

	/** Nothing is waited for without sync, or while the site can't be reached. */
	@Test
	public void withoutSyncOffersAreRecordedAtOnce() throws Exception
	{
		online = false;
		begin(73);
		sync(c);
		login();
		game.place(0, ITEM, true, 1000, 50);
		game.fill(0, 5);
		c.rt.read(() -> null).join();
		rest();
		logout();
		assertUnits("at once", 5, ITEM);
		assertEquals("the logout still asks to push", 1, pushes);
	}

	@Test
	public void noAnswerInTime() throws Exception
	{
		start(74);
		c.rt.otherPcsMs = 200;
		runs(0, 300);
		login();
		await("recorded without the other PC's lines", () ->
		{
			try
			{
				rest();
				return units(ITEM) == 300;
			}
			catch (Exception e)
			{
				throw new RuntimeException(e);
			}
		});
		answer(); // too late: nothing happens twice
		game.fill(0, 100);
		rest();
		logout();
		assertUnits("once", 400, ITEM);
	}

	/** The other PC's order comes late here: a login finds its slot empty, the next one, right after it, shows it. */
	@Test
	public void theirOrderComesAtTheNextLogin() throws Exception
	{
		start(207);
		game.slots[5] = new Order(555, true, 10, 50);
		login();
		linesComeIn("pc-b-1", 0, 300);
		answer();
		assertEquals("not in the GE", TradeState.CANCELLED, trades(c, ITEM).get(0).getState());
		logout();
		now.addAndGet(20_000);
		runs(0, 500);
		login();
		answer();
		logout();
		assertUnits("once", 500, ITEM);
		assertEquals(1, trades(c, ITEM).size());
	}

	/** What moved while logged out keeps the time range it has from the last logout, however long it waits. */
	@Test
	public void theWaitDoesntMoveTheFills() throws Exception
	{
		begin(75);
		sync(c);
		login();
		answer();
		game.place(0, ITEM, true, 1000, 50);
		game.fill(0, 200);
		rest();
		long left = now.get();
		logout();
		now.addAndGet(600_000);
		runs(0, 500);
		long back = now.get();
		login();
		logout(); // still waiting
		int before = pushes;
		answer();
		assertEquals("what waited past the logout goes up too", before + 1, pushes);
		assertUnits("both sessions", 500, ITEM);
		List<FillRecord> fills = new ArrayList<>();
		c.rt.read(() ->
		{
			c.rt.profile().account(A).loadItem(ITEM, e ->
			{
				if (e.getRecord() instanceof FillRecord)
				{
					fills.add((FillRecord) e.getRecord());
				}
			});
			return null;
		}).join();
		FillRecord away = fills.get(fills.size() - 1);
		assertEquals(300, away.getQty());
		assertTrue("from the logout on", away.getAtMin() >= left && away.getAtMin() < back);
	}

	@Test
	public void theClientStopsDuringTheWait() throws Exception
	{
		for (boolean crash : new boolean[]{false, true})
		{
			start(crash ? 76 : 77);
			runs(0, 300);
			login();
			game.fill(0, 700);
			game.collect(0); // nothing in the GE shows it any more
			c.rt.read(() -> null).join();
			assertUnits("waits", 0, ITEM);
			game.close();
			if (crash)
			{
				crash(c);
			}
			else
			{
				close(c);
			}
			c = clientWith(V2Runtime::expectOtherPcs); // as the plugin starts
			sync(c);
			plugIn(c);
			linesComeIn("pc-b-1", 0, 300);
			login();
			pulls.forEach(f -> f.complete(null)); // the start's and the login's
			rest();
			logout();
			assertUnits("kept in .pending", 1000, ITEM);
			assertEquals(1, trades(c, ITEM).size());
			tearDownClients();
			clients.clear();
			setUpClients();
			pulls.clear();
		}
	}

	/**
	 * A 1.x client found the order running and recorded nothing of it. It was over when 2.0 looked, and that look waited: the
	 * client stopped before the other PCs answered, or a minute passed. Neither the next session nor that minute says anything about
	 * what was known then (seed 90083).
	 */
	@Test
	public void whatA1xClientFoundRunningIsKnownAfterTheWaitToo() throws Exception
	{
		for (String meanwhile : new String[]{"closed", "crashed", "a minute"})
		{
			start(83 + meanwhile.length());
			game.place(0, ITEM, true, 10, 50);
			game.fill(0, 4);
			V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
			x.login(name);
			assertEquals("a 1.x client records an offer with its next change", Collections.emptyList(), x.shows(game.slots, now.addAndGet(600)));
			x.logout();
			c.rt.checkV1Soon();
			settle();
			now.addAndGet(600_000);
			game.fill(0, 6);
			login();
			now.addAndGet(60_000);
			if (meanwhile.equals("a minute"))
			{
				c.rt.tickNow().join();
			}
			else
			{
				game.close();
				if (meanwhile.equals("crashed"))
				{
					crash(c);
				}
				else
				{
					close(c);
				}
				c = client();
				sync(c);
				plugIn(c);
				login();
			}
			assertUnits("waits", 0, ITEM);
			answer();
			logout();
			assertUnits(meanwhile + ": it was seen running", 10, ITEM);
			assertEquals(1, trades(c, ITEM).size());
			tearDownClients();
			clients.clear();
			setUpClients();
			pulls.clear();
		}
	}

	/** The client stopped while they waited, and the lines come only after the next start's login. */
	@Test
	public void theNextStartWaitsForItsOwnPull() throws Exception
	{
		start(81);
		runs(0, 300);
		login();
		game.close();
		close(c);
		c = client();
		sync(c);
		plugIn(c);
		login();
		c.rt.syncNow().join();
		assertUnits("still waits", 0, ITEM);
		linesComeIn("pc-b-1", 0, 300);
		answer();
		game.fill(0, 700);
		game.collect(0);
		rest();
		logout();
		assertUnits("one order", 1000, ITEM);
		assertEquals(1, trades(c, ITEM).size());
	}

	/** And without a login: what was left is recorded once the start's own pull is over. */
	@Test
	public void theNextStartRecordsThemWithoutALogin() throws Exception
	{
		start(82);
		runs(0, 300);
		login();
		game.close();
		close(c);
		c = clientWith(V2Runtime::expectOtherPcs);
		sync(c);
		settle();
		c.rt.foldOthersNowForTest().join();
		assertUnits("waits for the first pull", 0, ITEM);
		linesComeIn("pc-b-1", 0, 300);
		pulls.forEach(f -> f.complete(null));
		c.rt.read(() -> null).join();
		c.rt.foldOthersNowForTest().join();
		assertUnits("the other PC's order", 300, ITEM);
		assertEquals(1, trades(c, ITEM).size());
	}

	/** Two clients here, and the one that plays isn't the one that syncs: that one sends the last fills when it logs out. */
	@Test
	public void theLogoutOfAClientThatDoesntSyncIsSentToo() throws Exception
	{
		begin(83);
		sync(c);
		c = client();
		assertFalse(c.rt.isWriter());
		plugIn(c);
		login();
		game.place(0, ITEM, true, 1000, 50);
		game.fill(0, 300);
		rest();
		int before = pushes;
		logout();
		settle();
		assertUnits("journaled by the writer", 300, ITEM);
		assertTrue("and sent", pushes > before);
		int sent = pushes;
		settle();
		assertEquals("once", sent, pushes);
	}

	/** An order that finished while logged out waits: in the GE history it would look untracked. */
	@Test
	public void theGeHistoryWaitsToo() throws Exception
	{
		begin(84);
		sync(c);
		login();
		answer();
		game.place(0, ITEM, true, 10, 50);
		game.fill(0, 4);
		rest();
		logout();
		now.addAndGet(600_000);
		game.fill(0, 6);
		login();
		GeHistoryImporter imp = new GeHistoryImporter(() -> c.rt, i -> "item " + i, now::get);
		imp.captured(A, name, java.util.Collections.singletonList(new GeHistoryImporter.Entry(ITEM, true, 10, 50)));
		assertEquals("Still syncing, try again in a moment", imp.tab().getUnavailable());
		assertFalse(imp.importRows(imp.tab().getTabId(), java.util.Collections.singleton(0)).isOk());
		answer();
		assertNull(imp.tab().getUnavailable());
		assertTrue("recorded: tracked", imp.tab().getRows().get(0).isTracked());
		logout();
		assertUnits("once", 10, ITEM);
	}

	/** Out and in again before the first answer: both logins' offers wait for the second one's. */
	@Test
	public void anotherLoginDuringTheWait() throws Exception
	{
		start(78);
		runs(0, 300);
		login();
		CompletableFuture<Void> first = pulls.get(pulls.size() - 1);
		game.fill(0, 100);
		logout();
		now.addAndGet(5_000);
		login();
		first.complete(null);
		rest();
		assertUnits("the second pull isn't over", 0, ITEM);
		linesComeIn("pc-b-1", 0, 300);
		answer();
		game.fill(0, 600);
		rest();
		logout();
		assertUnits("one order", 1000, ITEM);
		assertEquals(1, trades(c, ITEM).size());
	}

	/** Another account logs in during the wait: each waits for its own login's pull. */
	@Test
	public void anotherAccountLogsInDuringTheWait() throws Exception
	{
		start(79);
		runs(0, 300);
		login();
		logout();
		c.rt.onLogin("9702", "Somebody Else", now.get());
		c.rt.read(() -> null).join();
		linesComeIn("pc-b-1", 0, 300);
		pulls.get(pulls.size() - 2).complete(null);
		c.rt.read(() -> null).join();
		settle();
		c.rt.onLogout("9702");
		assertUnits("recorded though another account plays", 300, ITEM);
		assertEquals(1, trades(c, ITEM).size());
	}

	/** The other PC's order isn't the only one: an order placed here right after the login is recorded in its turn. */
	@Test
	public void ordersPlacedDuringTheWait() throws Exception
	{
		start(80);
		runs(0, 300);
		login();
		game.place(1, 101, true, 10, 50);
		game.fill(1, 10);
		game.collect(1);
		game.place(1, 101, true, 10, 50);
		game.fill(1, 4);
		linesComeIn("pc-b-1", 0, 300);
		answer();
		logout();
		assertUnits("both", 14, 101);
		assertEquals(2, trades(c, 101).size());
		assertUnits("nothing twice", 300, ITEM);
		assertTrue("each logout asks to push", pushes >= 2);
	}

	/** The client stops while its offers wait, and 1.x goes on with the order before they are recorded: still one order. */
	@Test
	public void anOlderSightRecordedAfter1xWentOnIsTheSameOrder() throws Exception
	{
		start(93);
		login();
		game.place(0, ITEM, true, 1000, 50);
		game.fill(0, 300);
		c.rt.read(() -> null).join();
		assertUnits("it waits", 0, ITEM);
		game.close();
		close(c);
		V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.login(name);
		x.shows(game.slots, now.addAndGet(60_000));
		game.fill(0, 200);
		assertTrue(x.changed(0, game.slots[0], now.addAndGet(60_000), false));
		x.logout();
		c = client();
		plugIn(c);
		sync(c);
		c.rt.checkV1Soon();
		settle();
		assertUnits("1.x's", 500, ITEM);
		now.addAndGet(60_000);
		login();
		answer();
		game.fill(0, 500);
		rest();
		logout();
		assertUnits("one order", 1000, ITEM);
		assertEquals(1, trades(c, ITEM).size());
	}

	/** Another client here writes the journal, and the other PC's lines are in it: the client that plays closes before it has read them. */
	private Client closesWithTheAnswerUnread(Client writer) throws Exception
	{
		Client follower = client();
		sync(follower);
		settle();
		assertTrue(writer.rt.isWriter() && !follower.rt.isWriter());
		plugIn(follower);
		runs(0, 300);
		login();
		linesComeIn(writer, "pc-b-1", 0, 300);
		closesWhileBusy(follower, () -> pulls.get(pulls.size() - 1).complete(null));
		return follower;
	}

	/** {@code meanwhile} happens while the ledger thread has something long to do, and the client is closing when that is over. */
	private void closesWhileBusy(Client x, Runnable meanwhile) throws Exception
	{
		java.util.concurrent.CountDownLatch busy = busy(x);
		meanwhile.run();
		game.close();
		CompletableFuture<Void> closed = CompletableFuture.runAsync(() -> close(x));
		await("closing", x.rt::isClosing);
		busy.countDown();
		closed.join();
		now.addAndGet(600_000);
	}

	/** What it left waits in a file, and is never a second order, whoever has it by then (random play, seed 5624). */
	@Test
	public void aClientClosesBeforeItReadWhatWasPulled() throws Exception
	{
		int seed = 91;
		for (String then : new String[]{"it starts again", "the other client records it", "it went on here", "it ended here", "it went on there", "it ended there"})
		{
			start(seed++);
			Client writer = c;
			closesWithTheAnswerUnread(writer);
			c = writer;
			assertFalse(then, waitingFiles().isEmpty());
			assertUnits(then + ", as the other PC has it", 300, ITEM);
			long units = 300;
			if (then.equals("it starts again"))
			{
				Client again = clientWith(V2Runtime::expectOtherPcs);
				sync(again);
				plugIn(again);
				login();
				pulls.forEach(f -> f.complete(null));
				rest();
				logout();
				c = writer;
			}
			else if (then.endsWith("here"))
			{
				units = then.contains("ended") ? 1000 : 600;
				plugIn(writer);
				game.fill(0, (int) units - 300);
				login();
				answer();
				logout();
			}
			else if (then.endsWith("there"))
			{
				units = then.contains("ended") ? 1000 : 600;
				linesGoOn(writer, "pc-b-1", 300, units);
			}
			for (int i = 0; i < 2; i++)
			{
				writer.rt.foldOthersNowForTest().join();
				writer.rt.read(() -> null).join();
				answer();
			}
			assertUnits(then, units, ITEM);
			assertEquals(then, 1, trades(writer, ITEM).size());
			assertEquals(then, Collections.emptyList(), waitingFiles());
			tearDownClients();
			clients.clear();
			setUpClients();
			pulls.clear();
		}
	}

	/** Without sync nothing is on its way: what the closing client saw is recorded at once. */
	@Test
	public void aClientWithoutSyncRecordsWhatItSawWhenItCloses() throws Exception
	{
		for (boolean signedOut : new boolean[]{false, true})
		{
			begin(signedOut ? 98 : 97);
			Client writer = c, follower = client();
			if (signedOut)
			{
				online = false;
				sync(follower);
			}
			settle();
			assertTrue(writer.rt.isWriter() && !follower.rt.isWriter());
			plugIn(follower);
			runs(0, 300);
			closesWhileBusy(follower, () -> game.login(name, true));
			c = writer;
			writer.rt.tickNow().join();
			settle();
			assertUnits("recorded", 300, ITEM);
			assertEquals(1, trades(writer, ITEM).size());
			assertEquals(Collections.emptyList(), waitingFiles());
			tearDownClients();
			clients.clear();
			setUpClients();
		}
	}

	/** Files with offers that wait for a client to record them. */
	private List<String> waitingFiles() throws Exception
	{
		try (java.util.stream.Stream<java.nio.file.Path> s = java.nio.file.Files.walk(root.resolve("accounts")))
		{
			return s.filter(java.nio.file.Files::isRegularFile).map(f -> root.relativize(f).toString())
				.filter(f -> f.contains("pending") && f.endsWith(".json")).collect(java.util.stream.Collectors.toList());
		}
	}

	/** The pull was over before the login was handled: a client that doesn't write the journal reads what the writer pulled first. */
	@Test
	public void aFollowerReadsWhatWasPulledBeforeItsLogin() throws Exception
	{
		start(90);
		Client writer = c;
		Client follower = client();
		settle();
		assertTrue(writer.rt.isWriter() && !follower.rt.isWriter());
		c = follower;
		plugIn(follower);
		follower.rt.setOtherPcs(new V2Runtime.OtherPcs()
		{
			@Override
			public CompletableFuture<?> pull()
			{
				return CompletableFuture.completedFuture(null);
			}

			@Override
			public void push()
			{
			}
		});
		runs(0, 300);
		long at = now.get() - 60_000;
		writer.rt.engine().append(A, Arrays.asList(
			TradeRecord.builder().id("pc-b-9").account(A).itemId(ITEM).buy(true).slot(0).offerPrice(50L).totalQty(1000).filledQty(300L)
				.spent(15_000L).state(TradeState.ACTIVE).createdAt(at - 1000).updatedAt(at).source("plugin").build(),
			FillRecord.builder().tradeId("pc-b-9").seq(0).account(A).itemId(ITEM).buy(true).qty(300).spent(15_000L).atMin(at).atMax(at)
				.quality(Quality.LIVE).build())).join();
		game.login(name, true, false);
		follower.rt.read(() -> null).join();
		rest();
		logout();
		assertEquals(1, trades(writer, ITEM).size());
		assertEquals(Long.valueOf(300), recorded(writer).get(ITEM));
	}
}
