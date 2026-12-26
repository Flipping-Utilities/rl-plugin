package com.flippingutilities.v2.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.migration.MigrationStatus.State;
import com.flippingutilities.v2.runtime.Claims;
import com.flippingutilities.v2.runtime.UpgradeScenes;
import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.GroupHeader;
import com.flippingutilities.v2.ui.components.SettingRow;
import com.flippingutilities.v2.ui.components.Txt;
import com.flippingutilities.v2.ui.components.WhereRow;
import com.flippingutilities.v2.ui.components.WrapText;
import com.flippingutilities.v2.ui.model.AccountRef;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.FirstRunState;
import com.flippingutilities.v2.ui.model.ItemQuery;
import com.flippingutilities.v2.ui.model.LiveSource;
import com.flippingutilities.v2.ui.model.Period;
import com.flippingutilities.v2.ui.model.ProfitSnapshot;
import com.flippingutilities.v2.ui.sample.SampleSidebarData;
import com.flippingutilities.v2.ui.sample.TradeScenes;
import java.awt.Component;
import java.awt.Container;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executor;
import javax.swing.SwingUtilities;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * What a player sees at the first start of 2.0, over real upgrades of 1.x files as the release writes them (no account id).
 * That no 1.x file was changed is checked after each test, by its bytes and its time.
 */
public class FirstStartTest
{
	private static final String HASH = "7701";
	private static final String ME = "Novitas";

	private UpgradeScenes scenes;
	private LiveSource live;
	private SidebarViewState state;
	private SidebarPanel panel;
	/** Runs what a button starts. */
	private Executor worker = Runnable::run;

	@Before
	public void setUp() throws Exception
	{
		System.setProperty("java.awt.headless", "true");
		scenes = new UpgradeScenes(SidebarV2Preview.NOW, SidebarV2Preview.ZONE);
		state = new SidebarViewState();
	}

	@After
	public void tearDown()
	{
		scenes.close();
	}

	/** Opens the sidebar as the client does, and says everything it shows. */
	private String open() throws Exception
	{
		SwingUtilities.invokeAndWait(() ->
		{
			SampleSidebarData none = SampleSidebarData.fresh(scenes.at, SidebarV2Preview.ZONE);
			SidebarSources sources = SidebarSources.builder().live(live == null ? scenes.source() : live).ledger(scenes.source()).unresolved(none)
				.migration(scenes.source()).actions(scenes.source()).catalog(SidebarV2Preview.catalog())
				.market(new SidebarV2Preview.SyntheticMarket(scenes.at)).icons(SidebarV2Preview.icons()).version(() -> 1).data(scenes.data())
				.clock(Clock.fixed(Instant.ofEpochMilli(scenes.at), SidebarV2Preview.ZONE)).build();
			panel = new SidebarPanel(new SidebarController(sources, state, s -> scenes.seen = s.getWhatsNewSeen() != null, worker, Runnable::run, Runnable::run), null);
		});
		return shown();
	}

	private String shown() throws Exception
	{
		String[] out = new String[1];
		SwingUtilities.invokeAndWait(() ->
		{
			panel.refreshAll();
			List<String> texts = new ArrayList<>();
			collect(panel.visible(), texts);
			out[0] = String.join("\n", texts);
		});
		return out[0];
	}

	private static void collect(Container c, List<String> out)
	{
		for (Component k : c.getComponents())
		{
			if (!k.isVisible())
			{
				continue;
			}
			if (k instanceof Txt)
			{
				out.add(((Txt) k).plainText());
			}
			else if (k instanceof WrapText)
			{
				out.add(((WrapText) k).plainText());
			}
			else if (k instanceof FlatButton)
			{
				out.add("[" + ((FlatButton) k).getText() + "]");
			}
			else if (k instanceof GroupHeader)
			{
				out.add(((GroupHeader) k).text());
			}
			else if (k instanceof WhereRow)
			{
				out.add(((WhereRow) k).accessibleText());
			}
			if (k instanceof Container)
			{
				collect((Container) k, out);
			}
		}
	}

