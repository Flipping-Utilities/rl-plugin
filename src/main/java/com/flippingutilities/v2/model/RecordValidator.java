package com.flippingutilities.v2.model;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Invariants that need only the record itself (docs/v2/records.md, "Validation"). Cross-record checks (refs exist,
 * leg values equal the stored totals, causality, no unit used twice, one group per account) need the sources and
 * belong to the engine (W2) and the site validator (W7).
 * <p>
 * {@link #problems} returns human-readable problems, empty when the record is valid.
 */
public final class RecordValidator
{
	private RecordValidator()
	{
	}

	public static boolean isValid(LedgerRecord r)
	{
		return problems(r).isEmpty();
	}

	public static void requireValid(LedgerRecord r)
	{
		List<String> p = problems(r);
		if (!p.isEmpty())
		{
			throw new IllegalArgumentException(r.kind() + " record invalid: " + String.join("; ", p));
		}
	}

	public static List<String> problems(LedgerRecord r)
	{
		List<String> p = new ArrayList<>();
		if (r instanceof TradeRecord)
		{
			trade((TradeRecord) r, p);
		}
		else if (r instanceof FillRecord)
		{
			fill((FillRecord) r, p);
		}
		else if (r instanceof MovementRecord)
		{
			movement((MovementRecord) r, p);
		}
		else if (r instanceof TransactionRecord)
		{
			transaction((TransactionRecord) r, p);
		}
		else if (r instanceof VoidRecord)
		{
			id(p, "transaction id", ((VoidRecord) r).getTransactionId());
		}
		else if (r instanceof DecisionRecord)
		{
			decision((DecisionRecord) r, p, true);
		}
		else if (r instanceof AccountRecord)
		{
			account((AccountRecord) r, p);
		}
		else if (r instanceof GroupRecord)
		{
			group((GroupRecord) r, p);
		}
		else if (r instanceof PolicyRecord)
		{
			policy((PolicyRecord) r, p);
		}
		else if (r instanceof SuggestionRecord)
		{
			suggestion((SuggestionRecord) r, p);
		}
		else if (r instanceof HeaderRecord)
		{
			check(p, ((HeaderRecord) r).getVersion() >= 1, "header version must be >= 1");
		}
		return p;
	}

	// ------------------------------------------------------------------ facts

	private static void trade(TradeRecord t, List<String> p)
	{
		id(p, "id", t.getId());
		check(p, t.getItemId() >= 0, "itemId must be >= 0");
		check(p, t.getTotalQty() >= 0, "totalQty must be >= 0");
		check(p, t.getFilledQty() >= 0, "filledQty must be >= 0");
		check(p, t.getTotalQty() == 0 || t.getFilledQty() <= t.getTotalQty(), "filledQty must be <= totalQty");
		check(p, t.getSpent() >= 0, "spent must be >= 0");
		check(p, t.getFilledQty() > 0 || t.getSpent() == 0, "spent must be 0 when nothing is filled");
		check(p, t.getState() != null, "state is required");
		check(p, t.getCreatedAt() >= 0 && t.getUpdatedAt() >= 0, "times must be >= 0");
		check(p, t.getOfferPrice() == null || t.getOfferPrice() >= 0, "offerPrice must be >= 0");
	}

	private static void fill(FillRecord f, List<String> p)
	{
		id(p, "trade id", f.getTradeId());
		check(p, f.getSeq() >= 0, "seq must be >= 0");
		check(p, f.getQty() > 0, "qty must be > 0");
		check(p, f.getSpent() >= 0, "spent must be >= 0");
		check(p, f.getAtMin() >= 0, "atMin must be >= 0");
		check(p, f.getAtMin() <= f.getAtMax(), "atMin must be <= atMax");
		check(p, f.getQuality() != null, "quality is required");
	}

	private static void movement(MovementRecord m, List<String> p)
	{
		id(p, "id", m.getId());
		check(p, m.getQty() != 0, "qty must not be 0");
		check(p, m.getValue() == null || m.getValue() >= 0, "value must be >= 0 (null = unknown)");
		check(p, m.getType() != null, "type is required");
		if (m.getType() != null)
		{
			switch (m.getType())
			{
				case OPENING:
				case PRODUCED:
				case CRAFT:
					check(p, m.getQty() > 0, m.getType().wire() + " movements are inflows");
					break;
				case ALCH:
				case CONSUMED:
				case DROP:
					check(p, m.getQty() < 0, m.getType().wire() + " movements are outflows");
					break;
				default:
					break;
			}
			check(p, m.getType() != MovementKind.ALCH || m.getValue() != null, "an alch has a known value");
		}
	}

	// ------------------------------------------------------------------ transactions

	private static void transaction(TransactionRecord x, List<String> p)
	{
		id(p, "id", x.getId());
		if (x.getType() == null || x.getMethod() == null)
		{
			p.add("type and method are required");
			return;
		}
		TxKind kind = x.getType();
		boolean legacy = x.getMethod() == Method.LEGACY;
		boolean open = x.isOpen();

		legs(x, p);
		check(p, x.getTax() >= 0, "tax must be >= 0");
		check(p, x.getRetained() >= 0, "retained must be >= 0");
		check(p, x.getCost() == null || x.getCost() >= 0, "cost must be >= 0 (null = unknown)");
		check(p, x.getProceeds() == null || x.getProceeds() >= 0, "proceeds must be >= 0 (null = unknown)");
		check(p, x.getOpenedAt() == null || open || x.getOpenedAt() <= x.getClosedAt(), "openedAt must be <= closedAt");
		check(p, !open || kind == TxKind.REVERSE, "only a reverse flip can be awaiting_rebuy");
		check(p, x.getWriteoffMode() == null || kind == TxKind.WRITEOFF, "writeoffMode is for writeoffs only");
		check(p, (x.getProducedMode() == null && x.getUnitValue() == null) || kind == TxKind.PRODUCED,
			"producedMode/unitValue are for produced only");
		check(p, x.getTree() == null || kind == TxKind.RECIPE, "tree is for recipes only");
		check(p, x.getMakes().isEmpty() || kind == TxKind.RECIPE, "only recipes make craft lots");
		check(p, x.getRetained() == 0 || !x.getMakes().isEmpty(), "retained cost needs crafted lots");
		for (Leg l : x.getMakes())
		{
			check(p, Refs.isMovement(l.getRef()), "crafted lots are movements: " + l);
		}

		boolean equalQty = !legacy || (!x.getInputs().isEmpty() && !x.getOutputs().isEmpty());
		switch (kind)
		{
			case FLIP:
				check(p, legacy || !x.getInputs().isEmpty(), "a flip has inputs (unfunded units are not stored)");
				check(p, legacy || !x.getOutputs().isEmpty(), "a flip has outputs");
				check(p, !equalQty || x.inputQty() == x.outputQty(), "input and output units must match");
				break;
			case REVERSE:
				check(p, !x.getOutputs().isEmpty(), "a reverse flip has outputs (the sale)");
				if (open)
				{
					check(p, x.getInputs().isEmpty(), "awaiting_rebuy has no inputs");
					check(p, x.getCost() == null && x.getProfit() == null, "awaiting_rebuy has unknown cost and profit");
				}
				else
				{
					check(p, legacy || !x.getInputs().isEmpty(), "a closed reverse flip has the re-buy as input");
					check(p, !equalQty || x.inputQty() == x.outputQty(), "input and output units must match");
				}
				break;
			case RECIPE:
				check(p, legacy || !x.getInputs().isEmpty(), "a recipe has inputs");
				check(p, legacy || !x.getOutputs().isEmpty() || !x.getMakes().isEmpty(), "a recipe outputs or makes");
				if (x.getTree() != null)
				{
					tree(x, p);
				}
				break;
			case ALCH:
			case TRADE:
			case TRANSFER:
				check(p, !x.getInputs().isEmpty() && !x.getOutputs().isEmpty(), kind.wire() + " has inputs and outputs");
				check(p, x.inputQty() == x.outputQty(), "input and output units must match");
				for (Leg l : x.getOutputs())
				{
					check(p, Refs.isMovement(l.getRef()), kind.wire() + " outputs are movements: " + l);
				}
				check(p, kind != TxKind.TRANSFER || x.getProfit() == null || x.getProfit() == 0, "a transfer has profit 0");
				break;
			case WRITEOFF:
				check(p, !x.getInputs().isEmpty(), "a writeoff has inputs");
				for (Leg l : x.getOutputs())
				{
					check(p, Refs.isMovement(l.getRef()), "writeoff outputs can only be outflow movements: " + l);
				}
				check(p, x.getWriteoffMode() != null, "writeoffMode is required");
				check(p, x.getProceeds() != null && x.getProceeds() == 0 && x.getTax() == 0, "a writeoff has proceeds 0 and no tax");
				break;
			case PRODUCED:
				check(p, x.getInputs().isEmpty(), "a produced sale has no inputs");
				check(p, !x.getOutputs().isEmpty(), "a produced sale has outputs");
				check(p, x.getProducedMode() != null, "producedMode is required");
				produced(x, p);
				break;
			default:
				break;
		}
		profit(x, p);
	}

	private static void legs(TransactionRecord x, List<String> p)
	{
		List<Leg> all = new ArrayList<>();
		all.addAll(x.getInputs());
		all.addAll(x.getOutputs());
		all.addAll(x.getMakes());
		Map<String, List<Leg>> byRef = new HashMap<>();
		for (Leg l : all)
		{
			if (!Refs.isValid(l.getRef()))
			{
				p.add("bad ref " + l.getRef());
				continue;
			}
			if (l.getFrom() < 0 || l.getFrom() >= l.getTo())
			{
				p.add("bad unit range " + l);
				continue;
			}
			for (Leg o : byRef.computeIfAbsent(l.getRef(), k -> new ArrayList<>()))
			{
				if (o.overlaps(l))
				{
					p.add("overlapping legs " + o + " and " + l);
				}
			}
			byRef.get(l.getRef()).add(l);
		}
	}

	private static void produced(TransactionRecord x, List<String> p)
	{
		ProducedMode mode = x.getProducedMode();
		if (mode == null || x.getProceeds() == null)
		{
			check(p, x.getProceeds() != null, "a produced sale has known proceeds");
			return;
		}
		switch (mode)
		{
			case NONE:
				check(p, x.getCost() != null && x.getCost() == x.getProceeds() - x.getTax(),
					"produced none: cost = proceeds - tax");
				break;
			case ZERO:
				check(p, x.getCost() != null && x.getCost() == 0, "produced zero: cost = 0");
				break;
			case MARKET:
				check(p, x.getUnitValue() != null && x.getUnitValue() >= 0, "produced market: unitValue is required");
				if (x.getUnitValue() != null)
				{
					check(p, x.getCost() != null && x.getCost() == Math.multiplyExact(x.getUnitValue(), x.outputQty()),
						"produced market: cost = unitValue * units");
				}
				break;
			default:
				break;
		}
	}

	private static void profit(TransactionRecord x, List<String> p)
	{
		Long pf = x.getProfit();
		if (x.getType() == TxKind.WRITEOFF && x.getWriteoffMode() == WriteoffMode.CLOSE)
		{
			check(p, pf != null && pf == 0, "writeoff close: profit 0");
			return;
		}
		boolean known = x.getCost() != null && x.getProceeds() != null;
		if (!known)
		{
			check(p, pf == null, "profit must be null when cost or proceeds is unknown");
			return;
		}
		if (pf == null)
		{
			p.add("profit must be set when cost and proceeds are known");
			return;
		}
		long expected;
		try
		{
			expected = Math.addExact(Math.subtractExact(Math.subtractExact(Math.subtractExact(
				x.getProceeds(), x.getTax()), x.getCost()), x.getOtherCost()), x.getRetained());
		}
		catch (ArithmeticException overflow)
		{
			p.add("profit overflows");
			return;
		}
		check(p, pf == expected, "profit " + pf + " != proceeds - tax - cost - otherCost + retained = " + expected);
	}

	private static void tree(TransactionRecord x, List<String> p)
	{
		RecipeNode root = x.getTree();
		Set<Integer> usedLegs = new HashSet<>();
		int[] nodes = {0};
		Set<String> leftovers = new HashSet<>();
		node(root, x.getInputs().size(), new ArrayList<>(), usedLegs, leftovers, nodes, p);
		check(p, nodes[0] <= RecipeNode.MAX_NODES, "recipe tree has more than " + RecipeNode.MAX_NODES + " nodes");
		check(p, usedLegs.size() == x.getInputs().size(), "every input leg belongs to exactly one tree node");
		check(p, sumOtherCost(root) == x.getOtherCost(), "otherCost must be the sum of the tree nodes' otherCost");
		long keptProduct = 0;
		for (Leg l : x.getMakes())
		{
			if (!leftovers.contains(l.getRef()))
			{
				keptProduct += l.qty();
			}
		}
		check(p, root.getQty() == x.outputQty() + keptProduct, "tree root qty must equal the units output or kept");
		Map<String, Long> makeQty = new HashMap<>();
		for (Leg l : x.getMakes())
		{
			makeQty.merge(l.getRef(), l.qty(), Long::sum);
		}
		leftoverQty(root, makeQty, p);
	}

	private static void node(RecipeNode n, int inputCount, List<Integer> ancestors, Set<Integer> usedLegs,
		Set<String> leftovers, int[] nodes, List<String> p)
	{
		nodes[0]++;
		if (ancestors.size() >= RecipeNode.MAX_DEPTH)
		{
			p.add("recipe tree deeper than " + RecipeNode.MAX_DEPTH);
			return;
		}
		if (ancestors.contains(n.getItemId()))
		{
			p.add("recipe cycle: item " + n.getItemId() + " is its own ingredient");
			return;
		}
		check(p, n.getQty() > 0, "node qty must be > 0");
		check(p, n.getProduced() == 0 || n.getProduced() >= n.getQty(), "node produced must be >= qty");
		check(p, !n.getLegs().isEmpty() || !n.getChildren().isEmpty() || n.getOtherCost() != 0,
			"a node needs legs, children or a cost");
		for (int i : n.getLegs())
		{
			check(p, i >= 0 && i < inputCount, "node leg index out of range: " + i);
			check(p, usedLegs.add(i), "input leg " + i + " used by two nodes");
		}
		if (n.getLeftover() != null)
		{
			check(p, Refs.isMovement(n.getLeftover()), "leftover must be a craft movement ref");
			leftovers.add(n.getLeftover());
		}
		coProducts(n, leftovers, p);
		ancestors.add(n.getItemId());
		for (RecipeNode c : n.getChildren())
		{
			node(c, inputCount, ancestors, usedLegs, leftovers, nodes, p);
		}
		ancestors.remove(ancestors.size() - 1);
	}

	/** Co-products of a node (review M22): other items, positive amounts, bounded weights, one craft lot each. */
	private static void coProducts(RecipeNode n, Set<String> lots, List<String> p)
	{
		if (n.getCoProducts().isEmpty())
		{
			check(p, n.getWeight() == 0, "weight is only for nodes with co-products");
			return;
		}
		check(p, n.getCoProducts().size() <= RecipeNode.MAX_CO_PRODUCTS, "more than " + RecipeNode.MAX_CO_PRODUCTS + " co-products");
		check(p, n.getWeight() >= 0 && n.getWeight() <= RecipeNode.MAX_WEIGHT, "node weight out of range");
		long w = Math.max(0, Math.min(n.getWeight(), RecipeNode.MAX_WEIGHT));
		for (RecipeNode.CoProduct c : n.getCoProducts())
		{
			check(p, c.getQty() > 0, "co-product qty must be > 0");
			check(p, c.getItemId() != n.getItemId(), "a co-product is another item than its node's");
			check(p, c.getWeight() >= 0 && c.getWeight() <= RecipeNode.MAX_WEIGHT, "co-product weight out of range");
			check(p, c.getLot() != null && Refs.isMovement(c.getLot()), "co-product lot must be a craft movement ref");
			if (c.getLot() != null)
			{
				check(p, lots.add(c.getLot()), "craft lot " + c.getLot() + " used twice");
			}
			w += Math.max(0, Math.min(c.getWeight(), RecipeNode.MAX_WEIGHT));
		}
		check(p, w > 0, "co-products need a weight");
	}

	private static long sumOtherCost(RecipeNode n)
	{
		long sum = n.getOtherCost();
		for (RecipeNode c : n.getChildren())
		{
			sum = Math.addExact(sum, sumOtherCost(c));
		}
		return sum;
	}

	private static void leftoverQty(RecipeNode n, Map<String, Long> makeQty, List<String> p)
	{
		long rest = n.batch() - n.getQty();
		if (rest > 0)
		{
			check(p, n.getLeftover() != null, "node of item " + n.getItemId() + " makes " + rest + " extra units: leftover required");
			if (n.getLeftover() != null)
			{
				check(p, makeQty.getOrDefault(n.getLeftover(), 0L) == rest, "leftover " + n.getLeftover() + " must hold " + rest + " units");
			}
		}
		else
		{
			check(p, n.getLeftover() == null, "node without extra units has no leftover");
		}
		for (RecipeNode.CoProduct c : n.getCoProducts())
		{
			check(p, makeQty.getOrDefault(c.getLot(), 0L) == c.getQty(), "co-product lot " + c.getLot() + " must hold " + c.getQty() + " units");
		}
		for (RecipeNode c : n.getChildren())
		{
			leftoverQty(c, makeQty, p);
		}
	}

	// ------------------------------------------------------------------ choices

	private static void decision(DecisionRecord d, List<String> p, boolean needId)
	{
		if (needId)
		{
			id(p, "id", d.getId());
		}
		if (d.getType() == null)
		{
			p.add("type is required");
			return;
		}
		switch (d.getType())
		{
			case ANSWER:
			case DISMISS:
				check(p, d.getKey() != null, d.getType().wire() + " needs the suggestion key");
				break;
			case RULE:
				check(p, d.getRule() != null && d.getRule().getWhen() != null, "a rule needs a predicate");
				check(p, d.getApplyTo() != null, "a rule needs applyTo");
				if (d.getRule() != null)
				{
					rule(d.getRule(), p);
				}
				break;
			default:
				break;
		}
		boolean needsOp = d.getType() == DecisionType.ANSWER || d.getType() == DecisionType.EDIT;
		check(p, !needsOp || d.getOp() != null, "op is required");
		if (d.getOp() != null)
		{
			op(d, p);
		}
		check(p, d.getRevertedAt() == null || d.getRevertedAt() >= 0, "revertedAt must be >= 0");
	}

	private static void op(DecisionRecord d, List<String> p)
	{
		switch (d.getOp())
		{
			case SWAP_REVERSE:
			case SWAP_REGULAR:
			case MOVE:
			case RECIPE:
			case WRITEOFF:
			case TRANSFER:
			case PRODUCED:
				units(d, p);
				break;
			default:
				break;
		}
		switch (d.getOp())
		{
			case MOVE:
			case POOL_TRADE:
				check(p, d.getPool() != null, d.getOp().wire() + " needs a pool");
				break;
			case RECIPE:
				check(p, d.getTree() != null, "recipe needs a tree");
				break;
			case WRITEOFF:
				check(p, d.getWriteoffMode() != null, "writeoff needs writeoffMode (asked each time)");
				break;
			case TRANSFER:
				check(p, d.getToAccount() != null, "transfer needs toAccount");
				break;
			case PRODUCED:
				check(p, d.getProducedMode() != null, "produced needs producedMode");
				break;
			case REMATCH:
				check(p, d.getSince() != null, "rematch needs since");
				break;
			default:
				break;
		}
		if (d.getOp() == DecisionOp.POOL_TRADE || d.getOp() == DecisionOp.DELETE_TRADE || d.getOp() == DecisionOp.INCLUDE_TRADE)
		{
			id(p, "trade id", d.getTradeId());
		}
		for (String r : d.getRefs())
		{
			check(p, Refs.isValid(r), "bad ref " + r);
		}
	}

	private static void units(DecisionRecord d, List<String> p)
	{
		check(p, Refs.isValid(d.getRef()), d.getOp().wire() + " needs a valid ref");
		check(p, d.getFrom() != null && d.getTo() != null && d.getFrom() >= 0 && d.getFrom() < d.getTo(),
			d.getOp().wire() + " needs a unit range from < to");
	}

	private static void rule(Rule r, List<String> p)
	{
		check(p, r.getPolicy() != null || r.isDismiss(), "a rule applies a policy or dismisses");
		check(p, !r.isDismiss() || (r.getWhen() != null && r.getWhen().getDetector() != null), "a dismiss rule names its detector");
		if (r.getPolicy() != null)
		{
			policyArgs(r.getPolicy(), r.getPool(), r.getPools(), r.getProducedMode(), null, p);
			check(p, r.getPolicy() != PolicyType.MERCH_NEXT, "merch_next is one-shot, not a rule");
		}
	}

	private static void account(AccountRecord a, List<String> p)
	{
		id(p, "id", a.getId());
		long last = Long.MIN_VALUE;
		for (AccountRecord.NameSince n : a.getNames())
		{
			check(p, n.getName() != null && !n.getName().isEmpty(), "empty display name");
			check(p, n.getSince() >= last, "display names must be in the order seen");
			last = n.getSince();
		}
	}

	private static void group(GroupRecord g, List<String> p)
	{
		id(p, "id", g.getId());
		check(p, g.isDeleted() || !g.getMembers().isEmpty(), "a group has members");
		Set<String> seen = new HashSet<>();
		for (String m : g.getMembers())
		{
			id(p, "member", m);
			check(p, seen.add(m), "duplicate member " + m);
		}
	}

	private static void policy(PolicyRecord pol, List<String> p)
	{
		id(p, "id", pol.getId());
		if (pol.getType() == null)
		{
			p.add("type is required");
			return;
		}
		policyArgs(pol.getType(), pol.getPool(), pol.getPools(), pol.getProducedMode(), pol.getCount(), p);
		check(p, pol.getType() != PolicyType.MERCH_NEXT || pol.getItemId() != null, "merch_next is per item");
	}

	private static void policyArgs(PolicyType type, Pool pool, List<Pool> pools, ProducedMode mode, Long count,
		List<String> p)
	{
		switch (type)
		{
			case PRODUCED:
				check(p, mode != null, "produced needs producedMode");
				break;
			case POOL:
				check(p, pool != null, "pool needs a pool");
				break;
			case SELL:
				check(p, pools != null && !pools.isEmpty(), "sell needs pools");
				check(p, pools == null || new HashSet<>(pools).size() == pools.size(), "sell pools must be distinct");
				break;
			case MERCH_NEXT:
				check(p, count != null && count > 0, "merch_next needs count > 0");
				break;
			default:
				break;
		}
	}

	private static void suggestion(SuggestionRecord s, List<String> p)
	{
		check(p, s.getDetector() != null && !s.getDetector().isEmpty() && !s.getDetector().contains(":"),
			"detector is required and has no ':'");
		check(p, !s.getAnchors().isEmpty(), "a suggestion has anchors");
		for (String a : s.getAnchors())
		{
			id(p, "anchor", a);
		}
		if (s.getDetector() != null)
		{
			check(p, SuggestionRecord.key(s.getDetector(), s.getItemId(), s.getAnchors()).equals(s.getKey()),
				"key must be detector:item:sorted anchors");
		}
		check(p, s.getConfidence() != null, "confidence is required");
		check(p, s.getOrigin() == Origin.MIGRATION || s.getOrigin() == Origin.LIVE, "origin is migration or live");
		if (s.getGuess() != null)
		{
			decision(s.getGuess(), p, false);
		}
	}

	// ------------------------------------------------------------------ helpers

	private static void id(List<String> p, String what, String id)
	{
		check(p, Refs.isValidId(id), what + " must match " + Refs.ID.pattern() + ": " + id);
	}

	private static void check(List<String> p, boolean ok, String problem)
	{
		if (!ok)
		{
			p.add(problem);
		}
	}
}
