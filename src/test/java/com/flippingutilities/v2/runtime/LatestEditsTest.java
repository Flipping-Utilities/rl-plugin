package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.RecipeNode;
import com.flippingutilities.v2.model.RecordValidator;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.model.WriteoffMode;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.Test;

import static org.junit.Assert.*;

/** Which of several lines about one trade or choice stands ({@link LatestEdits}), and a closing of 1.x stock that collides. */
public class LatestEditsTest
{
	private static final int[] ITEM = {4151};

	private final LatestEdits edits = new LatestEdits();
	private long position;

	private void line(LedgerRecord r, boolean own, long arrivedAt)
	{
		edits.line(r, own, arrivedAt, position++, ITEM);
	}

	private static TradeRecord.TradeRecordBuilder trade()
	{
		return TradeRecord.builder().id("t").itemId(4151).buy(true).totalQty(5).filledQty(5).spent(50).state(TradeState.COMPLETE)
			.createdAt(900).updatedAt(1_000);
	}

	private TradeRecord again()
	{
		List<LatestEdits.Again> out = edits.overruled();
		return out.isEmpty() ? null : (TradeRecord) out.get(0).record;
	}

	/** 1.x's marks have no time of their own. They win over a value nobody ever set, whichever mark it is. */
	@Test
	public void aMarkOf1xStandsOverNothingSet()
	{
		for (TradeRecord marked : Arrays.asList(trade().excluded(true).build(), trade().deleted(true).build(), trade().note("mine").build()))
		{
			LatestEdits e = new LatestEdits();
			e.line(marked, true, 1_000, 0, ITEM);
			e.line(trade().filledQty(5).build(), false, 1_000, 1, ITEM);
			assertEquals(marked.toString(), 1, e.overruled().size());
			TradeRecord x = (TradeRecord) e.overruled().get(0).record;
			assertEquals(marked.isExcluded(), x.isExcluded());
			assertEquals(marked.isDeleted(), x.isDeleted());
			assertEquals(marked.getNote(), x.getNote());
			assertEquals("the site has to see it is newer than nothing", Long.valueOf(1_000), x.getModifiedAt());
			// written again: nothing more to do
			e.line(x, true, 5_000, 2, ITEM);
			assertTrue(e.overruled().isEmpty());
		}
		assertEquals("so it goes up", Long.valueOf(1_000), ((TradeRecord) LatestEdits.dated(trade().excluded(true).build())).getModifiedAt());
		TradeRecord plain = trade().build();
		assertSame("nothing to say about the others", plain, LatestEdits.dated(plain));
	}

	/** An edit made since, on the site or another PC, stands: also one that takes the mark off. */
	@Test
	public void aLaterEditStands()
	{
		line(trade().excluded(true).build(), true, 1_000);
		line(trade().modifiedAt(9_000L).build(), false, 9_000);
		assertNull(again());
	}

	/** What the offer did meanwhile stays, whoever marked it. */
	@Test
	public void theFactsOfTheLaterLineStay()
	{
		line(trade().excluded(true).modifiedAt(2_000L).build(), true, 2_000);
		line(trade().filledQty(7).totalQty(7).spent(70).updatedAt(3_000).build(), false, 3_000);
		TradeRecord x = again();
		assertTrue(x.isExcluded());
		assertEquals(7, x.getFilledQty());
		assertEquals(3_000, x.getUpdatedAt());
	}

	/** The engine goes by the line that arrived last, wherever it is in the journal. */
	@Test
	public void theOrderOfReadingDoesntMatter()
	{
		line(trade().modifiedAt(9_000L).build(), true, 9_000);
		line(trade().excluded(true).modifiedAt(2_000L).build(), false, 2_000);
		assertNull(again());
	}

	private static DecisionRecord recipe(boolean several)
	{
		RecipeNode.RecipeNodeBuilder part = RecipeNode.builder().itemId(1).qty(2).leg(0), tree = RecipeNode.builder().itemId(2).qty(2);
		if (several)
		{
			part.weight(3).coProduct(new RecipeNode.CoProduct(3, 1, "m:d.co1", 5));
			tree.weight(1).coProduct(new RecipeNode.CoProduct(4, 1, "m:d.co0", 7));
		}
		return DecisionRecord.builder().id("d").type(DecisionType.EDIT).op(DecisionOp.RECIPE).ref("f:t:0").from(0L).to(2L).madeAt(5_000)
			.tree(tree.child(part.build()).build()).build();
	}

	/** The same edit, cut or older: ours is written again as it was. */
	@Test
	public void aCutOrOlderChoiceDoesntStand()
	{
		DecisionRecord ours = recipe(true);
		line(ours, true, 5_000);
		line(recipe(false), false, 6_000);
		assertEquals(ours, edits.overruled().get(0).record);
		assertTrue(edits.overruled().get(0).cut);
		line(ours, true, 7_000);
		assertTrue(edits.overruled().isEmpty());
		line(recipe(false).toBuilder().madeAt(4_000).build(), false, 7_500);
		assertEquals("older", ours, edits.overruled().get(0).record);
		assertFalse(edits.overruled().get(0).cut);
		line(ours.toBuilder().to(1L).modifiedAt(6_000L).build(), false, 8_000);
		assertTrue("edited since", edits.overruled().isEmpty());
	}