	private static <T> T find(Container c, Class<T> type, java.util.function.Predicate<T> is)
	{
		for (Component k : c.getComponents())
		{
			T t = type.isInstance(k) && k.isVisible() && is.test(type.cast(k)) ? type.cast(k) : k instanceof Container ? find((Container) k, type, is) : null;
			if (t != null)
			{
				return t;
			}
		}
		return null;
	}

	private void press(String button) throws Exception
	{
		SwingUtilities.invokeAndWait(() ->
		{
			FlatButton b = find(panel.visible(), FlatButton.class, x -> x.getText().equals(button));
			assertNotNull("no " + button, b);
			b.doClick();
		});
	}

	private static void has(String shown, String... words)
	{
		for (String w : words)
		{
			assertTrue("\"" + w + "\" in:\n" + shown, shown.contains(w));
		}
	}

	private static void hasNot(String shown, String... words)
	{
		for (String w : words)
		{
			assertFalse("\"" + w + "\" in:\n" + shown, shown.contains(w));
		}
	}

	private void found(int offers) throws Exception
	{
		scenes.file(ME, offers, 4, 0).start();
		scenes.until(ME, State.WAITING);
	}

	private void load(String name, String hash) throws Exception
	{
		scenes.login(hash, name);
		scenes.until(name, State.MIGRATED);
	}

	// ---- somebody who comes from 1.x ---------------------------------------------------------------------------

	@Test
	public void beforeTheLoginTheHistoryIsFoundOnEveryTab() throws Exception
	{
		found(400);
		String t = open();
		has(t, "Your 1.x history is safe", ME, "400 offers since 2022", "Log in to " + ME + " to load it.", "Stats tab: now in Profit", "Price buttons");
		hasNot(t, "Your first flip", "Watchlist", "logged out");

		AccountRef a = scenes.source().accounts().get(0);
		has(a.getNote(), "Its 1.x history is safe (400 offers). Log in to load it");
		SwingUtilities.invokeAndWait(() -> panel.showTab(SidebarViewState.TAB_PROFIT));
		has(shown(), ME + " isn't loaded yet", "Its 1.x history is safe (400 offers). Log in to load it.");
	}

	@Test
	public void afterTheLoginItSaysWhatWasLoadedOnce() throws Exception
	{
		found(400);
		open();
		load(ME, HASH);
		String t = shown();
		has(t, "Your 1.x history is here", "All time", "as in 1.x", "Your 1.x file is kept.", "Where is it now?", "New in 2.0", "[Got it]", "[Compare with 1.x]");
		hasNot(t, "less:", "more:");

		press("Got it");
		assertTrue(scenes.seen);
		scenes.until(ME, State.CONFIRMED);
		hasNot(shown(), "1.x");
		// nor at the next start
		hasNot(open(), "1.x");
		ProfitSnapshot p = scenes.source().profit(AccountScope.of(HASH), Period.ALL, scenes.at);
		assertTrue(p.isReady() && p.isHasHistory());
	}

	/** A total that moved says by how much and why; the card and the ledger say the same number. */
	@Test
	public void aTotalThatMovedSaysWhy() throws Exception
	{
		scenes.file(ME, 400, 3, 1).start();
		scenes.until(ME, State.WAITING);
		load(ME, HASH);
		FirstRunState.Upgrade u = scenes.source().firstRun(AccountScope.of(HASH)).getMine().get(0);
		assertTrue("the scene moves the total", u.getV1AllTime() != u.getV2AllTime());
		String t = open();
		has(t, UiFormat.signedGp(u.getV2AllTime()) + "  1.x: " + UiFormat.signedGp(u.getV1AllTime()),
			UiFormat.gp(Math.abs(u.getV2AllTime() - u.getV1AllTime())) + (u.getV2AllTime() < u.getV1AllTime() ? " less: " : " more: ")
				+ "2.0 matches a sale only with buys made before it.");
	}

