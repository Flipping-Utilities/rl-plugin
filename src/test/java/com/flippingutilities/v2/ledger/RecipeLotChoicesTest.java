package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.RecipeNode;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.model.WriteoffMode;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;
import static com.flippingutilities.v2.ledger.EngineReviewRegressionTest.A;
import static com.flippingutilities.v2.ledger.EngineReviewRegressionTest.B;
import static com.flippingutilities.v2.ledger.EngineReviewRegressionTest.H;
import static com.flippingutilities.v2.ledger.EngineReviewRegressionTest.T;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

/**
 * What the player says about the units a recipe made ("Bought on another account", "I used these", "I'm keeping these") stays when the
 * recipe is made again: an earlier purchase that arrives late, an order left out, the recipe taken back and chosen again.
 */
public class RecipeLotChoicesTest
{
	private static final int SET = 12960, PIECE_1 = 1155, PIECE_2 = 1117, PIECE_3 = 1075;

	private final InMemoryLedgerStore store = new InMemoryLedgerStore();
	private final AtomicLong clock = new AtomicLong(T + 4 * H);
	private final LedgerEngine e = EngineKit.engine(store, clock, Ledger.DAY_MS);
	private final Map<String, TradeRecord> trades = new TreeMap<>();

	public RecipeLotChoicesTest()
	{
		e.open().join();
	}

	private void trade(String account, String id, int item, boolean buy, long qty, long each, long at)
	{
		TradeRecord t = TradeRecord.builder().id(id).account(account).itemId(item).buy(buy).slot(1).totalQty(qty).filledQty(qty).spent(qty * each)
			.state(TradeState.COMPLETE).createdAt(at - 500).updatedAt(at).source("plugin").build();
		trades.put(id, t);
		e.append(account, Arrays.asList(t, FillRecord.builder().tradeId(id).seq(0).account(account).itemId(item).buy(buy).qty(qty)
			.spent(qty * each).atMin(at).atMax(at).quality(Quality.LIVE).build())).join();
		clock.addAndGet(1_000);
	}

	/** An order the player leaves out, or counts again. */
	private void leftOut(String id, boolean out)
	{
		TradeRecord t = trades.get(id).toBuilder().excluded(out).modifiedAt(clock.get()).build();
		e.append(t.getAccount(), Collections.singletonList(t)).join();
		clock.addAndGet(1_000);
	}

	private DecisionRecord takeApart(String id, String sale, long qty)
	{
		return choice(id, DecisionOp.RECIPE, "f:" + sale + ":0", 0, qty).tree(RecipeNode.builder().itemId(PIECE_1).qty(qty)
			.child(RecipeNode.builder().itemId(SET).qty(qty).build()).weight(700_000)
			.coProduct(new RecipeNode.CoProduct(PIECE_2, qty, "m:" + id + ".co0", 300_000))
			.coProduct(new RecipeNode.CoProduct(PIECE_3, qty, "m:" + id + ".co1", 100_000)).build()).build();
	}

	private DecisionRecord.DecisionRecordBuilder choice(String id, DecisionOp op, String ref, long from, long to)
	{
		return DecisionRecord.builder().id(id).account(B).type(DecisionType.EDIT).op(op).ref(ref).from(from).to(to).madeAt(clock.get())
			.modifiedAt(clock.get()).origin(Origin.USER);
	}

	private void apply(DecisionRecord d)
	{
		e.apply(d.getAccount(), d).join();
		clock.addAndGet(1_000);
	}

	private DecisionRecord undone(DecisionRecord d)
	{
		return d.toBuilder().revertedAt(clock.get()).modifiedAt(clock.get()).build();
	}

	private DecisionRecord again(DecisionRecord d)
	{
		return d.toBuilder().revertedAt(null).modifiedAt(clock.get()).build();
	}

	private List<String> results() throws Exception
	{
		return EngineKit.signatures(EngineKit.journaled(store).values());
	}

	private String held()
	{
		StringBuilder b = new StringBuilder();
		for (String a : new String[]{A, B})
		{
			new TreeMap<>(e.snapshot().getPositions().getOrDefault(a, Collections.emptyMap())).values().forEach(p -> b.append(a.equals(A) ? "A " : "B ")
				.append(p.getItemId()).append(' ').append(p.getHeldQty()).append(" for ").append(p.getCostTotal()).append(' ')
				.append(new TreeMap<>(p.getByPool())).append('\n'));
		}
		return b.toString();
	}

