package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.LedgerSnapshot;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.unresolved.Choice;
import com.flippingutilities.v2.unresolved.RecipeIndex;
import com.flippingutilities.v2.unresolved.Suggestion;
import com.flippingutilities.v2.unresolved.UnresolvedService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;
import org.junit.After;
import org.junit.Test;

import static com.flippingutilities.v2.runtime.ItemScenes.HOUR;
import static com.flippingutilities.v2.runtime.ItemScenes.NOVITAS;
import static com.flippingutilities.v2.runtime.ItemScenes.PAK_HEM;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.fail;

/**
 * Accounts that sold each other's units, when one of them is deleted, comes back, or isn't on this PC yet: what is shown is what a
 * calculation from the journals gives, at once, after a restart and in a second client.
 */
public class LinkedAccountGoneTest
{
	private static final String THIRD = "7703";
	private static final int ITEM = 33_001;
	/** After {@link #boughtOnPakHem}, and the same while Pak hem isn't here. */
	private static final String WITH = "{7701 made=630, 7701 misses=19}", WITHOUT = "{7701 made=30, 7701 misses=39}";

	private ItemScenes scenes;
	private UnresolvedService review;

	private void begin() throws Exception
	{
		scenes = ItemScenes.bare();
		openReview();
	}

	@After
	public void end()
	{
		if (scenes != null)
		{
			review.close();
			scenes.close();
			scenes = null;
		}
	}

	private void openReview()
	{
		review = new UnresolvedService(scenes.client.rt.engine(), UnresolvedService.Options.builder().clock(() -> scenes.now.get()).inline(true)
			.recipes(new RecipeIndex(() -> null)).build());
	}

	private void stop() throws Exception
	{
		review.close();
		scenes.close(scenes.client);
	}

	private void start() throws Exception
	{
		scenes.client = scenes.client();
		scenes.awaitUpgraded(scenes.client, "Novitas");
		openReview();
	}

	private void restart() throws Exception
	{
		stop();
		start();
	}

	private static long profit(MultiClientFixture.Client c, String account)
	{
		return c.rt.engine().totals(0, Long.MAX_VALUE, Collections.singleton(account)).join().getTotal().getProfit();
	}

	/** What each account holds, what misses a buy, and its profit. */
	private String shown()
	{
		LedgerSnapshot s = scenes.client.rt.snapshot();
		Map<String, Long> out = new TreeMap<>();
		s.getPositions().forEach((a, m) -> m.forEach((i, p) -> out.merge(a + " holds", p.getHeldQty(), Long::sum)));
		s.getUnresolved().forEach((a, u) -> out.put(a + " misses", u[0]));
		for (String a : new String[]{NOVITAS, PAK_HEM, THIRD})
		{
			out.put(a + " made", profit(scenes.client, a));
		}
		out.values().removeIf(v -> v == 0);
		return out.toString();
	}

	private void move(String from, String trade, long n, String to)
	{
		scenes.client.rt.engine().apply(from, DecisionRecord.builder().id("move" + trade).account(from).type(DecisionType.EDIT).op(DecisionOp.TRANSFER)
			.ref("f:" + trade + ":0").from(0L).to(n).toAccount(to).madeAt(scenes.now.get() - 8 * HOUR).origin(Origin.USER).build(), ITEM).join();
	}

	/** Novitas sold 40 and had bought 1; 20 were bought on Pak hem. */
	private UnresolvedService.Applied boughtOnPakHem()
	{
		scenes.trade(PAK_HEM, ITEM, true, 20, 20, 950, 8 * HOUR);
		scenes.trade(NOVITAS, ITEM, true, 1, 1, 950, 8 * HOUR);
		scenes.trade(NOVITAS, ITEM, false, 40, 40, 1_000, 6 * HOUR);
		review.fullPass();
		Suggestion s = review.suggestions(AccountScope.of(NOVITAS), null).get(0);
		String there = s.getChoices().stream().map(Choice::getId).filter(c -> c.equals("cross-account") || c.startsWith("account:")).findFirst().get();
		return review.accept(s.getKey(), there, null, false, false);
	}

	private void bringBack() throws Exception
	{
		scenes.client.rt.bringBack(scenes.client.rt.deletedAccounts().get(0).getKey()).join();
	}

	private boolean folder(String account)
	{
		return Files.exists(scenes.root.resolve("accounts").resolve(account));
	}