	@Test
	public void eachAccountLoadsAtItsOwnLogin() throws Exception
	{
		String[] names = {ME, "Pak hem", "Takina", "Mule one", "Bank alt"};
		for (int i = 0; i < names.length; i++)
		{
			scenes.file(names[i], 100 + 20 * i, 2, 0);
		}
		scenes.start();
		for (String n : names)
		{
			scenes.until(n, State.WAITING);
		}
		String t = open();
		has(t, "[2 more]", "Each one loads when it logs in.");
		press("2 more");
		has(shown(), names);

		load(ME, HASH);
		has(shown(), "Your 1.x history is here", "4 more accounts load when they log in.");
		state.setAllAccounts(true);
		has(open(), "1 of 5 accounts loaded");
		state.setAllAccounts(false);
		press("Got it");

		// after What's new was read, an account that loads later says only that
		load("Pak hem", "7702");
		t = open();
		has(t, "Pak hem is loaded", "[Got it]");
		hasNot(t, "Where is it now?", "New in 2.0");
		// and one that never logged in still says where its history is, when it is looked at
		state.setAccountId("Takina");
		has(open(), "Your 1.x history is safe", "Log in to Takina to load it.");
	}

	/** An account 1.x never saw here (or one renamed since): the other histories are named, and it can be put away. */
	@Test
	public void anAccountWithoutAHistorySeesTheOthers() throws Exception
	{
		scenes.file("Old name", 100, 2, 0).start();
		scenes.until("Old name", State.WAITING);
		scenes.login(HASH, ME);
		scenes.await(() -> scenes.runtime().upgraded(HASH));
		live = TradeScenes.fresh(scenes.at);
		String t = open();
		has(t, "Your 1.x history is safe", "Old name", "100 offers");
		hasNot(t, "Your first flip");
		press("Got it");
		hasNot(shown(), "1.x");
	}

	private void renamed() throws Exception
	{
		scenes.file("Old name", 100, 2, 0).file("Pak hem", 60, 2, 0).start();
		scenes.until("Old name", State.WAITING);
		scenes.until("Pak hem", State.WAITING);
		scenes.login(HASH, ME);
		scenes.await(() -> scenes.runtime().upgraded(HASH));
		live = TradeScenes.fresh(scenes.at);
	}

	private Claims.Taken taken()
	{
		return scenes.runtime().takenOver(HASH).join();
	}

	/** The player's name changed: the card leads to the question, and the history is there after two answers; undone, it waits again. */
	@Test
	public void aRenamedAccountGetsItsHistory() throws Exception
	{
		renamed();
		open();
		press("I was renamed");
		String t = shown();
		has(t, "Which of these was " + ME + " before?", "[Old name]", "100 offers since", "[Pak hem]");
		press("Old name");
		has(shown(), "Is Old name the old name of " + ME + "?", "Old name.json", "100, 2024 to 2026", "Profit in 1.x", "If it's the wrong one, you can take it out again here.");
		assertNull("asked first", taken());
		press("No");
		has(shown(), "Which of these was");
		press("Old name");
		press("Yes, add it");
		scenes.runtime().read(() -> null).join();
		assertEquals("Old name", taken().getOldName());
		assertEquals(100, scenes.trades(HASH));

		// the card says whose it was, and the page has the way back
		has(open(), "Your 1.x history is here", "Old name: Old name", "Pak hem loads when it logs in.");
		openOldName(null);
		has(shown(), "The 1.x history of Old name was added to " + ME + ". Not the same account?");
		press("Take it out…");
		has(shown(), "Take the 1.x history of Old name out of " + ME + "?", "Trades taken out\n100", "Trades that stay\n0", "It then waits for Old name to log in.");
		hasNot(shown(), "answers");
		assertNotNull("counted first", taken());
		press("Cancel");
		openOldName(null);
		has(shown(), "Not the same account?");
		press("Take it out…");
		has(shown(), "Trades taken out");
		press("Take it out");
		scenes.runtime().read(() -> null).join();
		assertNull(taken());
		assertEquals(0, scenes.trades(HASH));
		scenes.until("Old name", State.WAITING);
		open();
		press("I was renamed");
		t = shown();
		assertTrue("the one taken out comes last:\n" + t, t.indexOf("[Pak hem]") < t.indexOf("[Old name]"));
		has(t, "Taken out before");
	}

