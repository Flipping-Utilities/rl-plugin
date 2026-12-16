package com.flippingutilities.v2.model;

import java.util.Arrays;
import java.util.List;

/** One valid, fully populated sample of every record kind (shared by codec and validator tests). */
final class Samples
{
	static final String ACC = "1234567890123456789";
	static final long T0 = 1767225600000L; // 2026-01-01

	private Samples()
	{
	}

	static TradeRecord trade()
	{
		return TradeRecord.builder().id("7f1c2d3e-0000-4000-8000-000000000001").account(ACC).itemId(4151).buy(true)
			.slot(3).offerPrice(1_500_000L).totalQty(10).filledQty(10).spent(14_999_997).state(TradeState.COMPLETE)
			.createdAt(T0).updatedAt(T0 + 60_000).ticksToFirstFill(4).source("plugin").note("hi").excluded(false)
			.deleted(false).pool(Pool.MERCH).modifiedAt(T0 + 60_000).build();
	}

	static FillRecord fill()
	{
		return FillRecord.builder().tradeId("7f1c2d3e-0000-4000-8000-000000000001").seq(0).account(ACC).itemId(4151)
			.buy(true).qty(10).spent(14_999_997).atMin(T0 + 1_000).atMax(T0 + 60_000).quality(Quality.LIVE).build();
	}

	static MovementRecord movement()
	{
		return MovementRecord.builder().id("mv-1").account(ACC).itemId(561).qty(-100).value(null)
			.type(MovementKind.CONSUMED).at(T0).pool(Pool.FLIP).origin(Origin.LIVE).note(null).modifiedAt(T0).build();
	}

	static TransactionRecord flip()
	{
		return TransactionRecord.builder().id("tx-1").account(ACC).type(TxKind.FLIP).method(Method.V2)
			.input(Leg.of("f:b1:0", 0, 6)).input(Leg.of("f:b2:0", 0, 4)).output(Leg.of("f:s1:0", 0, 10))
			.cost(1000L).proceeds(1200L).tax(20).profit(180L).openedAt(T0).closedAt(T0 + 60_000)
			.provenance("fifo@1").createdAt(T0 + 60_001).build();
	}

	/** Torva-like tree: product <- (damaged + components <- chestplate making 3), one component left over. */
	static TransactionRecord recipe()
	{
		RecipeNode components = RecipeNode.builder().itemId(200).qty(2).produced(3).leg(1).otherCost(1_000_000)
			.leftover("m:craft-1").build();
		RecipeNode root = RecipeNode.builder().itemId(100).qty(1).leg(0).child(components).build();
		return TransactionRecord.builder().id("tx-r").type(TxKind.RECIPE).method(Method.USER)
			.input(Leg.of("f:damaged:0", 0, 1)).input(Leg.of("f:chest:0", 0, 1)).output(Leg.of("f:sale:0", 0, 1))
			.make(Leg.of("m:craft-1", 0, 1)).cost(30_000_000L).proceeds(50_000_000L).tax(1_000_000).otherCost(1_000_000)
			.retained(4_333_334).profit(22_333_334L).openedAt(T0).closedAt(T0 + 1).tree(root)
			.provenance("decision:d-1").build();
	}

	static TransactionRecord awaitingRebuy()
	{
		return TransactionRecord.builder().id("tx-short").type(TxKind.REVERSE).state(TxState.AWAITING_REBUY)
			.method(Method.USER).output(Leg.of("f:s1:0", 0, 1)).proceeds(60_000_000L).tax(1_200_000)
			.openedAt(T0).closedAt(T0).provenance("decision:d-2").build();
	}

	static TransactionRecord writeoff(WriteoffMode mode)
	{
		return TransactionRecord.builder().id("tx-w").type(TxKind.WRITEOFF).method(Method.USER).pool(Pool.PERSONAL)
			.input(Leg.of("f:b1:0", 0, 1)).cost(5_000L).proceeds(0L)
			.profit(mode == WriteoffMode.LOSS ? -5_000L : 0L).writeoffMode(mode).reason("gone").closedAt(T0).build();
	}

