package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.ledger.RecipeCatalog.CoProduct;
import com.flippingutilities.v2.ledger.RecipeCatalog.Component;
import com.flippingutilities.v2.ledger.RecipeCatalog.Template;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.RecordValidator;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * A sale of something the player made, recorded in parts (an order that sells for hours): whatever the parts, and whenever the
 * player says how it was made, it ends like the same sale recorded in one go.
 */
public class RecipePartsTest
{
	private static final String A = "1000000000000000001";
	/** An hour before a month ends (UTC): the sales go on into the next one. */
	private static final long T = 1_798_758_000_000L;
	private static final long H = 3_600_000L;
	private static final int PRODUCT = 1000, IN = 2000, CO = 3000;

	/** A recipe, what its ingredients were bought for, and a sale. */
	private static final class Case
	{
		Template recipe;
		/** Per component: {units, spent} of each buy, oldest first. */
		final List<List<long[]>> buys = new ArrayList<>();
		long each;
		/** Units of the product bought before (they are sold first), and what they cost. */
		long stock;
	}

	private static final class End
	{
		long profit;
		long tax;
		long unknown;
		long missing;
		long recipeUnits;
		/** Units held and what they cost: the product, then the other items. */
		long productHeld;
		long productCost;
		long othersHeld;
		long othersCost;
		int results;

		String amounts()
		{
			return "tax=" + tax + " unknown=" + unknown + " missing=" + missing + " made=" + recipeUnits + " product=" + productHeld + " others=" + othersHeld;
		}

		@Override
		public String toString()
		{
			return amounts() + " profit=" + profit + " productCost=" + productCost + " othersCost=" + othersCost + " results=" + results;
		}
	}

	private static final class Played
	{
		final InMemoryLedgerStore store = new InMemoryLedgerStore();
		final AtomicLong clock = new AtomicLong(T - 48 * H);
		final Case c;
		final long[] parts;
		final Random reopen;
		LedgerEngine e = EngineKit.engine(store, clock, Ledger.DAY_MS);
		int decisions;

		Played(Case c, long[] parts, Random reopen)
		{
			this.c = c;
			this.parts = parts;
			this.reopen = reopen;
			e.open().join();
			long at = T - 47 * H;
			for (int i = 0; i < c.buys.size(); i++)
			{
				int n = 0;
				for (long[] b : c.buys.get(i))
				{
					at += 60_000;
					order("b" + i + "x" + n++, IN + i, true, b[0], b[1], b[0], b[1], 0, at, at, true);
				}
			}
			if (c.stock > 0)
			{
				order("stock", PRODUCT, true, c.stock, c.stock * 777, c.stock, c.stock * 777, 0, at + 60_000, at + 60_000, true);
			}
		}

		private void order(String id, int item, boolean buy, long qty, long spent, long filled, long all, int seq, long placed, long at,
			boolean done)
		{
			clock.set(Math.max(clock.get(), at));
			e.append(A, Arrays.<LedgerRecord>asList(
				TradeRecord.builder().id(id).account(A).itemId(item).buy(buy).totalQty(done ? filled : 1_000_000).filledQty(filled).spent(all)
					.state(done ? TradeState.COMPLETE : TradeState.ACTIVE).createdAt(placed - 1000).updatedAt(at).build(),
				FillRecord.builder().tradeId(id).seq(seq).account(A).itemId(item).buy(buy).qty(qty).spent(spent).atMin(at).atMax(at)
					.quality(Quality.LIVE).build())).join();
			if (reopen != null && reopen.nextInt(4) == 0)
			{
				e.flush().join();
				e = EngineKit.engine(store, clock, Ledger.DAY_MS);
				e.open().join();
			}
		}

		long total()
		{
			return Arrays.stream(parts).sum();
		}

		/** The parts {@code [from, to)} sell, the last at the same time whatever the parts. */
		void sell(int from, int to)
		{
			long filled = Arrays.stream(parts, 0, from).sum();
			for (int i = from; i < to; i++)
			{
				filled += parts[i];
				long at = T + 6 * H - (parts.length - 1 - i) * 1_300_000L;
				order("sale", PRODUCT, false, parts[i], parts[i] * c.each, filled, filled * c.each, i, T, at, i == parts.length - 1);
			}
		}