	private void openOldName(String id) throws Exception
	{
		SwingUtilities.invokeAndWait(() -> panel.openOldName(id));
	}

	/** What the player confirmed before was another history: the card comes once more, with the new total. */
	@Test
	public void addingAnOldNameShowsTheCardAgain() throws Exception
	{
		renamed();
		scenes.runtime().confirm(HASH).join();
		scenes.seen = true;
		state.setWhatsNewSeen(SidebarViewState.WHATS_NEW_VERSION);
		scenes.claim("Old name", HASH, ME);
		assertEquals(State.MIGRATED, scenes.runtime().statusOf(HASH).getState());
		has(open(), "Your 1.x history is here", "Old name: Old name", "[Got it]");
		press("Got it");
		scenes.until(ME, State.CONFIRMED);
		hasNot(shown(), "Old name");
	}

	/** With one old history waiting nothing else knows of it while it is added: no new user's steps, on either page it says so. */
	@Test
	public void whileTheOnlyOldHistoryIsAdded() throws Exception
	{
		scenes.file("Old name", 100, 2, 0).start();
		scenes.until("Old name", State.WAITING);
		scenes.login(HASH, ME);
		scenes.await(() -> scenes.runtime().upgraded(HASH));
		live = TradeScenes.fresh(scenes.at);
		List<Runnable> started = new ArrayList<>();
		worker = started::add;
		open();
		press("I was renamed");
		press("Old name");
		press("Yes, add it");
		scenes.whileClaiming("Old name", HASH, () ->
		{
			assertTrue("in no list", scenes.runtime().claimable().isEmpty());
			shown();
			SettingRow row = panel.<DataScreen>screen(SidebarPanel.DATA).oldNameRow();
			assertTrue(row.getParent().isVisible());
			assertEquals("Adding the history…", row.state());
			SwingUtilities.invokeAndWait(() -> panel.showTab(SidebarViewState.TAB_TRADE));
			String t = shown();
			has(t, "Adding your 1.x history", "Keep playing, new offers count too.");
			hasNot(t, "Your first flip");
			return null;
		});
		for (Runnable r : new ArrayList<>(started))
		{
			SwingUtilities.invokeAndWait(r);
		}
		String t = shown();
		has(t, "Your 1.x history is here", "Old name: Old name");
		hasNot(t, "Adding your");
	}

	/** Alt plays in 2.0 and its 1.x file comes later: others are told whose name it is now, and can still say it was theirs first. */
	@Test
	public void aFileUnderTheNameOfAnotherAccount() throws Exception
	{
		scenes.file("Zulrah alt", 100, 2, 0).start();
		scenes.until("Zulrah alt", State.WAITING);
		scenes.login("7709", "Alt");
		scenes.await(() -> scenes.runtime().upgraded("7709"));
		scenes.logout("7709");
		scenes.login(HASH, ME);
		scenes.await(() -> scenes.runtime().upgraded(HASH));
		scenes.file("Alt", 60, 2, 0).look();
		scenes.until("Alt", State.WAITING);
		live = TradeScenes.fresh(scenes.at);
		open();
		openOldName(HASH);
		String t = shown();
		has(t, "[Zulrah alt]", "[Alt]", "Now your other account's name");
		assertTrue("the likely one first:\n" + t, t.indexOf("[Zulrah alt]") < t.indexOf("[Alt]"));
		press("Alt");
		has(shown(), "Your account Alt gets this file when it logs in. Add it here only if " + ME + " had the name first.", "[Yes, add it]");
		// Alt only has to log in: it isn't asked whether it was called Alt
		openOldName("7709");
		has(shown(), "[Zulrah alt]");
		hasNot(shown(), "[Alt]");
		scenes.logout(HASH);
		scenes.login("7709", "Alt");
		scenes.await(() -> scenes.trades("7709") == 60);
		openOldName(HASH);
		hasNot(shown(), "[Alt]");
	}

