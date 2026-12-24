package com.flippingutilities.v2.runtime;

import com.flippingutilities.SlowTests;
import com.flippingutilities.v2.ledger.LedgerException;
import com.flippingutilities.v2.ledger.PeriodTotals;
import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.GroupRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.storage.export.CsvExporter;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.HistoryKind;
import com.flippingutilities.v2.ui.model.ItemPageSnapshot;
import com.flippingutilities.v2.ui.model.ItemQuery;
import com.flippingutilities.v2.ui.model.Period;
import com.flippingutilities.v2.unresolved.Choice;
import com.flippingutilities.v2.unresolved.RecipeIndex;
import com.flippingutilities.v2.unresolved.Suggestion;
import com.flippingutilities.v2.unresolved.UnresolvedService;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.junit.Test;
import org.junit.experimental.categories.Category;

import static com.flippingutilities.v2.runtime.ItemScenes.DAY;
import static com.flippingutilities.v2.runtime.ItemScenes.HOUR;
import static com.flippingutilities.v2.runtime.ItemScenes.NOVITAS;
import static com.flippingutilities.v2.runtime.ItemScenes.PAK_HEM;
import static org.junit.Assert.assertEquals;

/**
 * Two accounts that sell each other's units: a flip is written in the journal of the account it follows from, and what voids it can
 * be in the other's. Whatever is answered, taken back and moved, the item page, the Profit tab, the spreadsheet and To review say
 * the same units and profit, also after a restart and after everything is calculated again.
 */
public class AcrossAccountsTest
{
	private static final String[] ACCOUNTS = {NOVITAS, PAK_HEM};
	private static final int[] ITEMS = {33_001, 33_002};

	private ItemScenes scenes;
	private UnresolvedService review;
	private StringBuilder log;

	/** An answer or a move that can be taken back. */
	private interface Undo
	{
		void run();
	}

	@Test
	public void everythingSaysTheSame() throws Exception
	{
		play(Long.getLong("v2.across.from", 1), Integer.getInteger("v2.across.seeds", 3), 12);
	}

	@Test
	@Category(SlowTests.class)
	public void everythingSaysTheSameInLongPlay() throws Exception
	{
		play(Long.getLong("v2.across.from", 100), Integer.getInteger("v2.across.seeds", 12), 40);
	}

	/** "Bought on Alt", then something that writes Alt's part again: the flip is in Alt's journal, and what voids it in this account's. */
	@Test
	public void aFlipWrittenInTheOtherAccountsJournalCountsOnce() throws Exception
	{
		for (int how = 0; how < 4; how++)
		{
			begin("way " + how);
			try
			{
				int item = ITEMS[0];
				scenes.trade(NOVITAS, item, true, 10, 10, 900, 9 * HOUR);
				scenes.trade(PAK_HEM, item, true, 20, 20, 950, 8 * HOUR);
				scenes.trade(NOVITAS, item, false, 40, 40, 1_000, 6 * HOUR);
				agree(ACCOUNTS);
				Suggestion s = review.suggestions(AccountScope.of(NOVITAS), null).get(0);
				UnresolvedService.Applied a = review.accept(s.getKey(), onAlt(s), null, false, false);
				agree(ACCOUNTS);
				assertEquals("10 of its own and 20 of the other account's", 30, sold(NOVITAS, item, null, null)[0]);
				assertEquals("Alt sold nothing", 0, sold(PAK_HEM, item, null, null)[0]);
				if (how < 2)
				{
					scenes.trade(NOVITAS, item, true, 5, 5, 880, 7 * HOUR);
					agree(ACCOUNTS);
					assertEquals(35, sold(NOVITAS, item, null, null)[0]);
				}
				if (how == 0)
				{
					reopen();
					agree(ACCOUNTS);
				}
				if (how == 2)
				{
					review.accept(review.suggestions(AccountScope.of(NOVITAS), null).get(0).getKey(), "cost", "870", false, false);
					agree(ACCOUNTS);
					assertEquals(40, sold(NOVITAS, item, null, null)[0]);
					continue;
				}
				review.undo(a);
				agree(ACCOUNTS);
				assertEquals(how < 2 ? 15 : 10, sold(NOVITAS, item, null, null)[0]);
				assertEquals("asked about what has no buy", how < 2 ? 25 : 30, asked(NOVITAS, item));
				reopen();
				agree(ACCOUNTS);
				scenes.client.rt.engine().rebuild(NOVITAS).join();
				agree(ACCOUNTS);
			}
			finally
			{
				end();
			}
		}
	}

