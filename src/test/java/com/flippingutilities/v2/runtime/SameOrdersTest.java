package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.Edits;
import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.RecipeNode;
import com.flippingutilities.v2.model.RecordValidator;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.model.VoidRecord;
import com.flippingutilities.v2.model.WriteoffMode;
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

/** One GE order in two records ({@link SameOrders}, {@link MovedChoices}); which ones are is in {@code RecordedTwiceTest}. */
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
		Map<String, List<StoredRecord>> out = o.merge(trades().values().stream().filter(SameOrders::hasSlot).map(SameOrdersTest::sight).collect(Collectors.toList()));
		List<StoredRecord> all = new ArrayList<>();
		out.forEach((journal, l) ->
		{
			for (StoredRecord s : l)
			{
				assertEquals("it can be journaled", Collections.emptyList(), RecordValidator.problems(s.getRecord()));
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

	/** A bought 100 at 10 and 200 at 20; B, which didn't know, found those 300 at 60 and saw 100 more come at 61, and the rest at 80. */
	private void twoCopies()
	{
		line(20, trade("a", 10, 20, 300, TradeState.ACTIVE));
		line(10, fill("a", 0, 10, 10, 100, 10_000));
		line(20, fill("a", 1, 20, 20, 200, 19_000));
		line(80, trade("b", 60, 80, 1000, TradeState.COMPLETE).toBuilder().spent(98_500).build());
		line(60, fill("b", 0, 0, 60, 300, 29_000));
		line(61, fill("b", 1, 61, 61, 100, 9_500));
		line(80, fill("b", 2, 80, 80, 600, 60_000));
	}

	/** As {@link #twoCopies}, but it had filled further when B found it: 400. It could be another order, placed where neither of them looked. */
	private void grown()
	{
		line(20, trade("a", 10, 20, 300, TradeState.ACTIVE).toBuilder().spent(29_000).build());
		line(10, fill("a", 0, 10, 10, 100, 10_000));
		line(20, fill("a", 1, 20, 20, 200, 19_000));
		line(60, trade("b", 60, 60, 400, TradeState.ACTIVE).toBuilder().spent(38_500).build());
		line(60, fill("b", 0, 0, 60, 400, 38_500));
	}

	/** "Remove the extra order", said of {@code extra}. */
	private DecisionRecord oneOrder(String id, String extra, long at)
	{
		return choice(id, DecisionOp.DELETE_TRADE, at).tradeId(extra).key("broken:560:a+b").type(DecisionType.ANSWER).origin(Origin.SUGGESTION).build();
	}

	private DecisionRecord.DecisionRecordBuilder choice(String id, DecisionOp op, long at)
	{
		return DecisionRecord.builder().id(id).account(ACCOUNT).type(DecisionType.EDIT).op(op).madeAt(at).modifiedAt(at).origin(Origin.USER)
			.writeoffMode(op == DecisionOp.WRITEOFF ? WriteoffMode.CLOSE : null);
	}

	private String where(String id)
	{
		DecisionRecord d = choices().get(id);
		return d == null ? null : d.getRevertedAt() != null ? "taken back" : d.getRef() + " " + d.getFrom() + "-" + d.getTo();
	}

	// ------------------------------------------------------------------ which ones are one order

	/** Another order was in the slot since the first one was seen: the second was placed after that. */
	@Test
	public void anotherOrderBetweenThem()
	{
		for (boolean deleted : new boolean[]{false, true})
		{
			lines.clear();
			line(20_000, trade("a", 10_000, 20_000, 300, TradeState.ACTIVE));
			line(20_000, fill("a", 0, 20_000, 20_000, 300, 30_000));
			line(90_000, trade("b", 90_000, 90_000, 300, TradeState.ACTIVE));
			line(90_000, fill("b", 0, 0, 90_000, 300, 30_000));
			assertEquals("the copy, and when it was last seen", 2, look().size());
			line(50_000, trade("z", 50_000, 51_000, 5, TradeState.CANCELLED).toBuilder().offerPrice(7L).deleted(deleted).build());
			line(50_000, fill("z", 0, 51_000, 51_000, 5, 35));
			assertEquals("also when the player deleted it since", 0, merge());
		}
	}

	// ------------------------------------------------------------------ one record of the two

	@Test
	public void theFirstCopyGetsTheRest()
	{
		twoCopies();
		mergedForGood();
		assertEquals(Arrays.asList("0: 100 for 10000 at 10", "1: 200 for 19000 at 20", "2: 100 for 9500 at 61", "3: 600 for 60000 at 80"),
			fillsOf("a"));
		TradeRecord a = trades().get("a"), b = trades().get("b");
		assertEquals(1000, a.getFilledQty());
		assertEquals(98_500, a.getSpent());
		assertEquals(TradeState.COMPLETE, a.getState());
		assertEquals(80, a.getUpdatedAt());
		assertEquals(10, a.getCreatedAt());
		assertEquals("a", b.copyOf());
		assertFalse(a.isDeleted());
		assertEquals("the added units arrived when that PC saw them", Arrays.asList(61L, 80L), lines.stream()
			.filter(s -> s.getRecord() instanceof FillRecord && ((FillRecord) s.getRecord()).getTradeId().equals("a") && ((FillRecord) s.getRecord()).getSeq() > 1)
			.map(StoredRecord::getArrivedAt).collect(Collectors.toList()));
	}

	/** Two PCs that both do it, apart, write the same: the site keeps one set. */
	@Test
	public void twoPcsThatBothDoItWriteTheSame()
	{
		twoCopies();
		line(90, choice("w", DecisionOp.WRITEOFF, 90).ref("f:b:0").from(50L).to(300L).build());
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
		line(90, choice("t", DecisionOp.TRANSFER, 90).ref("f:b:0").from(50L).to(250L).toAccount(LINKED).build());
		journalOf.put("lost", LINKED);
		line(95, choice("lost", DecisionOp.WRITEOFF, 95).account(LINKED).ref("m:t.in").from(25L).to(75L).build());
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
		line(80, trade("a", 10, 80, 300, TradeState.ACTIVE));
		line(80, fill("a", 0, 0, 80, 300, 30_000));
		line(90, trade("b", 90, 90, 300, TradeState.ACTIVE));
		line(90, fill("b", 0, 0, 90, 300, 30_000));
		assertEquals("the copy, and when the order was last seen", 2, merge());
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
		line(60, trade("b", 60, 60, 300, TradeState.ACTIVE));
		line(60, fill("b", 0, 0, 60, 300, 30_000));
		mergedForGood();
		TradeRecord b = trades().get("b");
		line(now, b.toBuilder().filledQty(900).spent(90_000).state(TradeState.CANCELLED).updatedAt(99).build());
		line(99, fill("b", 1, 99, 99, 600, 60_000));
		mergedForGood();
		assertEquals(Arrays.asList("0: 300 for 30000 at 20", "1: 600 for 60000 at 99"), fillsOf("a"));
		assertEquals(TradeState.CANCELLED, trades().get("a").getState());
		assertEquals(900, trades().get("a").getFilledQty());
	}

	/** A line of an older state arrived last, from a PC that knew less. */
	@Test
	public void theFurthestLineCounts()
	{
		line(20, trade("a", 10, 20, 300, TradeState.ACTIVE));
		line(20, fill("a", 0, 10, 20, 300, 30_000));
		line(90, trade("a", 10, 10, 100, TradeState.ACTIVE).toBuilder().note("mine").modifiedAt(90L).build());
		line(60, trade("b", 60, 60, 300, TradeState.ACTIVE));
		line(60, fill("b", 0, 0, 60, 300, 30_000));
		mergedForGood();
		assertEquals(300, trades().get("a").getFilledQty());
		assertEquals("mine", trades().get("a").getNote());
		lines.clear();
		twoCopies();
		line(85, trade("b", 60, 61, 400, TradeState.ACTIVE));
		mergedForGood();
		assertEquals(TradeState.COMPLETE, trades().get("a").getState());
		assertEquals(1000, trades().get("a").getFilledQty());
	}

	@Test
	public void threePcs()
	{
		line(20, trade("a", 10, 20, 300, TradeState.ACTIVE).toBuilder().spent(29_000).build());
		line(20, fill("a", 0, 20, 20, 300, 29_000));
		line(61, trade("b", 60, 61, 400, TradeState.ACTIVE).toBuilder().spent(38_500).build());
		line(60, fill("b", 0, 0, 60, 300, 29_000));
		line(61, fill("b", 1, 61, 61, 100, 9_500));
		line(95, trade("c", 70, 95, 1000, TradeState.COMPLETE).toBuilder().spent(98_500).build());
		line(70, fill("c", 0, 0, 70, 400, 38_500));
		line(95, fill("c", 1, 95, 95, 600, 60_000));
		mergedForGood();
		assertEquals(Arrays.asList("b", "c"), trades().values().stream().filter(t -> t.copyOf() != null).map(TradeRecord::getId).sorted()
			.collect(Collectors.toList()));
		assertEquals(1000, trades().get("a").getFilledQty());
		assertEquals(98_500, trades().get("a").getSpent());
		assertEquals(Arrays.asList("0: 300 for 29000 at 20", "1: 100 for 9500 at 61", "2: 600 for 60000 at 95"), fillsOf("a"));
	}

	/** Its PC went on with another order under its id: the first one ended, and there were fewer units after that. */
	@Test
	public void aCopyThatTurnsOutToBeAnotherOrder()
	{
		line(20_000, trade("a", 10_000, 20_000, 300, TradeState.ACTIVE));
		line(20_000, fill("a", 0, 20_000, 20_000, 300, 30_000));
		line(60_000, trade("b", 60_000, 60_000, 300, TradeState.ACTIVE));
		line(60_000, fill("b", 0, 0, 60_000, 300, 30_000));
		mergedForGood();
		assertEquals("a", trades().get("b").copyOf());
		line(70_000, trade("a", 10_000, 70_000, 1000, TradeState.COMPLETE));
		line(70_000, fill("a", 1, 70_000, 70_000, 700, 70_000));
		line(90_000, trades().get("b").toBuilder().filledQty(500).spent(50_000).updatedAt(90_000).build());
		line(90_000, fill("b", 1, 90_000, 90_000, 200, 20_000));
		mergedForGood();
		assertNull(trades().get("b").copyOf());
		assertFalse(trades().get("b").isDeleted());
		assertEquals(1000, trades().get("a").getFilledQty());
		assertEquals(2, fillsOf("a").size());
	}

	/** An estimate stays one: a correction can find it. */
	@Test
	public void anEstimateIsStillMarked()
	{
		twoCopies();
		for (int i = 0; i < lines.size(); i++)
		{
			LedgerRecord r = lines.get(i).getRecord();
			if (r instanceof FillRecord && ((FillRecord) r).ref().equals("f:b:2"))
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
		line(90, choice("one", DecisionOp.WRITEOFF, 90).ref("f:b:2").from(100L).to(200L).build());
		line(91, choice("several", DecisionOp.WRITEOFF, 91).ref("f:b:0").from(50L).to(300L).reason("lost").build());
		line(92, choice("trade", DecisionOp.POOL_TRADE, 92).tradeId("b").pool(Pool.MERCH).build());
		line(93, choice("back", DecisionOp.WRITEOFF, 93).ref("f:b:1").from(0L).to(10L).revertedAt(94L).build());
		mergedForGood();
		assertEquals("f:a:3 100-200", where("one"));
		assertEquals("f:a:0 50-100", where("several"));
		assertEquals("named after where it starts in the choice", "f:a:1 0-200", where("several.s50"));
		assertEquals("lost", choices().get("several.s50").getReason());
		assertEquals("a", choices().get("trade").getTradeId());
		assertEquals("one taken back stays so", "taken back", where("back"));
		assertEquals("dated right after what it replaces", Long.valueOf(92), choices().get("several.s50").getModifiedAt());
	}

	/** An edit of a choice, by a PC that didn't know that its units are elsewhere. */
	@Test
	public void aMovedChoiceIsEditedAfterwards()
	{
		twoCopies();
		DecisionRecord d = choice("w", DecisionOp.WRITEOFF, 90).ref("f:b:0").from(50L).to(300L).build();
		line(90, d);
		mergedForGood();
		line(500, d.toBuilder().to(150L).modifiedAt(500L).build());
		mergedForGood();
		assertEquals("f:a:0 50-100", where("w"));
		assertEquals("f:a:1 0-50", where("w.s50"));
		line(550, d.toBuilder().to(80L).modifiedAt(550L).build());
		mergedForGood();
		assertEquals("f:a:0 50-80", where("w"));
		assertEquals("taken back", where("w.s50"));
		line(600, d.toBuilder().modifiedAt(600L).revertedAt(600L).build());
		mergedForGood();
		assertEquals(Arrays.asList("taken back", "taken back"), Arrays.asList(where("w"), where("w.s50")));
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
				assertEquals("f:a:1 150-200", where("ofA.s150"));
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
		line(90, choice("t", DecisionOp.TRANSFER, 90).ref("f:b:0").from(50L).to(250L).toAccount(LINKED).build());
		journalOf.put("lost", LINKED);
		line(95, choice("lost", DecisionOp.WRITEOFF, 95).account(LINKED).ref("m:t.in").from(25L).to(75L).build());
		mergedForGood();
		assertEquals("f:a:0 50-100", where("t"));
		assertEquals("f:a:1 0-150", where("t.s50"));
		assertEquals("m:t.in 25-50", where("lost"));
		assertEquals("m:t.s50.in 0-25", where("lost.s25"));
		assertEquals(LINKED, journalOf.get("lost.s25"));
	}

	@Test
	public void aRecipeNamesItsPurchases()
	{
		twoCopies();
		RecipeNode tree = RecipeNode.builder().itemId(9).qty(10).leg(0).leg(1).build();
		line(90, choice("r", DecisionOp.RECIPE, 90).ref("f:sale:0").from(0L).to(10L).addRef("f:other:0").addRef("f:b:0").tree(tree).build());
		mergedForGood();
		DecisionRecord r = choices().get("r");
		assertEquals(Arrays.asList("f:other:0", "f:a:0", "f:a:1"), r.getRefs());
		assertEquals(Arrays.asList(0, 1, 2), r.getTree().getLegs());
		assertEquals("the sale is where it was", "f:sale:0 0-10", where("r"));
	}

	/** A result of 1.x, as {@code b}, whose PC was upgraded while the order ran: two of its items were used, and the rest was old stock. */
	private void of1x()
	{
		twoCopies();
		TradeRecord sale = trade("sale", 62, 62, 2, TradeState.COMPLETE).toBuilder().itemId(9).buy(false).slot(null).totalQty(2).build();
		journal(StoredRecord.of(62, new int[]{9}, sale));
		journal(StoredRecord.of(62, new int[]{9}, FillRecord.builder().tradeId("sale").seq(0).itemId(9).buy(false).qty(2).spent(900).atMin(62).atMax(62)
			.quality(Quality.LEGACY).build()));
		journal(StoredRecord.of(63, new int[]{9, ITEM}, result("made", TxKind.RECIPE).input(Leg.of("f:b:0", 99, 101)).output(Leg.of("f:sale:0", 0, 2))
			.cost(200L).build()));
		journal(StoredRecord.of(63, new int[]{ITEM}, result("old", TxKind.WRITEOFF).input(Leg.of("f:b:0", 0, 99)).input(Leg.of("f:b:0", 101, 300))
			.build()));
	}

	private static TransactionRecord.TransactionRecordBuilder result(String id, TxKind type)
	{
		return TransactionRecord.builder().id(id).account(ACCOUNT).type(type).method(Method.LEGACY).closedAt(62).createdAt(63L).tax(0)
			.writeoffMode(type == TxKind.WRITEOFF ? WriteoffMode.CLOSE : null);
	}

	/** The result ends with the copy. What it said is said of the first record's units, by a choice. */
	@Test
	public void aResultOf1xNamesTheCopy()
	{
		of1x();
		mergedForGood();
		assertEquals("[f:sale:0 0-2 of [f:a:0, f:a:1]]", choices().values().stream().filter(d -> d.getOp() == DecisionOp.RECIPE)
			.map(d -> d.getRef() + " " + d.getFrom() + "-" + d.getTo() + " of " + d.getRefs()).collect(Collectors.toList()).toString());
		assertEquals("[f:a:0 0-99, f:a:1 1-200]", closings());
	}

	private String closings()
	{
		return choices().values().stream().filter(d -> d.isActive() && d.getOp() == DecisionOp.WRITEOFF)
			.map(d -> d.getRef() + " " + d.getFrom() + "-" + d.getTo()).sorted().collect(Collectors.toList()).toString();
	}

	/** The other PC sold some of what 1.x had closed: those units are that sale's. */
	@Test
	public void theStock1xClosedWasSoldOnTheOtherPc()
	{
		of1x();
		journal(StoredRecord.of(70, new int[]{ITEM}, TransactionRecord.builder().id("sold").account(ACCOUNT).type(TxKind.FLIP).method(Method.V2).closedAt(70).tax(0)
			.input(Leg.of("f:a:0", 0, 50)).output(Leg.of("f:s:0", 0, 50)).build()));
		mergedForGood();
		assertEquals("[f:a:0 50-99, f:a:1 1-200]", closings());
	}

	/** The other PC was upgraded with a copy of the file too, and closed the same stock, with some more: every unit is closed once. */
	@Test
	public void twoPcsClosedTheSameStock()
	{
		of1x();
		journal(StoredRecord.of(64, new int[]{ITEM}, result("old2", TxKind.WRITEOFF).input(Leg.of("f:b:0", 50, 99)).input(Leg.of("f:b:0", 101, 300))
			.input(Leg.of("f:b:1", 0, 10)).build()));
		mergedForGood();
		assertEquals("[f:a:0 0-99, f:a:1 1-200, f:a:2 0-10]", closings());
	}

	/** The PC of the first record closed the units too that the other one's recipe took: its 1.x only knew that they were gone. */
	@Test
	public void theFirstPcClosedWhatWentIntoARecipe()
	{
		StoredRecord first = StoredRecord.of(64, new int[]{ITEM}, result("old1", TxKind.WRITEOFF).input(Leg.of("f:a:0", 0, 100)).build());
		StoredRecord none = StoredRecord.of(64, new int[]{ITEM}, VoidRecord.builder().transactionId("old").at(64).build());
		// both closed it, or only that PC
		for (boolean both : new boolean[]{true, false})
		{
			String closed = both ? "[f:a:0 0-99, f:a:1 1-200]" : "[f:a:0 0-99]";
			lines.clear();
			of1x();
			journal(both ? first : none);
			journal(first);
			mergedForGood();
			assertEquals(closed, closings());

			// it is upgraded after they were joined
			lines.clear();
			of1x();
			if (!both)
			{
				journal(none);
			}
			mergedForGood();
			journal(first);
			assertEquals("when B closed it, that says it already", both, merge() == 0);
			assertEquals(0, merge());
			assertEquals(closed, closings());
		}

		// all it closed went into the recipe: nothing is closed, and a choice says so
		lines.clear();
		of1x();
		journal(none);
		journal(StoredRecord.of(64, new int[]{ITEM}, result("old1", TxKind.WRITEOFF).input(Leg.of("f:a:0", 99, 100)).build()));
		mergedForGood();
		assertEquals("[]", closings());
		assertEquals(1, choices().values().stream().filter(d -> !d.isActive() && d.getOp() == DecisionOp.WRITEOFF).count());
	}

	/** Two PCs' recipes, one after the other: what the first one left closed gives way to the second. */
	@Test
	public void aRecipeThatComesLater()
	{
		of1x();
		StoredRecord made = lines.stream().filter(s -> s.getRecord() instanceof TransactionRecord && ((TransactionRecord) s.getRecord()).getId().equals("made"))
			.findFirst().get();
		lines.remove(made);
		journal(StoredRecord.of(64, new int[]{ITEM}, VoidRecord.builder().transactionId("old").at(64).build()));
		journal(StoredRecord.of(64, new int[]{ITEM}, result("old1", TxKind.WRITEOFF).input(Leg.of("f:a:0", 0, 100)).input(Leg.of("f:a:1", 0, 200)).build()));
		journal(StoredRecord.of(65, new int[]{ITEM}, result("old2", TxKind.WRITEOFF).input(Leg.of("f:b:0", 40, 50)).build()));
		mergedForGood();
		assertEquals("[]", closings());
		journal(made);
		mergedForGood();
		assertEquals("[f:a:0 0-99, f:a:1 1-200]", closings());
		TradeRecord sale = trade("sale2", 62, 62, 2, TradeState.COMPLETE).toBuilder().itemId(9).buy(false).slot(null).totalQty(2).build();
		journal(StoredRecord.of(66, new int[]{9}, sale));
		journal(StoredRecord.of(66, new int[]{9}, FillRecord.builder().tradeId("sale2").seq(0).itemId(9).buy(false).qty(2).spent(900).atMin(62).atMax(62)
			.quality(Quality.LEGACY).build()));
		journal(StoredRecord.of(66, new int[]{9, ITEM}, result("made2", TxKind.RECIPE).input(Leg.of("f:b:0", 10, 12)).output(Leg.of("f:sale2:0", 0, 2))
			.cost(20L).build()));
		mergedForGood();
		assertEquals("[f:a:0 0-10, f:a:0 12-99, f:a:1 1-200]", closings());
	}

	/** The player's word about the same units stays, and so does a flip that was taken apart. A result that ended before makes nothing. */
	@Test
	public void aResultOf1xIsNotMadeAgain()
	{
		of1x();
		line(90, choice("mine", DecisionOp.WRITEOFF, 90).ref("f:b:0").from(200L).to(210L).build());
		mergedForGood();
		assertEquals("[f:a:0 0-99, f:a:1 1-100, f:a:1 100-110, f:a:1 110-200]", closings());
		DecisionRecord flip = choices().values().stream().filter(d -> d.getOp() == DecisionOp.RECIPE).findFirst().get();
		line(2_000, flip.toBuilder().revertedAt(2_000L).modifiedAt(2_000L).build());
		assertEquals(0, merge());

		lines.clear();
		of1x();
		line(64, VoidRecord.builder().transactionId("made").at(64).build());
		line(64, VoidRecord.builder().transactionId("old").at(64).build());
		mergedForGood();
		assertEquals(Collections.emptyMap(), choices());
	}

	/** A sale recorded twice was made with a recipe that left units of another item, some of which are gone since. */
	@Test
	public void aRecipeOfTheCopysUnits()
	{
		twoCopies();
		RecipeNode tree = RecipeNode.builder().itemId(ITEM).qty(300).leg(0).weight(1)
			.coProduct(new RecipeNode.CoProduct(9, 600, "m:r.co0", 1)).build();
		line(90, choice("r", DecisionOp.RECIPE, 90).ref("f:b:0").from(0L).to(300L).addRef("f:other:0").tree(tree).build());
		line(95, choice("lost", DecisionOp.WRITEOFF, 95).ref("m:r.co0").from(100L).to(300L).build());
		mergedForGood();
		assertEquals("f:a:0 0-100", where("r"));
		assertEquals("f:a:1 0-200", where("r.s100"));
		assertEquals(Arrays.asList(200L, 400L), Arrays.asList("r", "r.s100").stream()
			.map(id -> choices().get(id).getTree().getCoProducts().get(0).getQty()).collect(Collectors.toList()));
		assertEquals("m:r.co0 100-200", where("lost"));
		assertEquals("m:r.co0.u100 0-100", where("lost.s100"));
	}

	/** "I kept these", answered about the copy. */
	@Test
	public void anAnswerIsAboutTheOrder()
	{
		twoCopies();
		line(90, choice("k", DecisionOp.NONE, 90).type(DecisionType.DISMISS).key("held:560:f:b:0+f:c:4").build());
		mergedForGood();
		assertEquals("held:560:f:a:0+f:c:4", choices().get("k").getKey());
		assertEquals(1, choices().size());
	}

	// ------------------------------------------------------------------ what the player says

	/** One order that filled further, or one that was placed again: two records, until the player says that it's one. */
	@Test
	public void theyStayTwoUntilThePlayerSaysSo()
	{
		grown();
		line(70, choice("w", DecisionOp.WRITEOFF, 70).ref("f:a:1").from(0L).to(200L).build());
		assertEquals(0, merge());
		line(90, oneOrder("one", "a", 90));
		mergedForGood();
		assertEquals("it has all units already", 1, fillsOf("b").size());
		assertEquals("f:b:0 100-300", where("w"));
		assertNull("only the answer says so: it can be taken back", trades().get("a").copyOf());
		line(100, oneOrder("one", "a", 90).toBuilder().revertedAt(100L).build());
		assertEquals(0, merge());
	}

	/** The PC that has the deleted one went on with the order before it heard: those units go to the one that counts. */
	@Test
	public void theDeletedOneGrows()
	{
		grown();
		line(90, oneOrder("one", "a", 90));
		assertEquals(0, merge());
		line(99, trade("a", 10, 99, 900, TradeState.CANCELLED).toBuilder().spent(88_500).build());
		line(98, fill("a", 2, 20, 98, 100, 9_500));
		line(99, fill("a", 3, 99, 99, 500, 50_000));
		line(99, choice("w", DecisionOp.WRITEOFF, 99).ref("f:a:3").from(0L).to(500L).build());
		mergedForGood();
		assertEquals(Arrays.asList("0: 400 for 38500 at 60", "1: 500 for 50000 at 99"), fillsOf("b"));
		assertEquals(900, trades().get("b").getFilledQty());
		assertEquals(88_500, trades().get("b").getSpent());
		assertEquals(TradeState.CANCELLED, trades().get("b").getState());
		assertEquals("f:b:1 0-500", where("w"));
	}

	/** They filled on both PCs while the other one wasn't logged in: the answer was wrong, and units would be missing. */
	@Test
	public void anAnswerThatDoesntFitAnyMore()
	{
		grown();
		line(90, oneOrder("one", "a", 90));
		line(99, trade("a", 10, 99, 900, TradeState.ACTIVE).toBuilder().spent(89_000).build());
		line(99, fill("a", 2, 99, 99, 600, 60_000)); // (it saw it with 300 to the last moment, the other one with 400 at 60)
		mergedForGood();
		assertEquals("taken back", where("one"));
		assertEquals(1, fillsOf("b").size());
	}

	/** Answered on two PCs apart, when each had seen the other record with fewer units: one of them still counts. */
	@Test
	public void eachWasDeletedForTheOther()
	{
		grown();
		line(90, oneOrder("one", "a", 90));
		line(91, oneOrder("other", "b", 91));
		mergedForGood();
		assertEquals("one is taken back", 1, Arrays.asList(where("one"), where("other")).stream().filter("taken back"::equals).count());
	}

	/**
	 * The player removed the record with fewer units on its PC, and says on the other one that both are one order, before either hears of the
	 * other. That record began first, so the order is that one's: it isn't deleted by what was said when it had a few units.
	 */
	@Test
	public void theOneThatBeganFirstWasDeletedByHand()
	{
		DecisionRecord gone = choice("gone", DecisionOp.DELETE_TRADE, 85).tradeId("a").build();
		// it is known when they are joined, or comes later, or never
		for (int known : new int[]{0, 1, 2})
		{
			lines.clear();
			line(20, trade("a", 10, 20, 300, TradeState.ACTIVE).toBuilder().spent(29_000).build());
			line(10, fill("a", 0, 10, 10, 100, 10_000));
			line(20, fill("a", 1, 20, 20, 200, 19_000));
			line(60, trade("b", 60, 60, 400, TradeState.ACTIVE).toBuilder().spent(38_500).build());
			line(60, fill("b", 0, 59, 60, 400, 38_500)); // (its PC had never seen the account before)
			if (known == 0)
			{
				line(85, gone);
			}
			line(90, oneOrder("one", "a", 90));
			mergedForGood();
			if (known == 1)
			{
				line(85, gone);
				mergedForGood();
			}
			assertEquals("a", trades().get("b").copyOf());
			assertEquals(400, trades().get("a").getFilledQty());
			assertEquals("nothing deletes it", Collections.emptyList(), choices().values().stream().filter(DecisionRecord::isActive).collect(Collectors.toList()));
			line(120, choice("later", DecisionOp.DELETE_TRADE, 120).tradeId("a").build());
			assertEquals("the whole order is deleted", 0, merge());
		}
	}

	/** "Both orders are real" holds, also when it looks like one order afterwards. */
	@Test
	public void thePlayerSaysTheyAreTwo()
	{
		twoCopies();
		DecisionRecord two = DecisionRecord.builder().id("two").account(ACCOUNT).type(DecisionType.DISMISS).key("broken:560:a+b").madeAt(90)
			.modifiedAt(90L).origin(Origin.USER).build();
		line(90, two);
		assertEquals(0, merge());
		line(95, two.toBuilder().revertedAt(95L).build());
		mergedForGood();
		assertEquals("a", trades().get("b").copyOf());
	}

	// ------------------------------------------------------------------ at random

	/** By unit of an order, the choices in force that take it; of all records, only the last one. */
	private Map<Long, String> takenBy(String only)
	{
		Map<String, Long> start = new LinkedHashMap<>();
		for (String t : trades().keySet())
		{
			long at = 0;
			for (FillRecord f : lines.stream().map(StoredRecord::getRecord).filter(r -> r instanceof FillRecord && ((FillRecord) r).getTradeId().equals(t))
				.map(r -> (FillRecord) r).sorted(java.util.Comparator.comparingInt(FillRecord::getSeq)).collect(Collectors.toList()))
			{
				start.put(f.ref(), at);
				at += f.getQty();
			}
		}
		Map<Long, String> out = new java.util.TreeMap<>();
		choices().values().stream().filter(d -> d.isActive() && start.containsKey(d.getRef()) && (only == null || d.getRef().startsWith("f:" + only + ":")))
			.sorted(java.util.Comparator.comparingLong(Edits::changedAt)).forEach(d ->
			{
				String id = d.getId().contains(".s") ? d.getId().substring(0, d.getId().indexOf(".s")) : d.getId();
				for (long u = d.getFrom(); u < d.getTo(); u++)
				{
					out.merge(start.get(d.getRef()) + u, id, (x, y) -> only == null ? y : x + " and " + y);
				}
			});
		return out;
	}

	private String asItIs()
	{
		return trades() + "\n" + choices() + "\n" + trades().keySet().stream().map(t -> t + fillsOf(t)).collect(Collectors.toList());
	}

	private void restart(List<StoredRecord> from, Map<String, String> journals)
	{
		lines.clear();
		lines.addAll(from);
		journalOf.clear();
		journalOf.putAll(journals);
	}

	/**
	 * Two or three records of one order, found further along or as it was left, with choices on the units of each; the player says "one order"
	 * where he is asked. Every unit counts once, the last choice about it is in force, a second look changes nothing, another PC writes the
	 * same, and what a kill cuts off comes at the next look.
	 */
	@Test
	public void atRandom()
	{
		int answered = 0;
		for (int seed = 1; seed <= 400; seed++)
		{
			java.util.Random rnd = new java.util.Random(seed * 101L);
			restart(new ArrayList<>(), new LinkedHashMap<>());
			now = 10_000_000;
			int steps = 4 + rnd.nextInt(6), records = 2 + rnd.nextInt(2), at = 0;
			long[] units = new long[steps + 1], gp = new long[steps + 1];
			for (int i = 1; i <= steps; i++)
			{
				units[i] = Math.min(999, units[i - 1] + 1 + rnd.nextInt(120));
				gp[i] = gp[i - 1] + (units[i] - units[i - 1]) * (95 + rnd.nextInt(6));
			}
			int k = 0;
			for (int n = 0; n < records; n++)
			{
				String id = String.valueOf((char) ('a' + n));
				// (what the one before saw last, or later)
				int first = Math.min(steps, n == 0 ? 1 : at + rnd.nextInt(2)), had = 0, seq = 0;
				for (at = first; ; at = Math.min(steps, at + 1 + rnd.nextInt(2)))
				{
					FillRecord f = fill(id, seq++, at == first && n > 0 ? 0 : at * 1000L, at * 1000L, units[at] - units[had], gp[at] - gp[had]);
					line(at * 1000L, f);
					had = at;
					for (long u = rnd.nextInt((int) f.getQty()); u < f.getQty() && rnd.nextInt(3) > 0; u += 1 + rnd.nextInt((int) f.getQty()))
					{
						long until = Math.min(f.getQty(), u + 1 + rnd.nextInt((int) f.getQty())), when = 100_000 + 100 * k++;
						String c = "w" + k;
						boolean moved = rnd.nextBoolean();
						line(when, (moved ? choice(c, DecisionOp.TRANSFER, when).toAccount(LINKED) : choice(c, DecisionOp.WRITEOFF, when)).ref(f.ref())
							.from(u).to(until).revertedAt(rnd.nextInt(5) == 0 ? (Long) (when + 1) : null).build());
						if (moved && rnd.nextBoolean())
						{
							journalOf.put("l" + k, LINKED);
							line(when + 10, choice("l" + k, DecisionOp.WRITEOFF, when + 10).account(LINKED).ref("m:" + c + ".in").from((until - u) / 2)
								.to(until - u).build());
						}
						u = until;
					}
					if (at == steps || rnd.nextInt(3) == 0)
					{
						break;
					}
				}
				line(at * 1000L, trade(id, first * 1000L, at * 1000L, units[at], TradeState.ACTIVE).toBuilder().spent(gp[at]).build());
			}
			Map<Long, String> wanted = takenBy(null);
			merge();
			for (int n = 0; n < 2; n++)
			{
				java.util.Set<String> gone = choices().values().stream().filter(d -> d.getOp() == DecisionOp.DELETE_TRADE).map(DecisionRecord::getTradeId)
					.collect(Collectors.toSet());
				List<TradeRecord> left = trades().values().stream().filter(t -> t.copyOf() == null && !gone.contains(t.getId()))
					.sorted(java.util.Comparator.comparingLong(TradeRecord::getFilledQty)).collect(Collectors.toList());
				if (left.size() > 1)
				{
					String x = left.get(0).getId(), y = left.get(1).getId();
					line(200_000 + n, choice("one" + n, DecisionOp.DELETE_TRADE, 200_000 + n).tradeId(x)
						.key("broken:560:" + (x.compareTo(y) < 0 ? x + "+" + y : y + "+" + x)).build());
					answered++;
				}
			}
			List<StoredRecord> before = new ArrayList<>(lines);
			Map<String, String> journals = new LinkedHashMap<>(journalOf);
			List<StoredRecord> all = look();
			all.forEach(this::journal);
			String end = asItIs(), what = "seed " + seed + "\n" + end;
			Map<String, TradeRecord> trades = trades();
			Map<String, DecisionRecord> choices = choices();
			java.util.Set<String> gone = choices().values().stream().filter(d -> d.isActive() && d.getOp() == DecisionOp.DELETE_TRADE)
				.map(DecisionRecord::getTradeId).collect(Collectors.toSet());
			List<TradeRecord> left = trades().values().stream().filter(t -> t.copyOf() == null && !gone.contains(t.getId())).collect(Collectors.toList());
			assertEquals(what, 1, left.size());
			assertEquals(what, units[at], left.get(0).getFilledQty());
			assertEquals(what, wanted, takenBy(left.get(0).getId()));
			assertEquals(what, 0, merge());
			Map<String, String> after = new LinkedHashMap<>(journalOf);
			for (int n = 0; n < all.size(); n++)
			{
				restart(before, after);
				all.subList(0, n).forEach(this::journal);
				merge();
				assertEquals("killed after " + n + ", seed " + seed, end, asItIs());
			}
			restart(before, journals);
			Collections.shuffle(lines, rnd);
			now = 20_000_000;
			merge();
			assertEquals("another PC, seed " + seed, trades, trades());
			assertEquals("another PC, seed " + seed, choices, choices());
		}
		assertTrue(answered + " answers", answered > 100);
	}
}