		/** The player says how the parts so far were made: a decision for each run of units without a purchase, as every screen makes them. */
		void answer(int to)
		{
			clock.addAndGet(1000);
			List<DecisionRecord> ds = new ArrayList<>();
			long stock = c.stock;
			for (int i = 0; i < to; i++)
			{
				long own = Math.min(stock, parts[i]);
				stock -= own;
				if (own < parts[i])
				{
					ds.add(RecipeCatalog.decision("d" + ++decisions, A, c.recipe, "f:sale:" + i, own, parts[i], clock.get()));
				}
			}
			e.applyAll(A, ds, PRODUCT).join();
		}

		void undo(int to)
		{
			clock.addAndGet(1000);
			List<DecisionRecord> ds = new ArrayList<>();
			long stock = c.stock;
			decisions = 0;
			for (int i = 0; i < to; i++)
			{
				long own = Math.min(stock, parts[i]);
				stock -= own;
				if (own < parts[i])
				{
					ds.add(RecipeCatalog.decision("d" + ++decisions, A, c.recipe, "f:sale:" + i, own, parts[i], clock.get()).toBuilder()
						.revertedAt(clock.get()).build());
				}
			}
			e.applyAll(A, ds, PRODUCT).join();
		}

		End end() throws Exception
		{
			End out = new End();
			Map<String, TransactionRecord> xs = EngineKit.journaled(store);
			for (TransactionRecord x : xs.values())
			{
				assertEquals(x.toString(), Collections.emptyList(), RecordValidator.problems(x));
				out.results++;
				out.tax += x.getTax();
				out.unknown += x.getProfit() == null ? x.outputQty() : 0;
				out.profit += x.getProfit() == null ? 0 : x.getProfit();
				out.recipeUnits += x.getType() == TxKind.RECIPE ? x.outputQty() : 0;
			}
			for (Ledger.OpenUnits u : e.hotLedger().openLots())
			{
				if (u.itemId == PRODUCT)
				{
					out.productHeld += u.qty();
					out.productCost += u.value() == null ? 0 : u.value();
				}
				else
				{
					out.othersHeld += u.qty();
					out.othersCost += u.value() == null ? 0 : u.value();
				}
			}
			out.missing = EngineKit.unresolvedQty(rebuilt(xs));
			return out;
		}

		/** The same from the journal alone, as another PC or a repair makes it: nothing to correct. */
		private Ledger rebuilt(Map<String, TransactionRecord> xs) throws Exception
		{
			Map<String, Long> lots = EngineKit.lots(e.hotLedger().openLots());
			List<String> was = EngineKit.signatures(xs.values());
			e.flush().join();
			LedgerEngine again = EngineKit.engine(EngineKit.withoutDerived(store), clock, Ledger.DAY_MS);
			again.open().join();
			assertEquals("repairs", 0, again.stats.repairs);
			assertEquals(was, EngineKit.signatures(EngineKit.journaled(store).values()));
			assertEquals(lots, EngineKit.lots(again.hotLedger().openLots()));
			Ledger plain = new Ledger(Ledger.DAY_MS, IdSource.sequential("p"), PriceSource.NONE);
			for (String a : store.accounts())
			{
				store.loadAll(a, s ->
				{
					if (s.getRecord() instanceof TradeRecord || s.getRecord() instanceof FillRecord || s.getRecord() instanceof DecisionRecord)
					{
						plain.apply(a, s.getRecord(), s.getArrivedAt());
					}
				});
			}
			assertEquals(was, EngineKit.signatures(plain.transactions()));
			return plain;
		}
	}

	private static Template template(long makes, long otherCost, long... components)
	{
		List<Component> in = new ArrayList<>();
		for (int i = 0; i < components.length; i++)
		{
			in.add(new Component(IN + i, components[i]));
		}
		return new Template("r", PRODUCT, makes, in, otherCost);
	}