	/** While the account's own folder is made again, its flips in the other account's journal follow from nothing. */
	@Test
	public void theAccountsOwnFolderIsMadeAgain() throws Exception
	{
		begin("own folder");
		try
		{
			int item = ITEMS[0];
			scenes.trade(PAK_HEM, item, true, 20, 20, 950, 8 * HOUR);
			scenes.trade(NOVITAS, item, true, 1, 1, 950, 8 * HOUR);
			scenes.trade(NOVITAS, item, false, 40, 40, 1_000, 6 * HOUR);
			agree(ACCOUNTS);
			Suggestion s = review.suggestions(AccountScope.of(NOVITAS), null).get(0);
			review.accept(s.getKey(), onAlt(s), null, false, false);
			scenes.trade(PAK_HEM, item, true, 5, 5, 940, 9 * HOUR);
			agree(ACCOUNTS);
			for (int i = 0; i < 2; i++)
			{
				fromItsFile(NOVITAS);
				agree(ACCOUNTS);
				assertEquals(21, sold(NOVITAS, item, null, null)[0]);
			}
		}
		finally
		{
			end();
		}
	}

	/** The other account's folder is made again from its 1.x file, or deleted: what of this account was written there goes with it. */
	@Test
	public void theOtherAccountsFolderGoesAway() throws Exception
	{
		for (int how = 0; how < 4; how++)
		{
			begin("way " + how);
			try
			{
				int item = ITEMS[0];
				scenes.trade(PAK_HEM, item, true, 20, 20, 950, 8 * HOUR);
				scenes.trade(NOVITAS, item, true, 1, 1, 950, 8 * HOUR);
				scenes.trade(NOVITAS, item, false, 40, 40, 1_000, 6 * HOUR);
				agree(ACCOUNTS);
				Suggestion s = review.suggestions(AccountScope.of(NOVITAS), null).get(0);
				UnresolvedService.Applied a = review.accept(s.getKey(), onAlt(s), null, false, false);
				agree(ACCOUNTS);
				if (how % 2 == 1)
				{
					review.undo(a);
					agree(ACCOUNTS);
				}
				if (how < 2)
				{
					fromItsFile(PAK_HEM);
				}
				else
				{
					scenes.client.rt.deleteAccount(PAK_HEM, false).join();
				}
				log.append(" gone: ");
				agree(how < 2 ? ACCOUNTS : new String[]{NOVITAS});
				if (how >= 2)
				{
					assertEquals("what was bought there is asked about again", 39, asked(NOVITAS, item));
					bringBack();
					log.append(" back: ");
					agree(ACCOUNTS);
				}
				reopen();
				agree(ACCOUNTS);
				assertEquals("20 of the other account, unless that was taken back", how % 2 == 0 ? 21 : 1, sold(NOVITAS, item, null, null)[0]);
			}
			finally
			{
				end();
			}
		}
	}

	/**
	 * Units were moved to an account ("Bought on Main") that was deleted since, and starts anew at its next login: they are still
	 * moved to it, and its first sale is of those. The same in one session, after a restart, and calculated again.
	 */
	@Test
	public void anAccountThatStartsAnewHasWhatWasMovedToIt() throws Exception
	{
		for (int how = 0; how < 3; how++)
		{
			begin("way " + how);
			try
			{
				int item = ITEMS[0];
				scenes.trade(NOVITAS, item, true, 20, 20, 950, 8 * HOUR);
				scenes.trade(PAK_HEM, item, true, 1, 1, 940, 9 * HOUR);
				scenes.trade(PAK_HEM, item, false, 21, 21, 1_000, 6 * HOUR);
				agree(ACCOUNTS);
				Suggestion s = review.suggestions(AccountScope.of(PAK_HEM), null).get(0);
				review.accept(s.getKey(), onAlt(s), null, false, false);
				agree(ACCOUNTS);
				assertEquals(21, sold(PAK_HEM, item, null, null)[0]);
				scenes.v1MayChange(scenes.root.resolve("Pak hem.json"));
				scenes.client.rt.deleteAccount(PAK_HEM, true).join();
				agree(NOVITAS);
				if (how > 0)
				{
					restarted();
					agree(NOVITAS);
				}
				if (how == 2)
				{
					// (what the engine kept of it is read, not made again)
					restarted();
				}
				scenes.client.rt.onLogin(PAK_HEM, "Pak hem", scenes.now.get());
				MultiClientFixture.await("a new history", () -> scenes.client.rt.upgraded(PAK_HEM));
				scenes.client.rt.onLogout(PAK_HEM);
				scenes.settle();
				agree(ACCOUNTS);
				scenes.trade(PAK_HEM, item, false, 15, 15, 1_100, HOUR);
				for (int i = 0; i < 3; i++)
				{
					log.append(new String[]{" at once", " after a restart", " calculated again"}[i]);
					agree(ACCOUNTS);
					assertEquals(log.toString(), 15, sold(PAK_HEM, item, null, null)[0]);
					assertEquals(log.toString(), 0, asked(PAK_HEM, item));
					if (i == 0)
					{
						restarted();
					}
					else
					{
						scenes.client.rt.engine().rebuild(PAK_HEM).join();
					}
				}
			}
			finally
			{
				end();
			}
		}
	}