	/** 1.x's backup of a damaged file has to take its place first: the question says so, not the answer to it. */
	@Test
	public void aDamagedOldNameSaysWhatToDo() throws Exception
	{
		scenes.file("Old name.backup", 100, 2, 0).raw("Old name", "{\"trades\":[{\"id\":4151,\"h\":{\"sO\":[{\"uuid\":\"5a0c").start();
		scenes.until("Old name", State.WAITING);
		scenes.login(HASH, ME);
		scenes.await(() -> scenes.runtime().upgraded(HASH));
		live = TradeScenes.fresh(scenes.at);
		open();
		openOldName(HASH);
		press("Old name");
		has(shown(), "This file is damaged", "close RuneLite, move the file away, rename Old name.backup.json to Old name.json and start again.");
		hasNot(shown(), "Be sure");
		SwingUtilities.invokeAndWait(() -> assertFalse(find(panel.visible(), FlatButton.class, x -> x.getText().equals("Yes, add it")).isEnabled()));
	}

	/** The client that doesn't write knows no figures: nobody decides without them there. */
	@Test
	public void aSecondClientSendsThePlayerToTheFirst() throws Exception
	{
		renamed();
		scenes.second();
		open();
		openOldName(HASH);
		press("Old name");
		has(shown(), "Your other RuneLite client reads the 1.x files. Add it there.", "Offers\n" + UiFormat.UNKNOWN, "Profit in 1.x\n" + UiFormat.UNKNOWN);
		hasNot(shown(), "being read");
		SwingUtilities.invokeAndWait(() -> assertFalse(find(panel.visible(), FlatButton.class, x -> x.getText().equals("Yes, add it")).isEnabled()));
	}

	/** 1.x saw no finished offer: it is offered, added, and then to nobody any more. */
	@Test
	public void aHistoryWithOnlyAnOpenOffer() throws Exception
	{
		long t = scenes.at - 86_400_000L;
		String offer = "{\"uuid\":\"5a0c0000-0000-4000-8000-000000000001\",\"b\":true,\"id\":4151,\"cQIT\":3,\"p\":1700000,\"t\":" + t
			+ ",\"s\":2,\"st\":\"BUYING\",\"tAA\":100,\"tSFO\":50,\"tQIT\":10,\"tradeStartedAt\":" + (t - 60_000) + ",\"beforeLogin\":false}";
		scenes.raw("Old name", "{\"lastOffers\":{\"2\":" + offer + "},\"trades\":[{\"id\":4151,\"name\":\"Abyssal whip\",\"tGL\":70,\"fB\":\"Old name\","
			+ "\"vFPI\":true,\"h\":{\"sO\":[" + offer + "]}}],\"recipeFlipGroups\":[],\"accumulatedSessionTimeMillis\":0,\"sessionStartTime\":" + t
			+ ",\"lastModifiedAt\":" + t + "}").start();
		scenes.until("Old name", State.WAITING);
		scenes.login(HASH, ME);
		scenes.await(() -> scenes.runtime().upgraded(HASH));
		live = TradeScenes.fresh(scenes.at);
		open();
		openOldName(HASH);
		press("Old name");
		has(shown(), "1, 2026");
		press("Yes, add it");
		assertEquals("Old name", taken().getOldName());
		assertEquals(1, scenes.trades(HASH));
		scenes.login("7709", "Alt");
		scenes.await(() -> scenes.runtime().upgraded("7709"));
		state.setAccountId("7709");
		open();
		openOldName("7709");
		hasNot(shown(), "old name");
	}

