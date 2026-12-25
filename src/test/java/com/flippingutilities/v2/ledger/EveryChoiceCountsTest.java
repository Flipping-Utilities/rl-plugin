package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.ProducedMode;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.RecipeNode;
import com.flippingutilities.v2.model.RecordValidator;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.WriteoffMode;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * No choice of the player gets lost without a word: one whose units are free has its result, or is listed as not counted. That is
 * looked up in the lines themselves ({@link Game#lost}), and not only compared with a recalculation, which would lose the same one.
 */
public class EveryChoiceCountsTest
{
	private static final String A = "1000000000000000001", B = "1000000000000000002";
	private static final long MINUTE = 60_000, HOUR = 60 * MINUTE;

	@Before
	public void checkEveryUndo()
	{
		LedgerUndo.check = true;
	}

	@After
	public void noMore()
	{
		LedgerUndo.check = false;
	}

	/** Refuses the results that the files refuse. */
	private static final class Files extends InMemoryLedgerStore
	{
		@Override
		public synchronized List<StoredRecord> append(String account, List<StoredRecord> batch)
		{
			batch.stream().map(StoredRecord::getRecord).filter(r -> r instanceof TransactionRecord).forEach(RecordValidator::requireValid);
			return super.append(account, batch);
		}
	}

	/** One profile, played by hand or at random. */
	private static final class Game
	{
		final Files store = new Files();
		final AtomicLong clock = new AtomicLong(1_797_000_000_000L);
		LedgerEngine e = open(store);
		final Map<String, TradeRecord> trades = new LinkedHashMap<>();
		final List<FillRecord> buys = new ArrayList<>(), sales = new ArrayList<>();
		final Map<String, DecisionRecord> choices = new LinkedHashMap<>();
		int ids;

		LedgerEngine open(LedgerStore s)
		{
			LedgerEngine x = EngineKit.engine(s, clock, Ledger.DAY_MS);
			x.open().join();
			return x;
		}

		long tick()
		{
			return clock.addAndGet(MINUTE);
		}

		/** @param at when it traded: it is recorded now */
		String trade(int item, boolean buy, long qty, long each, long at)
		{
			String id = (buy ? "b" : "s") + ids++;
			TradeRecord t = TradeRecord.builder().id(id).account(A).itemId(item).buy(buy).totalQty(qty).filledQty(qty).spent(qty * each)
				.state(TradeState.COMPLETE).createdAt(at - 1000).updatedAt(at).build();
			FillRecord f = FillRecord.builder().tradeId(id).seq(0).account(A).itemId(item).buy(buy).qty(qty).spent(qty * each).atMin(at).atMax(at)
				.quality(Quality.LIVE).build();
			e.append(A, Arrays.asList(t, f)).join();
			trades.put(id, t);
			(buy ? buys : sales).add(f);
			return id;
		}

		String buy(int item, long qty)
		{
			return trade(item, true, qty, 100, tick());
		}

		String sell(int item, long qty)
		{
			return trade(item, false, qty, 130, tick());
		}

		DecisionRecord.DecisionRecordBuilder choice(DecisionOp op)
		{
			long at = tick();
			return DecisionRecord.builder().id("d" + ids++).account(A).type(DecisionType.EDIT).op(op).madeAt(at).modifiedAt(at).origin(Origin.USER);
		}

		DecisionRecord on(DecisionOp op, String ref, long from, long to)
		{
			int item = Refs.isFill(ref) ? trades.get(Refs.id(ref)).getItemId()
				: e.hotLedger().openLots().stream().filter(o -> o.ref.equals(ref)).findFirst().get().itemId;
			DecisionRecord.DecisionRecordBuilder d = choice(op).itemId(item).ref(ref).from(from).to(to);
			return op == DecisionOp.WRITEOFF ? d.writeoffMode(WriteoffMode.LOSS).build() : op == DecisionOp.TRANSFER ? d.toAccount(B).build()
				: op == DecisionOp.PRODUCED ? d.producedMode(ProducedMode.ZERO).build() : d.build();
		}

		/** Units {@code [from, to)} of a sale, each made of one of every part. */
		DecisionRecord recipe(String sale, long from, long to, int... parts)
		{
			RecipeNode.RecipeNodeBuilder tree = RecipeNode.builder().itemId(trades.get(sale).getItemId()).qty(to - from);
			for (int p : parts)
			{
				tree.child(RecipeNode.builder().itemId(p).qty(to - from).build());
			}
			return choice(DecisionOp.RECIPE).ref("f:" + sale + ":0").from(from).to(to).tree(tree.build()).build();
		}

		DecisionRecord hide(String trade)
		{
			return choice(DecisionOp.DELETE_TRADE).tradeId(trade).build();
		}

		/** False when it is refused. */
		boolean apply(DecisionRecord... ds)
		{
			int[] items = Arrays.stream(ds).filter(d -> d.getTradeId() != null).mapToInt(d -> trades.get(d.getTradeId()).getItemId()).distinct().toArray();
			try
			{
				if (ds.length == 1)
				{
					e.apply(A, ds[0], items).join();
				}
				else
				{
					e.applyAll(A, Arrays.asList(ds), items).join();
				}
			}
			catch (CompletionException | LedgerException x)
			{
				if (!(x instanceof LedgerException) && !(x.getCause() instanceof LedgerException))
				{
					throw x;
				}
				return false;
			}
			Arrays.stream(ds).forEach(d -> choices.put(d.getId(), d));
			return true;
		}

		void undo(DecisionRecord d)
		{
			long at = tick();
			assertTrue(apply(d.toBuilder().revertedAt(at).modifiedAt(at).build()));
		}

		Set<String> listed()
		{
			Set<String> out = new TreeSet<>();
			e.snapshot().getNotApplied().keySet().forEach(d -> out.add(d.getId()));
			return out;
		}

		/** Everything adds up, here and in a client that has the lines only. */
		void check(String when) throws Exception
		{
			assertEquals(when, Collections.emptyList(), lost(e));
			String now = view(e, store);
			InMemoryLedgerStore copy = new Files();
			for (String a : store.accounts())
			{
				List<StoredRecord> all = new ArrayList<>();
				store.loadAll(a, all::add);
				copy.append(a, all);
			}
			LedgerEngine anew = open(copy);
			assertEquals(when + ": calculated from the lines", now, view(anew, copy));
		}

		private static String view(LedgerEngine e, LedgerStore store) throws Exception
		{
			Set<String> listed = new TreeSet<>();
			e.snapshot().getNotApplied().keySet().forEach(d -> listed.add(d.getId()));
			return String.join("\n", EngineKit.signatures(EngineKit.journaled(store).values())) + "\n" + EngineKit.lots(e.hotLedger().openLots())
				+ "\nnot counted " + listed;
		}

		/** The choices in force that have no result, although their units are free, and that nothing says so about. */
		List<String> lost(LedgerEngine e) throws Exception
		{
			Set<String> listed = listed(), hidden = new HashSet<>();
			List<DecisionRecord> inForce = new ArrayList<>(choices.values());
			inForce.sort(Comparator.comparing(DecisionRecord::getModifiedAt)); // (stable: one command in its order)
			inForce.removeIf(d -> !d.isActive());
			for (DecisionRecord d : inForce)
			{
				if (d.getOp() == DecisionOp.DELETE_TRADE)
				{
					hidden.add(d.getTradeId());
				}
				else if (d.getOp() == DecisionOp.INCLUDE_TRADE)
				{
					hidden.remove(d.getTradeId());
				}
			}
			inForce.removeIf(d -> listed.contains(d.getId()));
			Collection<TransactionRecord> results = EngineKit.journaled(store).values();
			List<Ledger.OpenUnits> open = e.hotLedger().openLots();
			List<String> out = new ArrayList<>();
			for (DecisionRecord d : inForce)
			{
				if (d.getOp() == DecisionOp.WRITEOFF || d.getOp() == DecisionOp.TRANSFER)
				{
					open.stream().filter(o -> o.ref.equals(d.getRef()) && o.from < d.getTo() && o.to > d.getFrom())
						.forEach(o -> out.add(d.getId() + " " + d.getOp() + ": still open " + o));
				}
				if (d.getOp() != DecisionOp.RECIPE && d.getOp() != DecisionOp.SWAP_REVERSE && d.getOp() != DecisionOp.PRODUCED
					|| hidden.contains(Refs.id(d.getRef())))
				{
					continue;
				}
				long sold = sales.stream().filter(f -> f.ref().equals(d.getRef())).findFirst().get().getAtMax();
				for (long u = d.getFrom(); u < d.getTo(); u++)
				{
					long unit = u;
					if (inForce.stream().filter(x -> d.getRef().equals(x.getRef()) && x.getFrom() <= unit && x.getTo() > unit)
						.reduce((a, b) -> b).get() != d)
					{
						continue; // a later choice has it
					}
					String by = results.stream().filter(x -> x.getOutputs().stream().anyMatch(l -> has(l, d.getRef(), unit)))
						.map(x -> String.valueOf(x.getProvenance())).findFirst().orElse(null);
					// (what a recipe of a later sale makes comes too late for it)
					boolean canBe = d.getOp() != DecisionOp.RECIPE || d.getTree().getChildren().stream().anyMatch(c -> open.stream().anyMatch(o ->
						o.itemId == c.getItemId() && o.account.equals(A) && o.pool == Pool.FLIP && o.availableAt < sold && Refs.isFill(o.ref)));
					// (the next purchase closes a sale that waits for one: by a rule, for the choice)
					if (canBe && (by == null || !by.startsWith("decision:") && (d.getOp() != DecisionOp.SWAP_REVERSE || !by.equals(Ledger.PV_SHORT))))
					{
						out.add(d.getId() + " " + d.getOp() + " of " + d.getRef() + " unit " + u + ": " + by);
						break;
					}
				}
			}
			return out;
		}

		private static boolean has(Leg l, String ref, long unit)
		{
			return l.getRef().equals(ref) && l.getFrom() <= unit && l.getTo() > unit;
		}
	}

	private static final int PART = 101, EARLY = 102, LATE = 103, OTHER = 104;

	/** A recipe that can't be made any more leaves the other sales' results alone, also those it would have moved. */
	@Test
	public void aRecipeThatCannotBeMadeLeavesTheOthersAlone() throws Exception
	{
		Game g = new Game();
		g.buy(PART, 1);
		String hidden = g.sell(PART, 1), early = g.sell(EARLY, 1);
		g.buy(PART, 1);
		String late = g.sell(LATE, 1);
		DecisionRecord hide = g.hide(hidden);
		g.apply(hide);
		assertTrue(g.apply(g.recipe(late, 0, 1, PART)));
		DecisionRecord second = g.recipe(early, 0, 1, PART);
		assertTrue(g.apply(second));
		g.check("both are made");
		g.undo(hide);
		assertEquals("the hidden sale has its purchase again", Collections.singleton(second.getId()), g.listed());
		assertTrue("the late one keeps its own", EngineKit.journaled(g.store).values().stream()
			.anyMatch(x -> x.getOutputs().stream().anyMatch(l -> l.getRef().equals("f:" + late + ":0")) && x.getProfit() != null));
		g.check("one waits");
	}

	/** Units written off that were given to a recipe once: they are free of it when another answer replaced it, or its sale is hidden. */
	@Test
	public void aWriteOffCountsWhenTheOldRecipeOfASaleDoesNot() throws Exception
	{
		Game g = new Game();
		g.buy(OTHER, 1);
		String lot = g.buy(PART, 7), sale = g.sell(LATE, 2);
		DecisionRecord first = g.recipe(sale, 0, 2, PART);
		assertTrue(g.apply(first.toBuilder().ref(first.getRef()).refs(Collections.singletonList("f:" + lot + ":0"))
			.tree(RecipeNode.builder().itemId(LATE).qty(2).child(RecipeNode.builder().itemId(PART).qty(5).leg(0).build()).build()).build()));
		assertTrue(g.apply(g.recipe(sale, 0, 2, OTHER)));
		assertTrue(g.apply(g.on(DecisionOp.WRITEOFF, "f:" + lot + ":0", 0, 5)));
		g.check("written off");
		g.apply(g.hide(sale));
		g.check("the sale is hidden");
	}

	/** A lot that a recipe makes is made again whenever its sale is calculated again: what was written off of it stays written off. */
	@Test
	public void aWriteOffOfALotThatIsMadeAgain() throws Exception
	{
		for (DecisionOp op : new DecisionOp[]{DecisionOp.WRITEOFF, DecisionOp.TRANSFER})
		{
			Game g = new Game();
			g.buy(PART, 3);
			String sale = g.sell(LATE, 3);
			DecisionRecord d = g.recipe(sale, 0, 3, PART);
			assertTrue(g.apply(d.toBuilder().tree(d.getTree().toBuilder().weight(3).coProduct(new RecipeNode.CoProduct(OTHER, 3, "m:lot", 2)).build())
				.build()));
			assertTrue(g.apply(g.on(op, "m:lot", 0, 1)));
			g.sell(OTHER, 1);
			g.check(op + ": one gone, one sold");
			g.apply(g.choice(DecisionOp.INCLUDE_TRADE).tradeId(sale).build());
			g.check(op + ": its sale was calculated again");
		}
	}

	/** Two answers for one sale, one after the other, are two answers also when everything is calculated again. */
	@Test
	public void answersForOneSaleOneAfterTheOther() throws Exception
	{
		Game g = new Game();
		g.buy(PART, 1);
		String sale = g.sell(LATE, 3);
		assertTrue(g.apply(g.recipe(sale, 0, 1, PART)));
		boolean second = g.apply(g.recipe(sale, 1, 3, PART));
		g.check("the second is " + (second ? "taken" : "refused"));
		g.buy(PART, 5);
		g.check("more parts");
	}

	/** A recipe split in two, whose part has nothing left over of what its ingredient's batch made. */
	@Test
	public void aPartWithNothingLeftOver() throws Exception
	{
		Game g = new Game();
		String lot = g.buy(PART, 2), sale = g.sell(LATE, 2);
		DecisionRecord d = g.recipe(sale, 0, 2, PART);
		assertTrue(g.apply(d.toBuilder().refs(Collections.singletonList("f:" + lot + ":0")).tree(RecipeNode.builder().itemId(LATE).qty(2)
			.child(RecipeNode.builder().itemId(EARLY).qty(1).produced(2).otherCost(5).leftover("m:rest").build())
			.child(RecipeNode.builder().itemId(PART).qty(2).leg(0).build()).build()).build()));
		assertTrue(g.apply(g.on(DecisionOp.SWAP_REVERSE, "f:" + sale + ":0", 0, 1)));
		g.check("split");
	}

	/** A result that the files refuse is left out: the profile opens, and everything else in it is there and goes on. */
	@Test
	public void aResultThatCannotBeWritten() throws Exception
	{
		Game g = new Game();
		g.buy(PART, 2);
		String sale = g.sell(LATE, 1);
		DecisionRecord d = g.recipe(sale, 0, 1, PART);
		// (it says that a part makes two, and not where the other one goes: no page can make this)
		assertTrue(g.apply(d.toBuilder().tree(RecipeNode.builder().itemId(LATE).qty(1).child(RecipeNode.builder().itemId(EARLY).qty(1).produced(2)
			.child(RecipeNode.builder().itemId(PART).qty(1).build()).build()).build()).build()));
		assertEquals(0, EngineKit.journaled(g.store).size());
		g.buy(OTHER, 1);
		g.sell(OTHER, 1);
		assertEquals(1, EngineKit.journaled(g.store).size());
		LedgerEngine again = g.open(g.store);
		again.append(A, Collections.singletonList(g.trades.get(sale).toBuilder().note("goes on").build())).join();
		assertEquals(1, EngineKit.journaled(g.store).size());
	}

	/**
	 * Random play, mostly choices that get in each other's way. {@code -Dv2.choices.from}, {@code -Dv2.choices.runs}: other histories.
	 */
	@Test
	public void everyChoiceCountsOrIsListed() throws Exception
	{
		int from = Integer.getInteger("v2.choices.from", 1), runs = Integer.getInteger("v2.choices.runs", 40);
		Map<String, Integer> seen = new HashMap<>();
		for (int seed = from; seed < from + runs; seed++)
		{
			Random r = new Random(seed);
			Game g = new Game();
			StringBuilder log = new StringBuilder("seed " + seed);
			try
			{
				for (int i = 0; i < 60; i++)
				{
					step(g, r, i, log);
					g.check(log.toString());
					seen.merge(g.listed().isEmpty() ? "none waits" : "waits", 1, Integer::sum);
				}
			}
			catch (RuntimeException x)
			{
				throw new AssertionError(log.toString(), x);
			}
		}
		assertTrue("choices waited: " + seen, seen.getOrDefault("waits", 0) > runs);
	}

	private static final int[] ITEMS = {101, 102, 103, 104};

	private static void step(Game g, Random r, int i, StringBuilder log)
	{
		int roll = i < 14 ? 0 : r.nextInt(100);
		g.clock.addAndGet(r.nextInt((int) (3 * HOUR)));
		if (roll < 30)
		{
			int item = ITEMS[r.nextInt(ITEMS.length)];
			boolean buy = r.nextInt(100) < 55;
			long qty = 1 + r.nextInt(3), late = r.nextInt(6) == 0 ? r.nextInt((int) (20 * HOUR)) : 0;
			log.append("; ").append(g.trade(item, buy, qty, 90 + r.nextInt(40), g.tick() - late)).append(' ').append(item).append('x').append(qty)
				.append(late > 0 ? " late" : "");
			return;
		}
		if (roll < 34)
		{
			log.append("; restart");
			g.e.flush().join();
			g.e = g.open(g.store);
			return;
		}
		List<DecisionRecord> made = new ArrayList<>(g.choices.values());
		if (roll < 58 && !made.isEmpty())
		{
			// taken back, or put back again
			DecisionRecord d = made.get(made.size() - 1 - r.nextInt(Math.min(8, made.size())));
			long at = g.tick();
			boolean done = g.apply(d.toBuilder().revertedAt(d.isActive() ? at : null).modifiedAt(at).build());
			log.append("; ").append(d.getId()).append(d.isActive() ? " undone" : " again").append(done ? "" : " refused");
			return;
		}
		List<DecisionRecord> ds = new ArrayList<>();
		Set<String> on = new HashSet<>();
		for (int n = r.nextInt(4) == 0 ? 2 : 1; n > 0; n--)
		{
			DecisionRecord d = random(g, r);
			if (d != null && on.add(d.getRef() + d.getTradeId()))
			{
				ds.add(ds.isEmpty() ? d : d.toBuilder().madeAt(ds.get(0).getMadeAt()).modifiedAt(ds.get(0).getModifiedAt()).build());
			}
		}
		if (!ds.isEmpty())
		{
			boolean done = g.apply(ds.toArray(new DecisionRecord[0]));
			ds.forEach(d -> log.append("; ").append(d.getId()).append(' ').append(d.getOp()).append(' ')
				.append(d.getRef() == null ? d.getTradeId() : d.getRef() + "[" + d.getFrom() + "," + d.getTo() + ")")
				.append(d.getTree() == null ? "" : " of " + parts(d)).append(done ? "" : " refused"));
		}
	}

	private static List<String> parts(DecisionRecord d)
	{
		List<String> out = new ArrayList<>();
		d.getTree().getChildren().forEach(c -> out.add(c.getItemId() + "x" + c.getQty()));
		d.getTree().getCoProducts().forEach(c -> out.add("and makes " + c.getItemId() + "x" + c.getQty()));
		return out;
	}

	private static DecisionRecord random(Game g, Random r)
	{
		int kind = r.nextInt(10);
		if (kind < 2)
		{
			List<FillRecord> of = r.nextBoolean() ? g.sales : g.buys;
			return of.isEmpty() ? null : g.hide(of.get(r.nextInt(of.size())).getTradeId());
		}
		List<Ledger.OpenUnits> open = new ArrayList<>(g.e.hotLedger().openLots());
		open.removeIf(o -> !o.account.equals(A));
		open.sort(Comparator.comparing(o -> o.ref + o.from));
		if (kind < 5)
		{
			if (open.isEmpty())
			{
				return null;
			}
			Ledger.OpenUnits o = open.get(r.nextInt(open.size()));
			return g.on(kind == 2 ? DecisionOp.TRANSFER : DecisionOp.WRITEOFF, o.ref, o.from, o.from + 1 + r.nextInt((int) (o.to - o.from)));
		}
		if (g.sales.isEmpty())
		{
			return null;
		}
		FillRecord sale = g.sales.get(g.sales.size() - 1 - r.nextInt(Math.min(6, g.sales.size())));
		if (kind == 5)
		{
			return g.on(r.nextBoolean() ? DecisionOp.SWAP_REVERSE : DecisionOp.PRODUCED, sale.ref(), 0, 1);
		}
		int[] parts = Arrays.stream(ITEMS).filter(x -> x != sale.getItemId() && r.nextInt(3) == 0).toArray();
		if (parts.length == 0)
		{
			return null;
		}
		DecisionRecord d = g.recipe(sale.getTradeId(), 0, r.nextInt(3) > 0 ? sale.getQty() : 1, parts);
		int co = Arrays.stream(ITEMS).filter(x -> x != sale.getItemId() && Arrays.stream(parts).noneMatch(p -> p == x)).findFirst().orElse(0);
		return r.nextInt(3) > 0 || co == 0 ? d : d.toBuilder().tree(d.getTree().toBuilder().weight(3)
			.coProduct(new RecipeNode.CoProduct(co, d.getTo(), "m:" + d.getId() + ".co", 2)).build()).build();
	}
}