	private void play(long from, int seeds, int steps) throws Exception
	{
		for (long seed = from; seed < from + seeds; seed++)
		{
			begin("seed " + seed);
			try
			{
				Random rnd = new Random(seed);
				List<Undo> undos = new ArrayList<>();
				List<Object[]> buys = new ArrayList<>();
				int ids = 0;
				for (int item : ITEMS)
				{
					// (what an account never bought isn't asked about: it is made or found)
					scenes.trade(NOVITAS, item, true, 1, 1, 800, 210 * DAY);
					scenes.trade(PAK_HEM, item, true, 1, 1, 800, 209 * DAY);
				}
				for (int step = 0; step < steps; step++)
				{
					scenes.now.addAndGet(1000);
					String account = ACCOUNTS[rnd.nextInt(2)];
					String other = account.equals(NOVITAS) ? PAK_HEM : NOVITAS;
					int item = ITEMS[rnd.nextInt(ITEMS.length)];
					int what = step < 4 ? 0 : rnd.nextInt(20);
					log.append("\n").append(step).append(' ');
					if (what < 8)
					{
						// (a sale mostly later than the buys; a buy can come late)
						boolean buy = rnd.nextInt(5) < 2;
						int n = 1 + rnd.nextInt(40);
						long ago = rnd.nextInt(buy ? 200 : 150) * DAY + (1 + rnd.nextInt(20)) * HOUR;
						String id = scenes.trade(account, item, buy, n, n, buy ? 880 + rnd.nextInt(80) : 1_000 + rnd.nextInt(40), ago);
						log.append(account).append(buy ? " buys " : " sells ").append(n).append(" of ").append(item).append(", ").append(ago / DAY).append(" days ago");
						if (buy)
						{
							buys.add(new Object[]{account, item, id, n});
						}
					}
					else if (what < 13)
					{
						List<Suggestion> all = new ArrayList<>(review.suggestions(AccountScope.ALL, null));
						all.removeIf(s -> s.getChoices().stream().noneMatch(c -> c.getId().equals("cost")));
						if (all.isEmpty())
						{
							continue;
						}
						Suggestion s = all.get(rnd.nextInt(all.size()));
						String alt = onAlt(s);
						String choice = alt != null && rnd.nextInt(3) > 0 ? alt : "cost";
						log.append("answers ").append(s.getAccount()).append(' ').append(s.getItemId()).append(" x").append(s.getUncovered()).append(": ").append(choice);
						UnresolvedService.Applied[] a = {null};
						if (tried(() -> a[0] = review.accept(s.getKey(), choice, choice.equals("cost") ? "870" : null, false, false)))
						{
							undos.add(() -> review.undo(a[0]));
						}
					}
					else if (what < 15)
					{
						if (undos.isEmpty())
						{
							continue;
						}
						int i = rnd.nextInt(undos.size());
						log.append("takes back ").append(i);
						tried(undos.remove(i));
					}
					else if (what < 17)
					{
						if (buys.isEmpty())
						{
							continue;
						}
						Object[] b = buys.get(rnd.nextInt(buys.size()));
						String to = b[0].equals(NOVITAS) ? PAK_HEM : NOVITAS;
						DecisionRecord move = DecisionRecord.builder().id("move" + ids++).account((String) b[0]).type(DecisionType.EDIT).op(DecisionOp.TRANSFER)
							.ref("f:" + b[2] + ":0").from(0L).to((long) 1 + rnd.nextInt((Integer) b[3])).toAccount(to).madeAt(scenes.now.get()).origin(Origin.USER).build();
						log.append("moves ").append(move.getTo()).append(" of ").append(b[1]).append(" from ").append(b[0]);
						if (tried(() -> scenes.client.rt.engine().apply((String) b[0], move, (Integer) b[1]).join()))
						{
							undos.add(() -> scenes.client.rt.engine().apply((String) b[0], move.toBuilder().revertedAt(scenes.now.get()).build(), (Integer) b[1]).join());
						}
					}
					else if (what == 17)
					{
						boolean together = rnd.nextBoolean();
						log.append(together ? "shares" : "no longer shares").append(" its units");
						GroupRecord.GroupRecordBuilder g = GroupRecord.builder().id("g1").name("g").member(account).modifiedAt(scenes.now.get());
						scenes.client.rt.engine().append(account, Collections.singletonList(together ? g.member(other).build() : g.build())).join();
					}
					else if (what == 18)
					{
						log.append("restart");
						reopen();
					}
					else if (rnd.nextInt(3) == 0)
					{
						log.append("made again from its 1.x file: ").append(account);
						fromItsFile(account);
					}
					else if (rnd.nextInt(3) == 0)
					{
						log.append("deletes ").append(account);
						scenes.client.rt.deleteAccount(account, false).join();
						agree(other);
						log.append(" and brings it back");
						bringBack();
					}
					else if (rnd.nextInt(3) == 0 && !scenes.client.rt.automaticBackups(account).isEmpty())
					{
						// (what was recorded since is gone, and with it what the choices taken back later name)
						log.append("restores ").append(account);
						scenes.client.rt.restoreFrom(account, scenes.client.rt.automaticBackups(account).get(0).getFile()).join();
						undos.clear();
						buys.clear();
					}
					else
					{
						log.append("calculates ").append(account).append(" again");
						scenes.client.rt.engine().rebuild(account).join();
					}
					agree(ACCOUNTS);
				}
				reopen();
				agree(ACCOUNTS);
				for (String account : ACCOUNTS)
				{
					scenes.client.rt.engine().rebuild(account).join();
					agree(ACCOUNTS);
				}
			}
			catch (Exception e)
			{
				throw new AssertionError(log + " => " + e, e);
			}
			finally
			{
				end();
			}
		}
	}