	/** The account has a 1.x file of its own, and the old name's keeps 1.x's figures: the total has both. */
	@Test
	public void bothHistoriesCount() throws Exception
	{
		scenes.file(ME, 400, 1, 0).file("Old name", 12_000, 4, 10).start();
		scenes.until("Old name", State.WAITING);
		load(ME, HASH);
		AccountScope me = AccountScope.of(HASH);
		long own = scenes.source().profit(me, Period.ALL, scenes.at).getProfit();
		long old = scenes.runtime().claimable().get(0).getAllTimeProfit();
		assertTrue(own + " and " + old, own > 0 && old > 0);
		scenes.claim("Old name", HASH, ME);
		assertEquals(own + old, scenes.source().profit(me, Period.ALL, scenes.at).getProfit());
		// the card is about the old one alone, and says so
		FirstRunState.Upgrade u = scenes.source().firstRun(me).getMine().get(0);
		assertEquals(old, u.getV1AllTime());
		has(open(), "Old name: Old name", "Its profit", UiFormat.signedGp(old) + "  as in 1.x");
	}

	/** An alt that isn't logged in. */
	@Test
	public void anAltsOldNameOverAllAccounts() throws Exception
	{
		renamed();
		scenes.claim("Pak hem", "7709", "Alt");
		state.setAllAccounts(true);
		has(open(), "Alt, old name: Pak hem", "Its profit");
		openOldName("7709");
		has(shown(), "The 1.x history of Pak hem was added to Alt.");
		assertEquals("7709", state.getAccountId());
		assertFalse(state.isAllAccounts());
		press("Take it out…");
		has(shown(), "Trades taken out");
		press("Take it out");
		assertNull(scenes.runtime().takenOver("7709").join());
	}

	/** A link from a history nobody has an idea about: the account being played, whose page asks. */
	@Test
	public void aLinkWithoutAnAccountGoesToTheOnePlayed() throws Exception
	{
		renamed();
		scenes.claim("Pak hem", "7709", "Alt");
		state.setAllAccounts(true);
		open();
		openOldName(null);
		has(shown(), "Which of these was " + ME + " before?", "[Old name]");
		assertEquals(HASH, state.getAccountId());
	}

	@Test
	public void aDamagedFileIsNamedKeptAndTriedAgain() throws Exception
	{
		scenes.raw(ME, "{\"trades\":[{\"id\":4151,\"h\":{\"sO\":[{\"uuid\":\"5a0c").start();
		scenes.until(ME, State.FAILED);
		scenes.login(HASH, ME);
		scenes.await(() -> scenes.runtime().statusOf(HASH) != null && scenes.runtime().statusOf(HASH).isOpen());
		String t = open();
		has(t, ME + ": 1.x file didn't load", "The file is still there, unchanged.", "[Try again]", "[Get help]");
		hasNot(t, "Your first flip", "history is here");
		// all accounts together say it too
		state.setAllAccounts(true);
		has(open(), ME + ": 1.x file didn't load");
		state.setAllAccounts(false);
		open();

		scenes.file(ME, 200, 2, 0);
		press("Try again");
		scenes.until(ME, State.MIGRATED);
		t = shown();
		has(t, "Your 1.x history is here");
		hasNot(t, "didn't load");
	}

	/** What Linux, macOS and Windows say when a write finds no room (the whole path: tried on a full disk in a container). */
	@Test
	public void aFullDiskIsCalledThat()
	{
		for (String error : new String[]{"No space left on device", "There is not enough space on the disk"})
		{
			assertTrue(FirstRunState.Upgrade.builder().error(error).build().isDiskFull());
		}
		assertFalse(FirstRunState.Upgrade.builder().error("Unterminated string").build().isDiskFull());
		assertFalse(FirstRunState.Upgrade.builder().build().isDiskFull());
	}