	/** The recipe is whole wherever it is read first, also when another PC made it and the site read it whole later. */
	@Test
	public void theWholeRecipeStandsOverItsCutCopy()
	{
		for (boolean own : new boolean[]{true, false})
		{
			for (boolean cutFirst : new boolean[]{true, false})
			{
				LatestEdits e = new LatestEdits();
				e.line(recipe(!cutFirst), !cutFirst && own, 5_000, 0, ITEM);
				e.line(recipe(cutFirst), cutFirst && own, 6_000, 1, ITEM);
				List<LatestEdits.Again> out = e.overruled();
				assertEquals(cutFirst, out.isEmpty());
				if (!cutFirst)
				{
					assertEquals(recipe(true), out.get(0).record);
				}
			}
		}
	}

	/** Two PCs changed the same version at the same moment: the site has the one it got first, and that one stands on both. */
	@Test
	public void ofTwoEditsOfOneMomentTheSitesStands()
	{
		DecisionRecord ours = recipe(false).toBuilder().to(1L).modifiedAt(9_000L).build(), sites = ours.toBuilder().revertedAt(9_000L).build();
		for (boolean oursFirst : new boolean[]{true, false})
		{
			for (long arrived : new long[]{8_000, 9_500})
			{
				LatestEdits e = new LatestEdits();
				e.line(oursFirst ? ours : sites, oursFirst, oursFirst ? 9_000 : arrived, 0, ITEM);
				e.line(oursFirst ? sites : ours, !oursFirst, oursFirst ? arrived : 9_000, 1, ITEM);
				assertEquals("only when ours is the last line", arrived == 9_500, e.overruled().isEmpty());
				if (arrived == 8_000)
				{
					LatestEdits.Again x = e.overruled().get(0);
					assertEquals(sites, x.record);
					assertFalse("not a cut copy of ours", x.cut);
					// written again, by a clock that is behind that line
					e.line(x.record, true, Math.max(1_000, x.after), 2, ITEM);
					assertTrue("once", e.overruled().isEmpty());
				}
				e.line(ours.toBuilder().modifiedAt(9_001L).build(), true, 9_600, 3, ITEM);
				assertTrue("what we say after that counts", e.overruled().isEmpty());
			}
		}
		line(trade().excluded(true).modifiedAt(9_000L).build(), true, 9_000);
		line(trade().note("n").modifiedAt(9_000L).build(), false, 8_000);
		line(trade().excluded(true).modifiedAt(9_000L).filledQty(7).totalQty(7).spent(70).build(), true, 9_100);
		TradeRecord x = again();
		assertFalse(x.isExcluded());
		assertEquals("n", x.getNote());
		assertEquals("what the offer did here stays", 7, x.getFilledQty());
		line(x, true, 9_200);
		assertNull(again());
	}

	/** Lines from a PC whose clock is ahead arrived in the future: what is written again after them comes after them, so once. */
	@Test
	public void afterALineFromTheFuture()
	{
		line(trade().excluded(true).modifiedAt(2_000L).build(), true, 2_000);
		line(trade().filledQty(5).build(), false, 90_000_000);
		LatestEdits.Again x = edits.overruled().get(0);
		assertEquals(90_000_000, x.after);
		line(x.record, true, x.after);
		assertTrue(edits.overruled().isEmpty());
	}

	/** 1.x's closing of old stock has no numbers to keep without its lots: it closes the units nobody else holds. */
	@Test
	public void aClosingOnUnitsAnotherResultHolds()
	{
		TransactionRecord x = TransactionRecord.builder().id("lc-1").type(TxKind.WRITEOFF).method(Method.LEGACY).writeoffMode(WriteoffMode.CLOSE)
			.provenance("legacy@1").input(Leg.of("f:a:0", 0, 100)).input(Leg.of("f:b:0", 0, 50)).cost(1_500L).proceeds(0L).profit(0L)
			.openedAt(1L).closedAt(2L).createdAt(2L).build();
		assertFalse("why it can't go without its lots", RecordValidator.problems(LedgerSync.numbersOnly(x, ".n")).isEmpty());
		Map<String, List<long[]>> taken = new HashMap<>();
		taken.put("f:a:0", Arrays.asList(new long[]{70, 80}, new long[]{0, 10}));
		TransactionRecord rest = LedgerSync.withoutTaken(x, taken, ".n");
		assertEquals(Collections.emptyList(), RecordValidator.problems(rest));
		assertEquals(Arrays.asList(Leg.of("f:a:0", 10, 70), Leg.of("f:a:0", 80, 100), Leg.of("f:b:0", 0, 50)), rest.getInputs());
		assertEquals("lc-1.n", rest.getId());
		assertEquals(Long.valueOf(1_300), rest.getCost());
		taken.put("f:a:0", Collections.singletonList(new long[]{0, 100}));
		taken.put("f:b:0", Collections.singletonList(new long[]{0, 60}));
		assertNull("all of it is somebody's", LedgerSync.withoutTaken(x, taken, ".n"));
	}
}