	/**
	 * Units that were sold can't be moved, nor those a later sale would take once some before them are moved: such a choice is
	 * refused, and changes nothing.
	 */
	private boolean tried(Undo what)
	{
		try
		{
			what.run();
			return true;
		}
		catch (java.util.concurrent.CompletionException | UnresolvedService.AnswerException e)
		{
			if (!(e.getCause() instanceof LedgerException) && !String.valueOf(e.getMessage()).endsWith("are not open"))
			{
				throw e;
			}
			log.append(" (refused)");
			return false;
		}
	}

	private void begin(String name) throws Exception
	{
		log = new StringBuilder(name);
		scenes = ItemScenes.bare();
		openReview();
	}

	private void openReview()
	{
		review = new UnresolvedService(scenes.client.rt.engine(), UnresolvedService.Options.builder().clock(() -> scenes.now.get()).inline(true)
			.recipes(new RecipeIndex(() -> null)).build());
	}

	private void end()
	{
		review.close();
		scenes.close();
	}

	private void reopen() throws Exception
	{
		review.close();
		scenes.close(scenes.client);
		scenes.client = scenes.client();
		scenes.awaitUpgraded(scenes.client, "Novitas");
		scenes.awaitUpgraded(scenes.client, "Pak hem");
		openReview();
	}

	/** The client starts again, whichever accounts there are. */
	private void restarted() throws Exception
	{
		review.close();
		scenes.close(scenes.client);
		scenes.client = scenes.client();
		scenes.client.rt.ready().join();
		scenes.settle();
		openReview();
	}

	/** "Calculate again": the folder is made again of the 1.x file and what was recorded since. */
	private void fromItsFile(String account) throws Exception
	{
		scenes.client.rt.rebuild(account, MigrationMode.RECALC, null, null).join();
		scenes.awaitUpgraded(scenes.client, account.equals(NOVITAS) ? "Novitas" : "Pak hem");
	}