	private long made(TxKind kind) throws Exception
	{
		return EngineKit.journaled(store).values().stream().filter(x -> x.getType() == kind).count();
	}

	/** Nothing to repair, and an engine that calculates everything from the choices and trades says the same. */
	private void same(String what) throws Exception
	{
		List<String> live = results();
		String held = held();
		LedgerEngine fresh = EngineKit.engine(EngineKit.withoutDerived(store), clock, Ledger.DAY_MS);
		fresh.open().join();
		assertEquals(what + ": calculated anew", live, results());
		fresh.close();
		e.rebuild(B).join();
		assertEquals(what + ": calculated again", live, results());
		assertEquals(what, held, held());
	}

	private DecisionRecord aSetTakenApart() throws Exception
	{
		trade(B, "set", SET, true, 1, 1_000_000, T + 2 * H);
		trade(B, "piece", PIECE_1, false, 1, 700_000, T + 3 * H);
		DecisionRecord d = takeApart("R", "piece", 1);
		apply(d);
		clock.addAndGet(H);
		return d;
	}

	private DecisionRecord about(String what)
	{
		String lot = "m:R.co0";
		switch (what)
		{
			case "another account":
				return choice("D", DecisionOp.TRANSFER, lot, 0, 1).toAccount(A).build();
			case "used":
				return choice("D", DecisionOp.WRITEOFF, lot, 0, 1).writeoffMode(WriteoffMode.LOSS).build();
			default:
				return choice("D", DecisionOp.MOVE, lot, 0, 1).pool(Pool.MERCH).build();
		}
	}

	@Test
	public void theChoiceStaysWhenTheRecipeIsMadeAgain() throws Exception
	{
		for (String what : new String[]{"another account", "used", "keeping"})
		{
			RecipeLotChoicesTest t = new RecipeLotChoicesTest();
			DecisionRecord recipe = t.aSetTakenApart();
			t.apply(t.about(what));
			String was = t.held();
			List<String> results = t.results();
			t.trade(A, "sale", PIECE_2, false, 1, 400_000, t.clock.get());
			boolean sold = what.equals("another account");
			assertEquals(what, sold ? 1 : 0, t.made(TxKind.FLIP));
			results = sold ? t.results() : results;

			t.trade(B, "cheap", SET, true, 1, 600_000, T + H);
			t.same(what + ", a purchase before it");
			assertEquals(what + ": the piece costs less", sold ? 1 : 0, t.made(TxKind.FLIP));
			assertEquals(what, what.equals("used") ? 1 : 0, t.made(TxKind.WRITEOFF));
			assertNotEquals(what, results, t.results());

			t.leftOut("cheap", true);
			t.same(what + ", and that one left out");
			assertEquals(what, results, t.results());

			t.apply(t.undone(recipe));
			t.same(what + ", the recipe taken back");
			assertEquals(what, 0, t.made(TxKind.FLIP) + t.made(TxKind.WRITEOFF) + t.made(TxKind.TRANSFER));

			t.apply(t.again(recipe));
			t.same(what + ", chosen again");
			assertEquals(what, results, t.results());
			if (!sold)
			{
				assertEquals(what, was, t.held().replaceAll("A .*\n", ""));
			}
		}
	}

	/** The piece Alt sold on is moved twice, and used in the end. */
	@Test
	public void choicesAboutMovedUnits() throws Exception
	{
		DecisionRecord recipe = aSetTakenApart();
		apply(about("another account"));
		apply(choice("back", DecisionOp.TRANSFER, "m:D.in", 0, 1).account(A).toAccount(B).build());
		apply(choice("used", DecisionOp.WRITEOFF, "m:back.in", 0, 1).writeoffMode(WriteoffMode.LOSS).build());
		List<String> was = results();
		assertEquals(1, made(TxKind.WRITEOFF));
		apply(undone(recipe));
		same("taken back");
		assertEquals(0, made(TxKind.WRITEOFF));
		apply(again(recipe));
		same("chosen again");
		assertEquals(was, results());
	}