	/** 180,000 offers: the bar only goes forward, and it says how much there is. */
	@Test
	public void aBigHistoryShowsHowFarItIs() throws Exception
	{
		found(40_000);
		open();
		scenes.login(HASH, ME);
		double last = 0;
		int seen = 0;
		while (scenes.runtime().statusOf(HASH).getState() != State.MIGRATED)
		{
			FirstRunState.Upgrade u = scenes.source().firstRun(AccountScope.of(HASH)).getMine().get(0);
			if (u.getState() == FirstRunState.Upgrade.State.LOADING && u.getProgress() > 0)
			{
				assertTrue(u.getProgress() + " after " + last, u.getProgress() >= last && u.getProgress() <= 1);
				last = u.getProgress();
				if (seen++ == 0)
				{
					has(shown(), "Loading your 1.x history", ME + ": 40,000 offers since 2022", "Keep playing");
				}
			}
			Thread.sleep(5);
		}
		assertTrue("the progress was seen", seen > 0);
		scenes.until(ME, State.MIGRATED);
		has(shown(), "Your 1.x history is here");
	}

	/** The progress moves between two looks at it: the account's card is there each time. */
	@Test
	public void theCardStaysWhileTheProgressMoves() throws Exception
	{
		scenes.start();
		for (int i = 0; i < 20; i++)
		{
			assertEquals(1, scenes.sourceWhileItMoves(HASH, ME).firstRun(AccountScope.of(HASH)).getMine().size());
		}
	}

	// ---- two clients -------------------------------------------------------------------------------------------

	/** The client that doesn't write used to look like a new user's until the other one had upgraded the account. */
	@Test
	public void aSecondClientSeesTheHistoryTheFirstWillLoad() throws Exception
	{
		found(200);
		scenes.second();
		String t = open();
		has(t, "Your 1.x history is safe", "Log in to " + ME + " to load it.");
		hasNot(t, "Your first flip");

		load(ME, HASH);
		scenes.await(() ->
		{
			scenes.sync();
			return scenes.shown().upgraded(HASH);
		});
		assertEquals("listed once", 1, scenes.source().accounts().size());
		has(shown(), "Your 1.x history is here");
	}

	/** It writes from then on: the file it only listed is upgraded by it. */
	@Test
	public void theSecondClientLoadsItWhenTheFirstCloses() throws Exception
	{
		found(200);
		scenes.second();
		assertNotNull(scenes.shown().statusOf(ME));
		scenes.closeFirst();
		scenes.await(() ->
		{
			scenes.sync();
			return scenes.shown().isWriter() && scenes.shown().statusOf(ME) != null && scenes.shown().statusOf(ME).getFound() != null;
		});
		scenes.shown().onLogin(HASH, ME, scenes.at);
		scenes.await(() -> scenes.shown().upgraded(HASH));
		has(open(), "Your 1.x history is here");
	}

	// ---- the ways to count the past ----------------------------------------------------------------------------

	/** "Start at zero" keeps the old trades in the item's history, and can be taken back. */
	@Test
	public void startingAtZeroKeepsTheOldTradesAndCanBeUndone() throws Exception
	{
		found(400);
		load(ME, HASH);
		AccountScope me = AccountScope.of(HASH);
		long before = scenes.source().profit(me, Period.ALL, scenes.at).getProfit();
		assertTrue(before != 0);
		int trades = scenes.trades(HASH);
		change(MigrationMode.FRESH);
		assertEquals(0, scenes.source().profit(me, Period.ALL, scenes.at).getProfit());
		assertEquals("every old trade is still there", trades, scenes.trades(HASH));
		assertFalse("and in the item's history", scenes.source().item(me, 4151, ItemQuery.builder().period(Period.ALL).offers(true).open(null).build(), scenes.at).getGroups().isEmpty());
		change(MigrationMode.RECALC);
		assertEquals(before, scenes.source().profit(me, Period.ALL, scenes.at).getProfit());
	}