	static TransactionRecord produced(ProducedMode mode)
	{
		TransactionRecord.TransactionRecordBuilder b = TransactionRecord.builder().id("tx-p").type(TxKind.PRODUCED)
			.method(Method.V2).output(Leg.of("f:s1:0", 0, 1000)).proceeds(200_000L).tax(4_000).producedMode(mode)
			.closedAt(T0).provenance("policy:pol-1");
		switch (mode)
		{
			case NONE:
				return b.cost(196_000L).profit(0L).build();
			case ZERO:
				return b.cost(0L).profit(196_000L).build();
			default:
				return b.unitValue(150L).cost(150_000L).profit(46_000L).build();
		}
	}

	static VoidRecord voidRec()
	{
		return VoidRecord.builder().transactionId("tx-1").at(T0).reason("decision").by("d-1").build();
	}

	static DecisionRecord swap()
	{
		return DecisionRecord.builder().id("d-2").account(ACC).type(DecisionType.EDIT).op(DecisionOp.SWAP_REVERSE)
			.ref("f:s1:0").from(0L).to(1L).addRef("f:b3:0").cascade(true).pinned(true).madeAt(T0)
			.origin(Origin.USER).modifiedAt(T0).build();
	}

	static DecisionRecord rule()
	{
		Rule rule = Rule.builder().when(Rule.Predicate.builder().item(561).buy(true).minQty(100L).build())
			.policy(PolicyType.CONSUMED).build();
		return DecisionRecord.builder().id("d-3").type(DecisionType.RULE).op(DecisionOp.POLICY).rule(rule)
			.applyTo(ApplyTo.FUTURE_AND_PAST).since(T0).pinned(true).madeAt(T0).origin(Origin.USER).build();
	}

	static AccountRecord account()
	{
		return AccountRecord.builder().id(ACC).game("osrs").name(new AccountRecord.NameSince("Old name", T0))
			.name(new AccountRecord.NameSince("New name", T0 + 1)).group("grp-1").modifiedAt(T0).build();
	}

	static GroupRecord group()
	{
		return GroupRecord.builder().id("grp-1").name("Main + alts").member(ACC).member("987654321").modifiedAt(T0)
			.build();
	}

	static PolicyRecord merchNext()
	{
		return PolicyRecord.builder().id("pol-2").account(ACC).itemId(11832).type(PolicyType.MERCH_NEXT).count(50L)
			.since(T0).applyTo(ApplyTo.FUTURE).modifiedAt(T0).build();
	}

	static PolicyRecord sell()
	{
		return PolicyRecord.builder().id("pol-3").account(ACC).itemId(11832).type(PolicyType.SELL)
			.addPool(Pool.MERCH).addPool(Pool.FLIP).since(T0).applyTo(ApplyTo.FUTURE).build();
	}

	static SuggestionRecord suggestion()
	{
		List<String> anchors = Arrays.asList("trade-b", "trade-a");
		DecisionRecord guess = DecisionRecord.builder().type(DecisionType.ANSWER).op(DecisionOp.RECIPE)
			.key(SuggestionRecord.key("recipe", 100, anchors)).ref("f:trade-a:0").from(0L).to(1L)
			.tree(RecipeNode.builder().itemId(100).qty(1).leg(0).build()).build();
		return SuggestionRecord.builder().key(SuggestionRecord.key("recipe", 100, anchors)).detector("recipe")
			.itemId(100).account(ACC).anchors(anchors).gp(-12_000_000L).confidence(Confidence.SURE)
			.origin(Origin.MIGRATION).createdAt(T0).guess(guess).build();
	}

	static HeaderRecord header()
	{
		return HeaderRecord.builder().version(Schema.VERSION).account(ACC).month("2026-01").createdAt(T0).app("2.0.0")
			.build();
	}

	static List<LedgerRecord> all()
	{
		return Arrays.asList(header(), trade(), fill(), movement(), flip(), recipe(), awaitingRebuy(),
			writeoff(WriteoffMode.LOSS), writeoff(WriteoffMode.CLOSE), produced(ProducedMode.NONE),
			produced(ProducedMode.ZERO), produced(ProducedMode.MARKET), voidRec(), swap(), rule(), account(), group(),
			merchNext(), sell(), suggestion());
	}
}
