package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.Edits;
import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.RecipeNode;
import com.flippingutilities.v2.model.SameOrder;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** One GE order in two records ({@link SameOrder#recordedTwice}, {@link SameOrders}, {@link MovedChoices}). Times are seconds. */
public class SameOrdersTest
{
	private static final String ACCOUNT = "acc";
	private static final String LINKED = "linked";
	private static final int ITEM = 560;

	private final List<StoredRecord> lines = new ArrayList<>();
	private final Map<String, String> journalOf = new LinkedHashMap<>();
	private long now = 1_000;
	private long position;

	private static TradeRecord trade(String id, long created, long updated, long filled, TradeState state)
	{
		return TradeRecord.builder().id(id).account(ACCOUNT).itemId(ITEM).buy(true).slot(3).offerPrice(100L).totalQty(1000).filledQty(filled)
			.spent(filled * 100).state(state).createdAt(created).updatedAt(updated).source("plugin").build();
	}

	private static FillRecord fill(String trade, int seq, long from, long at, long qty, long spent)
	{
		return FillRecord.builder().tradeId(trade).seq(seq).itemId(ITEM).buy(true).qty(qty).spent(spent).atMin(from).atMax(at)
			.quality(from < at ? Quality.OFFLINE : Quality.LIVE).build();
	}

	private void line(long arrivedAt, LedgerRecord r)
	{
		journal(StoredRecord.of(arrivedAt, new int[]{ITEM}, r));
	}

	private void journal(StoredRecord s)
	{
		lines.add(s.withPosition(++position));
	}

	private static SameOrders.Sight sight(TradeRecord t)
	{
		return new SameOrders.Sight(t);
	}

	private Map<String, TradeRecord> trades()
	{
		Map<String, TradeRecord> out = new LinkedHashMap<>();
		lines.stream().filter(s -> s.getRecord() instanceof TradeRecord).sorted(java.util.Comparator.comparingLong(StoredRecord::getArrivedAt)
			.thenComparingLong(StoredRecord::getPosition))
			.forEach(s -> out.put(((TradeRecord) s.getRecord()).getId(), (TradeRecord) s.getRecord()));
		return out;
	}

	private Map<String, DecisionRecord> choices()
	{
		Map<String, DecisionRecord> out = new java.util.TreeMap<>();
		lines.stream().filter(s -> s.getRecord() instanceof DecisionRecord).map(s -> (DecisionRecord) s.getRecord())
			.forEach(d -> out.merge(d.getId(), d, (a, b) -> Edits.changedAt(b) >= Edits.changedAt(a) ? b : a));
		return out;
	}

	/** "seq: units for gp at" of a trade. */
	private List<String> fillsOf(String trade)
	{
		return lines.stream().filter(s -> s.getRecord() instanceof FillRecord).map(s -> (FillRecord) s.getRecord())
			.filter(f -> f.getTradeId().equals(trade)).sorted(java.util.Comparator.comparingInt(FillRecord::getSeq))
			.map(f -> f.getSeq() + ": " + f.getQty() + " for " + f.getSpent() + " at " + f.getAtMax()).collect(Collectors.toList());
	}

	/** One look, whose lines are journaled. @return how many */
	private int merge()
	{
		List<StoredRecord> all = look();
		all.forEach(this::journal);
		return all.size();
	}

	/** What to write, in its order. */
	private List<StoredRecord> look()
	{
		SameOrders o = new SameOrders(ACCOUNT, now++);
		for (StoredRecord s : lines)
		{
			String j = s.getRecord() instanceof DecisionRecord ? journalOf.getOrDefault(((DecisionRecord) s.getRecord()).getId(), ACCOUNT) : ACCOUNT;
			if (j.equals(ACCOUNT))
			{
				o.line(s);
			}
			else
			{
				o.choice(j, s);
			}
		}
		Map<String, List<StoredRecord>> out = o.merge(trades().values().stream().map(SameOrdersTest::sight).collect(Collectors.toList()));
		List<StoredRecord> all = new ArrayList<>();
		out.forEach((journal, l) ->
		{
			for (StoredRecord s : l)
			{
				assertEquals("choices only", !journal.equals(ACCOUNT), s.getRecord() instanceof DecisionRecord && !journal.equals(ACCOUNT));
				if (s.getRecord() instanceof DecisionRecord)
				{
					journalOf.put(((DecisionRecord) s.getRecord()).getId(), journal);
				}
			}
			all.addAll(l);
		});
		return all;
	}

	private void mergedForGood()
	{
		assertTrue(merge() > 0);
		assertEquals("once is enough", 0, merge());
	}

	/** A bought 100 at 10 and 200 at 20; B, which didn't know, found 400 at 60 and saw the rest come at 80. */
	private void twoCopies()
	{
		line(20, trade("a", 10, 20, 300, TradeState.ACTIVE));
		line(10, fill("a", 0, 10, 10, 100, 10_000));
		line(20, fill("a", 1, 20, 20, 200, 19_000));
		line(80, trade("b", 60, 80, 1000, TradeState.COMPLETE).toBuilder().spent(98_500).build());
		line(60, fill("b", 0, 0, 60, 400, 38_500));
		line(80, fill("b", 1, 80, 80, 600, 60_000));
	}

	private DecisionRecord.DecisionRecordBuilder choice(String id, DecisionOp op, long at)
	{
		return DecisionRecord.builder().id(id).account(ACCOUNT).type(DecisionType.EDIT).op(op).madeAt(at).modifiedAt(at).origin(Origin.USER);
	}

	private String where(String id)
	{
		DecisionRecord d = choices().get(id);
		return d == null ? null : d.getRevertedAt() != null ? "taken back" : d.getRef() + " " + d.getFrom() + "-" + d.getTo();
	}

	// ------------------------------------------------------------------ which ones are one order

	private static boolean twice(TradeRecord a, List<FillRecord> as, TradeRecord b, List<FillRecord> bs)
	{
		return SameOrder.recordedTwice(a, as, b, bs);
	}

	@Test
	public void whatIsOneOrder()
	{
		TradeRecord a = trade("a", 10, 20, 300, TradeState.ACTIVE), b = trade("b", 60, 80, 1000, TradeState.COMPLETE);
		List<FillRecord> as = Collections.singletonList(fill("a", 0, 20, 20, 300, 30_000));
		List<FillRecord> bs = Arrays.asList(fill("b", 0, 0, 60, 400, 40_000), fill("b", 1, 80, 80, 600, 60_000));
		assertTrue(twice(a, as, b, bs));
		// nothing the GE keeps may differ
		assertFalse("another price", twice(a, as, b.toBuilder().offerPrice(101L).build(), bs));
		assertFalse("no price", twice(a.toBuilder().offerPrice(null).build(), as, b.toBuilder().offerPrice(null).build(), bs));
		assertFalse("another slot", twice(a, as, b.toBuilder().slot(4).build(), bs));
		assertFalse("no slot", twice(a.toBuilder().slot(null).build(), as, b.toBuilder().slot(null).build(), bs));
		assertFalse("another size", twice(a, as, b.toBuilder().totalQty(1001).build(), bs));
		assertFalse("a sale", twice(a, as, b.toBuilder().buy(false).build(), bs));
		// the first one was over by then
		assertFalse("cancelled", twice(a.toBuilder().state(TradeState.CANCELLED).build(), as, b, bs));
		TradeRecord guess = a.toBuilder().state(TradeState.CANCELLED).extra("{\"unobs\":1}").build();
		assertTrue("the login that recorded the second one ended it", twice(guess.toBuilder().updatedAt(60).build(), as, b, bs));
		assertFalse("its slot was found without it", twice(guess, as, b.toBuilder().createdAt(200_000).build(), bs));
		// it ended later, on the PC that had it first
		TradeRecord endedLater = a.toBuilder().filledQty(1000).updatedAt(90).state(TradeState.COMPLETE).build();
		List<FillRecord> all = Arrays.asList(as.get(0), fill("a", 1, 90, 90, 700, 70_000));
		assertTrue(twice(endedLater, all, b, bs));
		assertFalse("the other one went on after its end", twice(endedLater.toBuilder().filledQty(700).state(TradeState.CANCELLED).build(),
			Arrays.asList(as.get(0), fill("a", 1, 90, 90, 400, 40_000)), b, bs));
		assertFalse("it went on after the other one's end", twice(endedLater, all, b.toBuilder().filledQty(400).state(TradeState.CANCELLED).build(),
			bs.subList(0, 1)));
		// the second one was seen from its first unit, or had fewer, or had cost less: it was placed after the first
		assertFalse("seen starting", twice(a, as, b, Arrays.asList(fill("b", 0, 60, 60, 400, 40_000), bs.get(1))));
		assertFalse("fewer units", twice(a, as, b, Arrays.asList(fill("b", 0, 0, 60, 299, 40_000), bs.get(1))));
		assertFalse("for less", twice(a, as, b, Arrays.asList(fill("b", 0, 0, 60, 400, 29_999), bs.get(1))));
		// nothing had filled yet when the second PC saw it
		assertTrue(twice(a.toBuilder().updatedAt(90).build(), Collections.singletonList(fill("a", 0, 0, 90, 700, 70_000)), b,
			Arrays.asList(fill("b", 0, 70, 70, 400, 40_000), bs.get(1))));
	}

	/** Only the last order seen in the slot before it can be the first copy. */
	@Test
	public void anotherOrderBetweenThem()
	{
		twoCopies();
		line(40, trade("z", 40, 41, 5, TradeState.CANCELLED).toBuilder().offerPrice(7L).build());
		line(40, fill("z", 0, 41, 41, 5, 35));
		assertEquals(0, merge());
	}

	// ------------------------------------------------------------------ one record of the two

	@Test
	public void theFirstCopyGetsTheRest()
	{
		twoCopies();
		mergedForGood();
		assertEquals(Arrays.asList("0: 100 for 10000 at 10", "1: 200 for 19000 at 20", "2: 100 for 9500 at 60", "3: 600 for 60000 at 80"),
			fillsOf("a"));
		TradeRecord a = trades().get("a"), b = trades().get("b");
		assertEquals(1000, a.getFilledQty());
		assertEquals(98_500, a.getSpent());
		assertEquals(TradeState.COMPLETE, a.getState());
		assertEquals(80, a.getUpdatedAt());
		assertEquals(10, a.getCreatedAt());
		assertEquals("a", b.copyOf());
		assertFalse(a.isDeleted());
		assertEquals("the added units arrived when that PC saw them", Arrays.asList(60L, 80L), lines.stream()
			.filter(s -> s.getRecord() instanceof FillRecord && ((FillRecord) s.getRecord()).getTradeId().equals("a") && ((FillRecord) s.getRecord()).getSeq() > 1)
			.map(StoredRecord::getArrivedAt).collect(Collectors.toList()));
		assertEquals("they came after what the first PC had", 20, lines.stream().map(StoredRecord::getRecord)
			.filter(r -> r instanceof FillRecord && ((FillRecord) r).ref().equals("f:a:2")).mapToLong(r -> ((FillRecord) r).getAtMin()).findFirst().getAsLong());
	}

	/** Two PCs that both do it, apart, write the same: the site keeps one set. */
	@Test
	public void twoPcsThatBothDoItWriteTheSame()
	{
		twoCopies();
		line(90, choice("w", DecisionOp.WRITEOFF, 90).ref("f:b:0").from(50L).to(350L).build());
		List<StoredRecord> facts = new ArrayList<>(lines);
		merge();
		List<LedgerRecord> here = lines.stream().map(StoredRecord::getRecord).collect(Collectors.toList());
		lines.clear();
		lines.addAll(facts);
		Collections.reverse(lines);
		now = 5_000;
		merge();
		assertEquals(new java.util.HashSet<>(here), lines.stream().map(StoredRecord::getRecord).collect(Collectors.toSet()));
	}

	/** The first one's lines came between the login that recorded the second one and its look at the GE, which ended the first. */
	@Test
	public void theLoginThatRecordedTheSecondEndedTheFirst()
	{
		twoCopies();
		line(60, trades().get("a").toBuilder().state(TradeState.CANCELLED).updatedAt(60).extra("{\"kept\":2,\"unobs\":1}").build());
		mergedForGood();
		TradeRecord a = trades().get("a");
		assertEquals(TradeState.COMPLETE, a.getState());
		assertEquals(1000, a.getFilledQty());
		assertEquals("{\"kept\":2}", a.getExtra());
		assertEquals("a", trades().get("b").copyOf());
	}

	/** Killed after any of the lines: the next look writes what is left, and it is the same in the end. */
	@Test
	public void killedInBetween()
	{
		twoCopies();
		line(70, trades().get("b").toBuilder().note("mine").modifiedAt(70L).build());
		line(85, choice("ofA", DecisionOp.WRITEOFF, 85).ref("f:a:1").from(0L).to(200L).build());
		line(90, choice("t", DecisionOp.TRANSFER, 90).ref("f:b:0").from(200L).to(400L).toAccount(LINKED).build());
		journalOf.put("lost", LINKED);
		line(95, choice("lost", DecisionOp.WRITEOFF, 95).account(LINKED).ref("m:t.in").from(50L).to(150L).build());
		RecipeNode tree = RecipeNode.builder().itemId(ITEM).qty(150).leg(0).weight(1)
			.coProduct(new RecipeNode.CoProduct(9, 300, "m:r.co0", 1)).build();
		line(96, choice("r", DecisionOp.RECIPE, 96).ref("f:b:0").from(0L).to(150L).addRef("f:other:0").tree(tree).build());
		line(97, choice("vials", DecisionOp.WRITEOFF, 97).ref("m:r.co0").from(100L).to(300L).build());
		List<StoredRecord> before = new ArrayList<>(lines);
		List<StoredRecord> all = look();
		assertTrue(all.size() > 10);
		all.forEach(this::journal);
		Map<String, TradeRecord> trades = trades();
		Map<String, DecisionRecord> choices = choices();
		List<String> fills = fillsOf("a");
		for (int n = 0; n < all.size(); n++)
		{
			lines.clear();
			lines.addAll(before);
			all.subList(0, n).forEach(this::journal);
			merge();
			assertEquals("after " + n, choices, choices());
			assertEquals("after " + n, trades, trades());
			assertEquals("after " + n, fills, fillsOf("a"));
			assertEquals("after " + n, 0, merge());
		}
	}

	@Test
	public void equalCopiesAddNothing()
	{
		line(10, trade("a", 10, 80, 1000, TradeState.COMPLETE));
		line(80, fill("a", 0, 0, 80, 1000, 100_000));
		line(60, trade("b", 60, 80, 1000, TradeState.COMPLETE));
		line(80, fill("b", 0, 0, 80, 1000, 100_000));
		assertEquals("only the copy changes", 1, merge());
		assertEquals("a", trades().get("b").copyOf());
		assertEquals(1, fillsOf("a").size());
		assertEquals(0, merge());
	}

	/** The PC that has the copy didn't know yet, and it filled further there. */
	@Test
	public void aCopyThatGrowsLater()
	{
		line(20, trade("a", 10, 20, 300, TradeState.ACTIVE));
		line(20, fill("a", 0, 10, 20, 300, 30_000));
		line(60, trade("b", 60, 60, 400, TradeState.ACTIVE));
		line(60, fill("b", 0, 0, 60, 400, 40_000));
		mergedForGood();
		TradeRecord b = trades().get("b");
		line(now, b.toBuilder().filledQty(900).spent(90_000).state(TradeState.CANCELLED).updatedAt(99).build());
		line(99, fill("b", 1, 99, 99, 500, 50_000));
		mergedForGood();
		assertEquals(Arrays.asList("0: 300 for 30000 at 20", "1: 100 for 10000 at 60", "2: 500 for 50000 at 99"), fillsOf("a"));
		assertEquals(TradeState.CANCELLED, trades().get("a").getState());
		assertEquals(900, trades().get("a").getFilledQty());
	}

	@Test
	public void threePcs()
	{
		twoCopies();
		line(95, trade("c", 70, 95, 1000, TradeState.COMPLETE).toBuilder().spent(98_500).build());
		line(95, fill("c", 0, 0, 70, 700, 68_500));
		line(95, fill("c", 1, 95, 95, 300, 30_000));
		mergedForGood();
		assertEquals(Arrays.asList("b", "c"), trades().values().stream().filter(t -> t.copyOf() != null).map(TradeRecord::getId).sorted()
			.collect(Collectors.toList()));
		assertEquals(1000, trades().get("a").getFilledQty());
		assertEquals(98_500, trades().get("a").getSpent());
		assertEquals(4, fillsOf("a").size());
	}

	/** An estimate stays one: a correction can find it. */
	@Test
	public void anEstimateIsStillMarked()
	{
		twoCopies();
		for (int i = 0; i < lines.size(); i++)
		{
			LedgerRecord r = lines.get(i).getRecord();
			if (r instanceof FillRecord && ((FillRecord) r).ref().equals("f:b:1"))
			{
				lines.set(i, StoredRecord.of(80, new int[]{ITEM}, ((FillRecord) r).toBuilder().extra("{\"est\":1}").build()));
			}
		}
		mergedForGood();
		assertEquals(Collections.singletonList("f:a:3"), lines.stream().map(StoredRecord::getRecord).filter(r -> r instanceof FillRecord
			&& ((FillRecord) r).getTradeId().equals("a") && ((FillRecord) r).getExtra() != null).map(r -> ((FillRecord) r).ref()).collect(Collectors.toList()));
	}

	// ------------------------------------------------------------------ marks

	@Test
	public void theLastMarkOfEitherCopyCounts()
	{
		for (boolean onTheCopy : new boolean[]{true, false})
		{
			lines.clear();
			twoCopies();
			TradeRecord a = trades().get("a"), b = trades().get("b");
			line(200, a.toBuilder().excluded(true).modifiedAt(onTheCopy ? 100L : 101L).build());
			line(200, b.toBuilder().pool(Pool.PERSONAL).modifiedAt(onTheCopy ? 101L : 100L).build());
			mergedForGood();
			a = trades().get("a");
			assertEquals(onTheCopy, !a.isExcluded());
			assertEquals(onTheCopy ? Pool.PERSONAL : null, a.getPool());
			assertEquals("a", trades().get("b").copyOf());
		}
	}

	/** Somebody deleted one of them, for being there twice: that is one order already. */
	@Test
	public void oneOfThemWasDeletedByThePlayer()
	{
		for (String gone : new String[]{"a", "b"})
		{
			lines.clear();
			twoCopies();
			line(100, trades().get(gone).toBuilder().deleted(true).modifiedAt(100L).build());
			assertEquals(0, merge());
			lines.clear();
			twoCopies();
			line(100, choice("d", DecisionOp.DELETE_TRADE, 100).tradeId(gone).build());
			assertEquals(0, merge());
		}
	}

	/** Marked later by a PC that didn't know: the order has that mark now, and the copy is still one. */
	@Test
	public void theCopyIsMarkedAfterwards()
	{
		twoCopies();
		mergedForGood();
		long at = Edits.markedAt(trades().get("b")) + 50;
		line(now, trades().get("b").toBuilder().deleted(false).sameAs(null).note("mine").modifiedAt(at).build());
		mergedForGood();
		assertEquals("mine", trades().get("a").getNote());
		assertFalse(trades().get("a").isDeleted());
		assertEquals("a", trades().get("b").copyOf());
	}

	// ------------------------------------------------------------------ choices

	@Test
	public void aChoiceGoesWithItsUnits()
	{
		twoCopies();
		line(90, choice("one", DecisionOp.WRITEOFF, 90).ref("f:b:1").from(100L).to(200L).build());
		line(91, choice("several", DecisionOp.WRITEOFF, 91).ref("f:b:0").from(50L).to(350L).reason("lost").build());
		line(92, choice("trade", DecisionOp.POOL_TRADE, 92).tradeId("b").pool(Pool.MERCH).build());
		line(93, choice("back", DecisionOp.WRITEOFF, 93).ref("f:b:1").from(0L).to(10L).revertedAt(94L).build());
		mergedForGood();
		assertEquals("f:a:3 100-200", where("one"));
		assertEquals("f:a:0 50-100", where("several"));
		assertEquals("f:a:1 0-200", where("several.s1"));
		assertEquals("f:a:2 0-50", where("several.s2"));
		assertEquals("lost", choices().get("several.s2").getReason());
		assertEquals("a", choices().get("trade").getTradeId());
		assertEquals("one taken back stays so", "taken back", where("back"));
		assertEquals("dated right after what it replaces", Long.valueOf(92), choices().get("several.s1").getModifiedAt());
	}

	/** An edit of a choice, by a PC that didn't know that its units are elsewhere. */
	@Test
	public void aMovedChoiceIsEditedAfterwards()
	{
		twoCopies();
		DecisionRecord d = choice("w", DecisionOp.WRITEOFF, 90).ref("f:b:0").from(50L).to(350L).build();
		line(90, d);
		mergedForGood();
		line(500, d.toBuilder().to(150L).modifiedAt(500L).build());
		mergedForGood();
		assertEquals("f:a:0 50-100", where("w"));
		assertEquals("f:a:1 0-50", where("w.s1"));
		assertEquals("taken back", where("w.s2"));
		line(600, d.toBuilder().modifiedAt(600L).revertedAt(600L).build());
		mergedForGood();
		assertEquals(Arrays.asList("taken back", "taken back", "taken back"), Arrays.asList(where("w"), where("w.s1"), where("w.s2")));
	}

	/** Units written off on one PC and moved to another account on the other: the edit made last, once. */
	@Test
	public void aChoiceOnEachCopy()
	{
		for (boolean copyLast : new boolean[]{true, false})
		{
			lines.clear();
			journalOf.clear();
			twoCopies();
			line(90, choice("ofA", DecisionOp.WRITEOFF, copyLast ? 90 : 95).ref("f:a:1").from(0L).to(200L).build());
			line(92, choice("ofB", DecisionOp.TRANSFER, 92).ref("f:b:0").from(150L).to(250L).toAccount(LINKED).build());
			mergedForGood();
			if (copyLast)
			{
				assertEquals("f:a:1 50-150", where("ofB"));
				assertEquals("f:a:1 0-50", where("ofA"));
				assertEquals("f:a:1 150-200", where("ofA.s1"));
			}
			else
			{
				assertEquals("f:a:1 0-200", where("ofA"));
				assertEquals("taken back", where("ofB"));
			}
		}
	}

	/** The linked account goes on with units that came from the copy. */
	@Test
	public void unitsOfTheCopyWereTransferredOn()
	{
		twoCopies();
		line(90, choice("t", DecisionOp.TRANSFER, 90).ref("f:b:0").from(200L).to(400L).toAccount(LINKED).build());
		journalOf.put("lost", LINKED);
		line(95, choice("lost", DecisionOp.WRITEOFF, 95).account(LINKED).ref("m:t.in").from(50L).to(150L).build());
		mergedForGood();
		assertEquals("f:a:1 100-200", where("t"));
		assertEquals("f:a:2 0-100", where("t.s1"));
		assertEquals("m:t.in 50-100", where("lost"));
		assertEquals("m:t.s1.in 0-50", where("lost.s1"));
		assertEquals(LINKED, journalOf.get("lost.s1"));
	}

	@Test
	public void aRecipeNamesItsPurchases()
	{
		twoCopies();
		RecipeNode tree = RecipeNode.builder().itemId(9).qty(10).leg(0).leg(1).build();
		line(90, choice("r", DecisionOp.RECIPE, 90).ref("f:sale:0").from(0L).to(10L).addRef("f:other:0").addRef("f:b:0").tree(tree).build());
		mergedForGood();
		DecisionRecord r = choices().get("r");
		assertEquals(Arrays.asList("f:other:0", "f:a:0", "f:a:1", "f:a:2"), r.getRefs());
		assertEquals(Arrays.asList(0, 1, 2, 3), r.getTree().getLegs());
		assertEquals("the sale is where it was", "f:sale:0 0-10", where("r"));
	}

	/** A sale recorded twice was made with a recipe that left units of another item, some of which are gone since. */
	@Test
	public void aRecipeOfTheCopysUnits()
	{
		twoCopies();
		RecipeNode tree = RecipeNode.builder().itemId(ITEM).qty(400).leg(0).weight(1)
			.coProduct(new RecipeNode.CoProduct(9, 800, "m:r.co0", 1)).build();
		line(90, choice("r", DecisionOp.RECIPE, 90).ref("f:b:0").from(0L).to(400L).addRef("f:other:0").tree(tree).build());
		line(95, choice("lost", DecisionOp.WRITEOFF, 95).ref("m:r.co0").from(100L).to(300L).build());
		mergedForGood();
		assertEquals("f:a:0 0-100", where("r"));
		assertEquals("f:a:1 0-200", where("r.s1"));
		assertEquals("f:a:2 0-100", where("r.s2"));
		assertEquals(Arrays.asList(200L, 400L, 200L), Arrays.asList("r", "r.s1", "r.s2").stream()
			.map(id -> choices().get(id).getTree().getCoProducts().get(0).getQty()).collect(Collectors.toList()));
		assertEquals("m:r.co0 100-200", where("lost"));
		assertEquals("m:r.co0.u100 0-100", where("lost.s1"));
	}

	/** "I kept these", answered about the copy. */
	@Test
	public void anAnswerIsAboutTheOrder()
	{
		twoCopies();
		line(90, choice("k", DecisionOp.DELETE_TRADE, 90).op(DecisionOp.POOL_TRADE).tradeId(null).key("held:560:f:b:0+f:c:4").build());
		mergedForGood();
		assertEquals("held:560:f:a:0+f:c:4", choices().get("k").getKey());
		assertNull(choices().get("k.s1"));
	}
}