	private static Case decant()
	{
		Case c = new Case();
		c.recipe = template(3, 0, 4);
		c.buys.add(Arrays.asList(new long[]{30, 30 * 5_901}, new long[]{50, 50 * 6_103}, new long[]{60, 60 * 5_555}));
		c.each = 9_000;
		return c;
	}

	private static End once(Case c, long units) throws Exception
	{
		Played p = new Played(c, new long[]{units}, null);
		p.sell(0, 1);
		p.answer(1);
		return p.end();
	}

	/** Answered when {@code answered} of the parts had sold. */
	private static End inParts(Case c, int answered, Random reopen, long... parts) throws Exception
	{
		Played p = new Played(c, parts, reopen);
		p.sell(0, answered);
		p.answer(answered);
		p.sell(answered, parts.length);
		return p.end();
	}

	/**
	 * The same units, tax and stock. The gp too, but for the rounding of units that share a batch: at most {@code rounding} gp more
	 * or less of the cost stays with the units left over, so nothing is lost.
	 */
	private static void same(String what, End once, End parts, long rounding)
	{
		what += "\n once:  " + once + "\n parts: " + parts;
		assertEquals(what, once.amounts(), parts.amounts());
		assertEquals(what, once.profit - once.productCost - once.othersCost, parts.profit - parts.productCost - parts.othersCost);
		assertTrue(what, Math.abs(once.profit - parts.profit) <= rounding);
		assertTrue(what, Math.abs(once.productCost - parts.productCost) <= rounding);
	}

	@Test
	public void aDecantSoldInParts() throws Exception
	{
		Case c = decant();
		End once = once(c, 75);
		assertEquals(0, once.productHeld);
		same("after the sale", once, inParts(c, 4, null, 10, 13, 20, 32), 0);
		same("after the first part", once, inParts(c, 1, null, 10, 13, 20, 32), 0);
		same("during the sale", once, inParts(c, 2, null, 10, 13, 20, 32), 0);
	}

	/** An order cancelled partway: what sold is all there is, and one batch leaves units over. */
	@Test
	public void unitsLeftOverCarryTheirOwnBatch() throws Exception
	{
		Case c = decant();
		End once = once(c, 76);
		assertEquals(2, once.productHeld);
		assertEquals("2 of 3 from 4 of the last buy", 4 * 5_555 - 4 * 5_555 / 3, once.productCost);
		same("cut inside batches", once, inParts(c, 1, null, 1, 1, 1, 40, 33), 1);
		same("cut inside the last batch", once(c, 77), inParts(c, 3, null, 74, 1, 1, 1), 1);
		same("fewer units than a batch", once(c, 2), inParts(c, 1, null, 1, 1), 1);
	}

	/** Not enough bought to make all of it: what there was enough for has a known profit, however it was recorded. */
	@Test
	public void ingredientsForPartOfTheSale() throws Exception
	{
		Case c = decant();
		c.buys.set(0, Collections.singletonList(new long[]{90, 90 * 6_000}));
		End once = once(c, 75);
		assertEquals("22 batches: 66 units; the 2 left make a guess of no known cost", 9, once.unknown);
		assertEquals(66 * (9_000 - 180) - 88 * 6_000, once.profit);
		End parts = inParts(c, 5, null, 10, 13, 20, 31, 1);
		assertEquals(once.profit, parts.profit);
		assertEquals(once.othersHeld, parts.othersHeld);
	}

	/** Undone: the later parts, which followed the answer, are without a purchase again too. */
	@Test
	public void undoingTheAnswerCoversTheLaterParts() throws Exception
	{
		Played p = new Played(decant(), new long[]{10, 13, 20, 32}, null);
		p.sell(0, 2);
		p.answer(2);
		p.sell(2, 4);
		assertEquals(75, p.end().recipeUnits);
		p.undo(2);
		End end = p.end();
		assertEquals(0, end.results);
		assertEquals(75, end.missing);
		assertEquals(140, end.othersHeld);
		assertEquals(0, end.productHeld);
	}