	/** The answer is a record of the deleted account: taking it back would make an empty folder for it, and that blocks "Bring back". */
	@Test
	public void anAnswerIsTakenBackAfterTheOtherAccountWasDeleted() throws Exception
	{
		begin();
		UnresolvedService.Applied a = boughtOnPakHem();
		assertEquals(WITH, shown());
		scenes.client.rt.deleteAccount(PAK_HEM, false).join();
		assertEquals(WITHOUT, shown());
		try
		{
			review.undo(a);
			fail("there is nothing to take it back in");
		}
		catch (UnresolvedService.AnswerException e)
		{
			assertEquals("Couldn't undo (its account isn't here any more, bring it back first). Nothing was changed", e.getMessage());
		}
		assertFalse("no folder for a deleted account", folder(PAK_HEM));
		assertEquals(WITHOUT, shown());
		bringBack();
		assertEquals(WITH, shown());
		review.undo(a);
		assertEquals("{7701 made=30, 7701 misses=39, 7702 holds=20}", shown());
	}

	/** RuneLite dies after the folder went, or came back, and before the other account was calculated: the next start does it. */
	@Test
	public void itDiedBeforeTheOtherAccountWasCalculated() throws Exception
	{
		begin();
		boughtOnPakHem();
		stop();
		Path folder = scenes.root.resolve("accounts").resolve(PAK_HEM), aside = scenes.root.resolve("aside");
		Files.move(folder, aside);
		start();
		assertEquals("gone", WITHOUT, shown());
		assertFalse(folder(PAK_HEM));
		stop();
		Files.move(aside, folder);
		start();
		assertEquals("back", WITH, shown());
		restart();
		assertEquals(WITH, shown());
	}

	/** Another client that is open shows the same, without a restart. */
	@Test
	public void aSecondClientSeesTheDeleteAndTheReturn() throws Exception
	{
		begin();
		MultiClientFixture.Client two = scenes.client();
		scenes.awaitUpgraded(two, "Novitas");
		scenes.awaitUpgraded(two, "Pak hem");
		boughtOnPakHem();
		MultiClientFixture.await("answered", () -> profit(two, NOVITAS) == 630);
		scenes.client.rt.deleteAccount(PAK_HEM, false).join();
		MultiClientFixture.await("deleted", () -> profit(two, NOVITAS) == 30);
		bringBack();
		MultiClientFixture.await("back", () -> profit(two, NOVITAS) == 630);
		assertEquals(WITH, shown());
	}

	/** Units moved to an account that is deleted aren't shown as held by it, whether it was calculated since or not. */
	@Test
	public void unitsMovedToADeletedAccount() throws Exception
	{
		begin();
		move(NOVITAS, scenes.trade(NOVITAS, ITEM, true, 30, 30, 900, 9 * HOUR), 20, PAK_HEM);
		scenes.trade(PAK_HEM, ITEM, false, 12, 12, 1_000, 6 * HOUR);
		scenes.trade(NOVITAS, ITEM, false, 5, 5, 1_000, 5 * HOUR);
		String before = shown();
		assertEquals("{7701 holds=5, 7701 made=400, 7702 holds=8, 7702 made=960}", before);
		scenes.client.rt.deleteAccount(PAK_HEM, false).join();
		String gone = "{7701 holds=5, 7701 made=400}";
		assertEquals(gone, shown());
		restart();
		assertEquals("after a restart", gone, shown());
		scenes.client.rt.engine().rebuild(NOVITAS).join();
		assertEquals("calculated again", gone, shown());
		bringBack();
		assertEquals("back", before, shown());
		restart();
		assertEquals("back, after a restart", before, shown());
	}

	/** Units moved to an account that isn't on this PC yet: it comes with a 1.x file, or logs in for the first time, and sells them. */
	@Test
	public void unitsMovedToAnAccountThatIsNewHere() throws Exception
	{
		for (boolean file : new boolean[]{true, false})
		{
			String how = "with a file " + file;
			begin();
			move(NOVITAS, scenes.trade(NOVITAS, ITEM, true, 30, 30, 900, 9 * HOUR), 20, THIRD);
			assertEquals(how, "{7701 holds=10}", shown());
			assertFalse(how, folder(THIRD));
			if (file)
			{
				stop();
				scenes.account("Third", THIRD);
				start();
				scenes.awaitUpgraded(scenes.client, "Third");
			}
			else
			{
				restart();
				scenes.client.rt.onLogin(THIRD, "Third", scenes.now.get());
				MultiClientFixture.await("a new history", () -> scenes.client.rt.upgraded(THIRD));
				scenes.client.rt.onLogout(THIRD);
				scenes.settle();
			}
			scenes.trade(THIRD, ITEM, false, 12, 12, 1_000, 3 * HOUR);
			String sold = "{7701 holds=10, 7703 holds=8, 7703 made=960}";
			assertEquals(how, sold, shown());
			restart();
			assertEquals(how + ", after a restart", sold, shown());
			scenes.client.rt.engine().rebuild(NOVITAS).join();
			assertEquals(how + ", calculated again", sold, shown());
			end();
		}
	}
}