	/** The sale of the piece came before the set was taken apart, and the units are moved to a moment before it. */
	@Test
	public void movedToASaleBeforeTheRecipe() throws Exception
	{
		trade(B, "set", SET, true, 1, 1_000_000, T + H);
		trade(A, "sale", PIECE_2, false, 1, 400_000, T + 2 * H);
		trade(A, "sale2", PIECE_2, false, 1, 500_000, T + 3 * H);
		trade(B, "piece", PIECE_1, false, 1, 700_000, T + 4 * H);
		DecisionRecord recipe = takeApart("R", "piece", 1);
		apply(recipe);
		apply(about("another account").toBuilder().madeAt(T + 2 * H - 1).build());
		same("moved");
		assertEquals(1, made(TxKind.FLIP));
		List<String> was = results();
		trade(B, "cheap", SET, true, 1, 600_000, T);
		same("a purchase before it");
		assertEquals(1, made(TxKind.FLIP));
		leftOut("cheap", true);
		assertEquals(was, results());
		apply(undone(recipe));
		apply(again(recipe));
		same("chosen again");
		assertEquals(was, results());
	}

	/** Random trades, recipes and choices about what they made; every step equals a calculation from the start. */
	@Test
	public void randomChoicesAboutLots() throws Exception
	{
		Integer given = Integer.getInteger("v2.lots.seed");
		int runs = Integer.getInteger("v2.lots.runs", 60);
		for (int seed = given != null ? given : 1; seed <= (given != null ? given : runs); seed++)
		{
			StringBuilder story = new StringBuilder("-Dv2.lots.seed=" + seed);
			try
			{
				new RecipeLotChoicesTest().random(new Random(seed), story);
			}
			catch (Exception | AssertionError x)
			{
				throw new AssertionError(story + "\n" + x.getMessage(), x);
			}
		}
	}

	private void random(Random rnd, StringBuilder story) throws Exception
	{
		List<DecisionRecord> all = new ArrayList<>();
		List<String> sales = new ArrayList<>();
		List<String> buys = new ArrayList<>();
		Map<String, Long> lots = new TreeMap<>();
		int[] pieces = {PIECE_2, PIECE_3};
		for (int step = 0; step < 24; step++)
		{
			clock.addAndGet(60_000 * (1 + rnd.nextInt(30)));
			String id = "s" + step;
			int what = step < 3 ? step % 2 * 2 : rnd.nextInt(14);
			story.append('\n').append(step).append(": ");
			if (what < 2)
			{
				long at = clock.get() - rnd.nextInt(3) * H;
				long n = 1 + rnd.nextInt(4), each = 900_000 + 10_000 * rnd.nextInt(20);
				story.append("buys ").append(n).append(" sets at ").append(each).append(", ").append((clock.get() - at) / H).append(" h ago");
				trade(B, id, SET, true, n, each, at);
				buys.add(id);
			}
			else if (what < 4)
			{
				long n = 1 + rnd.nextInt(3);
				story.append("sells ").append(n).append(" of piece 1");
				trade(B, id, PIECE_1, false, n, 700_000, clock.get());
				sales.add(id + " " + n);
			}
			else if (what < 6 && !sales.isEmpty())
			{
				String[] sale = sales.remove(rnd.nextInt(sales.size())).split(" ");
				long n = Long.parseLong(sale[1]);
				story.append("made from sets: ").append(sale[0]);
				DecisionRecord d = takeApart(id, sale[0], n);
				if (chosen(d, story))
				{
					all.add(d);
					lots.put("m:" + id + ".co0", n);
					lots.put("m:" + id + ".co1", n);
				}
			}
			else if (what < 9 && !lots.isEmpty())
			{
				String lot = new ArrayList<>(lots.keySet()).get(rnd.nextInt(lots.size()));
				long from = rnd.nextInt(lots.get(lot).intValue()), to = from + 1 + rnd.nextInt((int) (lots.get(lot) - from));
				DecisionRecord.DecisionRecordBuilder b = choice(id, DecisionOp.WRITEOFF, lot, from, to);
				DecisionRecord d = rnd.nextInt(3) == 0 ? b.writeoffMode(WriteoffMode.LOSS).build()
					: rnd.nextInt(3) == 0 ? b.op(DecisionOp.MOVE).pool(Pool.MERCH).build() : b.op(DecisionOp.TRANSFER).toAccount(A).build();
				if (d.getOp() == DecisionOp.TRANSFER && rnd.nextInt(3) == 0)
				{
					// (to a sale from before, as the answer to that one does)
					long earlier = rnd.nextInt(4 * (int) H);
					d = d.toBuilder().madeAt(d.getMadeAt() - earlier).build();
					story.append(earlier / 60_000).append(" min ago: ");
				}
				story.append(d.getOp()).append(' ').append(lot).append(' ').append(from).append('-').append(to);
				if (chosen(d, story))
				{
					all.add(d);
				}
			}
			else if (what < 11)
			{
				String who = rnd.nextBoolean() ? A : B;
				int item = pieces[rnd.nextInt(2)];
				long n = 1 + rnd.nextInt(3);
				long at = clock.get() - rnd.nextInt(2) * H;
				story.append(who.equals(A) ? "Main" : "Alt").append(" sells ").append(n).append(" of ").append(item).append(", ").append((clock.get() - at) / H).append(" h ago");
				trade(who, id, item, false, n, 300_000, at);
			}
			else if (what < 12 && !buys.isEmpty())
			{
				String buy = buys.get(rnd.nextInt(buys.size()));
				boolean out = !trades.get(buy).isExcluded();
				story.append(out ? "leaves out " : "counts again ").append(buy);
				leftOut(buy, out);
				trades.put(buy, trades.get(buy).toBuilder().excluded(out).build());
			}
			else if (!all.isEmpty())
			{
				int i = rnd.nextInt(all.size());
				DecisionRecord d = all.get(i);
				DecisionRecord n = d.getRevertedAt() == null ? undone(d) : again(d);
				story.append(d.getRevertedAt() == null ? "takes back " : "chooses again ").append(d.getId());
				if (chosen(n, story))
				{
					all.set(i, n);
				}
			}
			same("step " + step);
		}
	}