	/** A part that sold before the answer but was recorded after it (parts of a running order wait a while). */
	@Test
	public void aPartRecordedAfterTheAnswerThatSoldBefore() throws Exception
	{
		Case c = decant();
		Played p = new Played(c, new long[]{10, 13, 52}, null);
		p.sell(0, 1);
		p.clock.set(T + 7 * H);
		p.answer(1);
		p.sell(1, 3);
		End end = p.end();
		// (the units a batch had left over are stock of the item, which the part takes first, like any it could have sold)
		assertEquals(72, end.recipeUnits);
		end.recipeUnits += 3;
		same("late parts", once(c, 75), end, 0);
	}

	@Test
	public void anyRecipeAnyParts() throws Exception
	{
		int cases = Integer.getInteger("v2.recipe.cases", 300);
		for (int i = 0; i < cases; i++)
		{
			anyParts(new Random(20_261_223L + i), "case " + i);
		}
	}

	private static void anyParts(Random r, String what) throws Exception
	{
		Case c = new Case();
		long makes = 1 + r.nextInt(6);
		List<Component> in = new ArrayList<>();
		long g = makes;
		for (int i = 1 + r.nextInt(3); i > 0; i--)
		{
			in.add(new Component(IN + in.size(), 1 + r.nextInt(6)));
			g = gcd(g, in.get(in.size() - 1).getQty());
		}
		// (no recipe of the catalog pays coins: a batch that costs less than nothing could not leave units over)
		long other = r.nextInt(3) == 0 ? r.nextInt(5_000) : 0;
		List<CoProduct> cos = new ArrayList<>();
		if (r.nextInt(4) == 0)
		{
			cos.add(new CoProduct(CO, 1 + r.nextInt(3), 1 + r.nextInt(50)));
			g = gcd(g, cos.get(0).getQty());
		}
		if (gcd(g, Math.abs(other)) != 1)
		{
			in.add(new Component(IN + in.size(), 1)); // amounts are in lowest terms (RecipeTemplates)
		}
		c.recipe = new Template("r", PRODUCT, makes, in, other, cos, cos.isEmpty() ? 0 : 1 + r.nextInt(50));
		c.each = 5_000 + r.nextInt(5_000);
		long units = 1 + r.nextInt(80);
		c.stock = r.nextInt(3) == 0 ? r.nextInt((int) units) : 0;
		long batches = (units - c.stock + makes - 1) / makes;
		for (Component x : in)
		{
			long need = batches * x.getQty() + r.nextInt(5);
			List<long[]> buys = new ArrayList<>();
			while (need > 0)
			{
				long q = Math.min(need, 1 + r.nextInt(60));
				buys.add(new long[]{q, q * (50 + r.nextInt(900)) + r.nextInt((int) q)});
				need -= q;
			}
			c.buys.add(buys);
		}
		long[] parts = split(units, r);
		int answered = 1 + r.nextInt(parts.length);
		if (Arrays.stream(parts, 0, answered).sum() <= c.stock)
		{
			answered = parts.length; // nothing to ask yet
		}
		what += ": " + c.recipe + " stock " + c.stock + " sold " + Arrays.toString(parts) + " answered after " + answered;
		End once = once(c, units);
		End got = inParts(c, answered, r.nextBoolean() ? r : null, parts);
		// a batch's cost is shared with the other items it makes in whole gp, once for each result
		same(what, once, got, cos.isEmpty() ? 1 : got.results + 1);
	}

	private static long[] split(long units, Random r)
	{
		List<Long> out = new ArrayList<>();
		while (units > 0)
		{
			long n = 1 + r.nextInt((int) Math.min(units, 1 + r.nextInt(40)));
			out.add(n);
			units -= n;
		}
		return out.stream().mapToLong(Long::longValue).toArray();
	}

	private static long gcd(long a, long b)
	{
		return b == 0 ? a : gcd(b, a % b);
	}
}