	private void bringBack() throws Exception
	{
		scenes.client.rt.bringBack(scenes.client.rt.deletedAccounts().get(0).getKey()).join();
	}

	private static String onAlt(Suggestion s)
	{
		return s.getChoices().stream().map(Choice::getId).filter(c -> c.equals("cross-account") || c.startsWith("account:")).findFirst().orElse(null);
	}

	private long asked(String account, int item)
	{
		return review.suggestions(AccountScope.of(account), null).stream().filter(s -> s.getItemId() == item).mapToLong(Suggestion::getUncovered).sum();
	}

	private void agree(String... accounts) throws Exception
	{
		review.fullPass();
		Set<String> rows = new HashSet<>();
		for (String account : accounts)
		{
			long without = 0;
			for (int item : ITEMS)
			{
				String of = log + "\n=> " + account + ", item " + item + ": ";
				PeriodTotals.Row tab = scenes.client.rt.engine().totals(0, Long.MAX_VALUE, Collections.singleton(account)).join().getByItem()
					.getOrDefault(item, PeriodTotals.Row.NONE);
				long[] file = sold(account, item, null, null);
				ItemPageSnapshot page = scenes.source().item(AccountScope.of(account), item, ItemQuery.all(Period.ALL), scenes.now.get());
				long units = page.entries().stream().filter(e -> e.getKind() == HistoryKind.FLIP).mapToLong(e -> e.getQty()).sum();
				long missing = page.entries().stream().filter(e -> e.getKind() == HistoryKind.MISSING_BUY).mapToLong(e -> e.getQty()).sum();
				assertEquals(of + "the page's profit is the Profit tab's", tab.getProfit(), page.getMade() == null ? 0 : page.getMade());
				assertEquals(of + "the spreadsheet's profit is the Profit tab's", tab.getProfit(), file[1]);
				assertEquals(of + "the page has the units the spreadsheet has", file[0], units);
				assertEquals(of + "To review asks about what the page has no buy for", missing, asked(account, item));
				without += missing;
				// a range that starts and ends inside old months reads the journals again
				long from = scenes.now.get() - 160 * DAY, to = scenes.now.get() - 100 * DAY;
				assertEquals(of + "an old range", scenes.client.rt.engine().totals(from, to, Collections.singleton(account)).join().getByItem()
					.getOrDefault(item, PeriodTotals.Row.NONE).getProfit(), sold(account, item, from, to)[1]);
			}
			long[] none = scenes.client.rt.snapshot().getUnresolved().get(account);
			assertEquals(log + "\n=> " + account + ": units without a buy", none == null ? 0 : none[0], without);
			for (String row : csv(account, null, null))
			{
				assertEquals(log + "\n=> every row is the account's own", account, row.split(",", -1)[0]);
				assertEquals(log + "\n=> in one of the files only", true, rows.add(row.split(",", -1)[1]));
			}
		}
		long from = scenes.now.get() - 160 * DAY, to = scenes.now.get() - 100 * DAY;
		long both = 0;
		for (String account : accounts)
		{
			both += scenes.client.rt.engine().totals(from, to, Collections.singleton(account)).join().getTotal().getProfit();
		}
		assertEquals(log + "\n=> an old range of all accounts", both, scenes.client.rt.engine().totals(from, to, null).join().getTotal().getProfit());
	}

	/** Units sold with a profit and that profit, as the account's spreadsheet of flips says. */
	private long[] sold(String account, int item, Long from, Long to) throws Exception
	{
		long units = 0, profit = 0;
		for (String row : csv(account, from, to))
		{
			String[] c = row.split(",", -1);
			if (c[4].equals("" + item))
			{
				units += c[2].equals("transfer") || c[2].equals("writeoff") ? 0 : Long.parseLong(c[6]);
				profit += c[11].isEmpty() ? 0 : Long.parseLong(c[11]);
			}
		}
		return new long[]{units, profit};
	}

	private List<String> csv(String account, Long from, Long to) throws Exception
	{
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		scenes.client.rt.exportCsv(account, CsvExporter.Kind.TRANSACTIONS, from, to, null, out).join();
		List<String> rows = new ArrayList<>(java.util.Arrays.asList(out.toString("UTF-8").split("\r\n")));
		rows.remove(0);
		return rows;
	}
}