	/** The comparison closed without a choice, also while its figures are still being computed: everything is as before. */
	@Test
	public void closingTheComparisonChangesNothing() throws Exception
	{
		scenes.file(ME, 4_000, 3, 0).start();
		scenes.until(ME, State.WAITING);
		load(ME, HASH);
		assertTrue(scenes.runtime().review(HASH).join());
		scenes.runtime().cancelReview(HASH).join();
		has(open(), "Your 1.x history is here", "[Got it]");
		// what is still being computed doesn't show any more
		for (long until = System.currentTimeMillis() + 1_500; System.currentTimeMillis() < until; Thread.sleep(1))
		{
			assertEquals(State.MIGRATED, scenes.runtime().statusOf(HASH).getState());
		}
		assertTrue(scenes.runtime().review(HASH).join());
		scenes.until(ME, State.REVIEW);
		scenes.runtime().cancelReview(HASH).join();
		assertEquals(State.MIGRATED, scenes.runtime().statusOf(HASH).getState());
		has(open(), "Your 1.x history is here", "[Got it]");
	}

	/** Closed and opened again at once: the second one gets its figures, whatever became of the first. */
	@Test
	public void theComparisonOpenedAgainAtOnceHasItsFigures() throws Exception
	{
		scenes.file(ME, 4_000, 3, 0).start();
		scenes.until(ME, State.WAITING);
		load(ME, HASH);
		for (int i = 0; i < 3; i++)
		{
			assertTrue(scenes.runtime().review(HASH).join());
			scenes.runtime().cancelReview(HASH).join();
		}
		assertTrue(scenes.runtime().review(HASH).join());
		scenes.until(ME, State.REVIEW);
		assertNotNull(scenes.runtime().statusOf(HASH).getPreview());
	}

	private void change(MigrationMode m) throws Exception
	{
		assertTrue(scenes.runtime().review(HASH).join());
		scenes.until(ME, State.REVIEW);
		scenes.runtime().apply(ME + ".json", m, Collections.emptyMap());
		scenes.until(ME, State.CONFIRMED);
	}

	// ---- somebody new ------------------------------------------------------------------------------------------

	@Test
	public void somebodyNewSeesWhatToDoFirst() throws Exception
	{
		scenes.start();
		String t = open();
		has(t, "Your first flip", "Log in to the game", "Grand Exchange");
		hasNot(t, "1.x", "New in 2.0", "Watchlist");
		scenes.login(HASH, ME);
		scenes.await(() -> scenes.runtime().upgraded(HASH));
		live = TradeScenes.fresh(scenes.at);
		has(open(), "Your first flip", "Logged in");
		// the first offer takes its place
		live = TradeScenes.working(scenes.at);
		hasNot(open(), "Your first flip");
	}

	// ---- osrs.cloud --------------------------------------------------------------------------------------------

	@Test
	public void whatIsSentIsSaidOnlyWhenSomethingIs() throws Exception
	{
		found(200);
		load(ME, HASH);
		hasNot(open(), "osrs.cloud");
		scenes.sends = new FirstRunState.Sends(true, true);
		has(open(), "osrs.cloud is on: it gets your trades and GE offers");
		scenes.sends = new FirstRunState.Sends(false, true);
		has(open(), "osrs.cloud is on: it gets your GE offers");
	}

	/** A large history takes seconds to open: its player isn't somebody new meanwhile, nor logged out. */
	@Test
	public void whileTheHistoryOpensItSaysSo() throws Exception
	{
		String[] opening = new String[1];
		scenes.start(() ->
		{
			try
			{
				opening[0] = open();
			}
			catch (Exception e)
			{
				throw new AssertionError(e);
			}
		});
		has(opening[0], "Your history is loading.");
		hasNot(opening[0], "Your first flip", "Log in", "Watchlist");
		String t = open();
		has(t, "Your first flip");
		hasNot(t, "loading");
	}

	@Test
	public void nothingIsSaidBeforeAnythingIsKnown() throws Exception
	{
		assertFalse(FirstRunState.NONE.isNewUser());
		assertNull(FirstRunState.NONE.getSends());
	}
}