	private boolean chosen(DecisionRecord d, StringBuilder story)
	{
		try
		{
			apply(d);
			return true;
		}
		catch (CompletionException x)
		{
			story.append(" (refused: ").append(x.getCause() == null ? x.getMessage() : x.getCause().getMessage()).append(')');
			return false;
		}
	}

	/**
	 * A recipe made from named purchases, and another choice about one unit in the middle of the sale: the units on both sides are made from
	 * the named purchases still, and the ones they don't need are in stock again.
	 */
	@Test
	public void aChoiceAboutSomeUnitsFreesTheirPurchases() throws Exception
	{
		trade(B, "named", PIECE_1, true, 8, 1_000, T);
		trade(B, "other", PIECE_1, true, 4, 3_000, T + 1_000);
		trade(B, "sale", SET, false, 3, 10_000, T + H);
		apply(madeFrom("whole", "named", 0, 3));
		assertEquals(3 * (10_000 - 200) - 6 * 1_000, profit());
		assertEquals(2 + 4, units(PIECE_1));
		DecisionRecord own = madeFrom("own", "other", 1, 2);
		apply(own);
		assertEquals(3 * (10_000 - 200) - 4 * 1_000 - 2 * 3_000, profit());
		assertEquals(4 + 2, units(PIECE_1));
		assertEquals(4 * 1_000 + 2 * 3_000, e.snapshot().position(B, PIECE_1).getCostTotal());
		same("one unit made from another purchase");
		apply(undone(own));
		assertEquals(3 * (10_000 - 200) - 6 * 1_000, profit());
		same("undone");
		apply(choice("taken", DecisionOp.SWAP_REGULAR, "f:sale:0", 2, 3).build());
		assertEquals(4 + 4, units(PIECE_1));
		same("one unit without a recipe");
	}

	private DecisionRecord madeFrom(String id, String purchase, long from, long to)
	{
		return choice(id, DecisionOp.RECIPE, "f:sale:0", from, to).refs(Collections.singletonList("f:" + purchase + ":0")).tree(RecipeNode.builder().itemId(SET)
			.qty(to - from).child(RecipeNode.builder().itemId(PIECE_1).qty(2 * (to - from)).leg(0).build()).build()).pinned(true).build();
	}

	private long profit() throws Exception
	{
		return EngineKit.journaled(store).values().stream().mapToLong(x -> x.getProfit() == null ? 0 : x.getProfit()).sum();
	}

	private long units(int item)
	{
		return e.snapshot().position(B, item).getHeldQty();
	}
}
