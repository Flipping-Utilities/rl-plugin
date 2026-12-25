package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.MovementKind;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.RecipeNode;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.Shares;
import com.flippingutilities.v2.model.TxKind;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Recipe decisions: a sale (or part of one) matched to a tree of crafts. Each node takes its inputs from the lots it
 * names (reserved for the decision) or by causal FIFO, scales its children and co-products to the units it uses, and
 * makes the craft lots of its product; the root's cost funds the sale. Also the explicit-lot caps a recalculation
 * reserves for a recipe before replaying.
 */
final class RecipeMatcher
{
	// All fields belong to the ledger thread, like the ledger (not thread-safe).
	private final LedgerState state;
	private final LotIndex lots;
	private final Sources sources;
	private final Policies policies;
	private final Transactions txs;
	private final Matcher matcher;
	private final DecisionIndex decisionIndex;

	RecipeMatcher(LedgerState state, LotIndex lots, Sources sources, DecisionIndex decisionIndex, Policies policies,
		Transactions txs, Matcher matcher)
	{
		this.decisionIndex = decisionIndex;
		this.state = state;
		this.lots = lots;
		this.sources = sources;
		this.policies = policies;
		this.txs = txs;
		this.matcher = matcher;
	}

	private final class RecipeBuild
	{
		final DecisionRecord d;
		final Src sale;
		final List<Tx.L> legs = new ArrayList<>();
		/** Tree with node leg indices pointing into {@link #legs}. */
		RecipeNode tree;
		boolean unknown;
		long otherCost;
		long retained;
		final List<Src> crafts = new ArrayList<>();
		final List<Tx.L> makes = new ArrayList<>();
		/** Reserved legs per decision ref index. */
		final Map<Integer, List<Tx.L>> refLegs = new HashMap<>();

		RecipeBuild(DecisionRecord d, Src sale)
		{
			this.d = d;
			this.sale = sale;
		}
	}

	private static final class NodeCost
	{
		RecipeNode node;
		Long batch;
		long inputsAt = Long.MIN_VALUE;
	}

	/**
	 * Applies a recipe decision to units {@code [a, b)} of a sale: the one it names, or a later part of the same order
	 * ({@link DecisionIndex#followed}).
	 */
	void recipe(DecisionRecord d, Src sale, long a, long b)
	{
		RecipeBatch batch = RecipeBatch.of(d);
		boolean made = batch != null ? batches(d, batch, sale, a, b) : tree(d, sale, a, b);
		if (made)
		{
			state.recipeMade(sale);
		}
		if (!made && state.strictRecipes.contains(d.getId()) && sale.ref.equals(d.getRef()) && !sameAnswerMade(d, sale))
		{
			// the decision being made now: refused (decision-time validation)
			throw new LedgerException("None of its ingredients were left before this sale"); // (shown to the player)
		}
	}

	/**
	 * Whether an earlier part of the order was made by the same answer (one decision for each part): this part found nothing
	 * left to make it from, which leaves its units without a purchase and doesn't refuse the answer.
	 */
	private boolean sameAnswerMade(DecisionRecord d, Src sale)
	{
		for (Tx t : sale.book.txs)
		{
			if (t.kind == TxKind.RECIPE && !t.out.isEmpty() && t.out.get(0).src.id.equals(sale.id) && t.provenance != null
				&& t.provenance.startsWith("decision:"))
			{
				DecisionRecord x = state.decisions.get(t.provenance.substring(9));
				if (x != null && !x.getId().equals(d.getId()) && x.getMadeAt() == d.getMadeAt())
				{
					return true;
				}
			}
		}
		return false;
	}

	/**
	 * Units {@code [a, b)} of a sale made in whole batches. An order that sells for hours is recorded in parts, and must end as if
	 * it was recorded in one go. So a part first uses what the last batch of the parts before it left over, the units left over by
	 * its own last batch carry the cost of that batch only (an average over all the batches of a part would depend on how the
	 * sale was cut), and batches with every ingredient at hand have a known cost whatever comes after them. The two results this
	 * can take are one when that says the same.
	 */
	private boolean batches(DecisionRecord d, RecipeBatch t, Src sale, long a, long b)
	{
		boolean made = false;
		List<Tx.L> left = leftovers(sale, b - a);
		long k = qty(left);
		if (k > 0 && k < b - a && (!t.coProducts.isEmpty() || sumValues(left, 0L) == null))
		{
			// on their own: the other items a batch makes have no part in their cost, and an unknown one stays theirs
			made = batches(d, t, sale, a, a + k, left, 0);
			a += k;
			left = Collections.emptyList();
			k = 0;
		}
		long n = t.batches(b - a - k);
		long extra = n * t.makes - (b - a - k);
		long full = funded(t, sale, n);
		if (full >= n && extra > 0 && !evenly(t, sale, left, b - a, n))
		{
			full = n - 1;
		}
		long first = Math.min(b - a, k + full * t.makes);
		if (first > 0)
		{
			made |= batches(d, t, sale, a, a + first, left, full);
		}
		if (a + first < b)
		{
			made |= batches(d, t, sale, a + first, b, Collections.emptyList(), t.batches(b - a - first));
		}
		return made;
	}

	/** One result: units {@code [a, b)} from {@code left} units left over before and {@code n} batches. */
	private boolean batches(DecisionRecord d, RecipeBatch t, Src sale, long a, long b, List<Tx.L> left, long n)
	{
		long made = qty(left) + n * t.makes;
		RecipeNode.RecipeNodeBuilder root = RecipeNode.builder().itemId(sale.item).qty(b - a);
		if (made > b - a)
		{
			root.produced(made).leftover(lotOf(d, sale, a, leftoverOf(d)));
		}
		if (!left.isEmpty())
		{
			root.leg(0);
		}
		if (n > 0)
		{
			root.otherCost(Math.multiplyExact(n, t.otherCost));
			for (RecipeNode c : t.components)
			{
				root.child(c.toBuilder().qty(Math.multiplyExact(n, c.getQty())).build());
			}
			for (RecipeNode.CoProduct co : t.coProducts)
			{
				root.weight(t.weight).coProduct(new RecipeNode.CoProduct(co.getItemId(), Math.multiplyExact(n, co.getQty()),
					lotOf(d, sale, a, co.getLot()), co.getWeight()));
			}
		}
		RecipeBuild rb = new RecipeBuild(d, sale);
		rb.refLegs.put(0, left);
		return make(rb, root.build(), a, b);
	}

	private static String leftoverOf(DecisionRecord d)
	{
		return d.getTree().getLeftover() != null ? d.getTree().getLeftover() : "m:" + d.getId() + ".lo";
	}

	/** The ref of a lot made for units from {@code a} on of a part: its decision's own, or one for this result. */
	private static String lotOf(DecisionRecord d, Src sale, long a, String lot)
	{
		boolean own = sale.ref.equals(d.getRef());
		long unit = own ? a - d.getFrom() : a;
		return lot + (own ? "" : ".f" + sale.key.seq) + (unit > 0 ? ".u" + unit : "");
	}

	/** Up to {@code need} free units that recipes of the same order left over. */
	private List<Tx.L> leftovers(Src sale, long need)
	{
		List<Tx.L> out = new ArrayList<>(1);
		List<String> names = new ArrayList<>(1);
		for (DecisionRecord x : sale.fill ? decisionIndex.sales(sale.id) : Collections.<DecisionRecord>emptyList())
		{
			if (x.getOp() == DecisionOp.RECIPE && x.getTree() != null)
			{
				names.add(leftoverOf(x));
			}
		}
		if (names.isEmpty())
		{
			return out;
		}
		for (Seg g : sale.book.open.get(Pool.FLIP))
		{
			if (need <= 0 || !g.availableFor(sale.key))
			{
				break;
			}
			String ref = g.src.ref;
			if (g.free() && g.src.account.equals(sale.account) && names.stream().anyMatch(x -> ref.equals(x) || ref.startsWith(x + ".")))
			{
				long take = Math.min(need, g.qty());
				out.add(new Tx.L(g.src, g.from, g.from + take));
				need -= take;
			}
		}
		return out;
	}

	/** How many of {@code n} batches have every ingredient in stock at the sale. */
	private long funded(RecipeBatch t, Src sale, long n)
	{
		long out = n;
		for (RecipeNode c : t.components)
		{
			out = Math.min(out, qty(ingredient(sale, c, n)) / c.getQty());
		}
		return out;
	}

	private List<Tx.L> ingredient(Src sale, RecipeNode c, long n)
	{
		return matcher.fifo(sources.book(sale.book.scope, c.getItemId()), Pool.FLIP, Math.multiplyExact(n, c.getQty()), sale.key, null);
	}

	/** Whether one result for all {@code units} leaves over the same cost as one that ends with the last batch only. */
	private boolean evenly(RecipeBatch t, Src sale, List<Tx.L> left, long units, long n)
	{
		if (n == 1 && left.isEmpty())
		{
			return true;
		}
		Long all = cost(t, sale, n);
		Long before = cost(t, sale, n - 1);
		if (all == null || before == null || !t.coProducts.isEmpty())
		{
			return false;
		}
		long last = all - before;
		long extra = qty(left) + n * t.makes - units;
		long total = Math.addExact(sumValues(left, 0L), all);
		return total - Shares.share(total, 0, units, units + extra) == last - Shares.share(last, 0, t.makes - extra, t.makes);
	}

	/** What the first {@code n} batches cost, or null when unknown. */
	private Long cost(RecipeBatch t, Src sale, long n)
	{
		Long out = Math.multiplyExact(n, t.otherCost);
		for (RecipeNode c : t.components)
		{
			out = sumValues(ingredient(sale, c, n), out);
		}
		return out;
	}

	private static long qty(List<Tx.L> legs)
	{
		long n = 0;
		for (Tx.L l : legs)
		{
			n += l.qty();
		}
		return n;
	}

	/** A recipe with its own tree: lots the player picked, or recipes within it. */
	private boolean tree(DecisionRecord d, Src sale, long a, long b)
	{
		RecipeBuild rb = new RecipeBuild(d, sale);
		// a later decision covers part of the sale: the recipe makes only [a, b), so every quantity of the tree is
		// its conserving share of that range (review M15)
		RecipeNode tree = partOf(d, a, b);
		// its own share of the purchases too: the rest is for the units it makes on the other side of that part
		Map<Integer, long[]> caps = tree == d.getTree() ? Collections.emptyMap() : explicitLotCaps(d, tree);
		// explicit lots: the units reserved for the decision, by ref
		List<Seg> res = state.reservations.getOrDefault(d.getId(), Collections.emptyList());
		for (int i = 0; i < d.getRefs().size(); i++)
		{
			String ref = d.getRefs().get(i);
			List<Tx.L> legs = new ArrayList<>();
			Src held = null;
			for (Seg g : res)
			{
				if (g.src.ref.equals(ref))
				{
					held = g.src;
					break;
				}
			}
			// the reserved units as the source holds them now (a reserved segment may have been cut since)
			for (Seg g : held == null ? Collections.<Seg>emptyList() : held.segs)
			{
				long n = g.owner == null && d.getId().equals(g.reservedBy) ? Math.min(g.qty(), caps.containsKey(i) ? caps.get(i)[0] : g.qty()) : 0;
				if (n > 0)
				{
					legs.add(new Tx.L(g.src, g.from, g.from + n));
					if (caps.containsKey(i))
					{
						caps.get(i)[0] -= n;
					}
				}
			}
			for (Tx.L l : legs)
			{
				state.touch(l.src);
				for (Seg g : l.src.cut(l.from, l.to))
				{
					g.reservedBy = null;
				}
			}
			rb.refLegs.put(i, legs);
		}
		return make(rb, tree.toBuilder().qty(b - a).build(), a, b);
	}

	private static RecipeNode partOf(DecisionRecord d, long a, long b)
	{
		return a == d.getFrom() && b == d.getTo() ? d.getTree()
			: scaleTree(d.getTree(), a - d.getFrom(), b - d.getFrom(), d.getTo() - d.getFrom());
	}

	/** Makes the result for units {@code [a, b)} of the sale; false when there is nothing to make it from. */
	private boolean make(RecipeBuild rb, RecipeNode root, long a, long b)
	{
		DecisionRecord d = rb.d;
		Src sale = rb.sale;
		long[] used = new long[1];
		NodeCost rc = node(rb, root, used);
		if (rc.node == null || rb.legs.isEmpty())
		{
			// nothing to make it from (no ingredient lot before the sale): never a record without inputs
			for (List<Tx.L> legs : rb.refLegs.values())
			{
				for (Tx.L l : legs)
				{
					state.touch(l.src);
					for (Seg g : l.src.cut(l.from, l.to))
					{
						lots.index(g);
					}
				}
			}
			// a recipe that can no longer be funded (its ingredients went to an earlier sale meanwhile): degraded, the
			// units stay a missing buy (Unresolved) and the decision applies again once a lot is there (review B3)
			return false;
		}
		rb.tree = rc.node;
		long rootRest = root.batch() - root.getQty();
		if (rootRest > 0 && root.getLeftover() != null)
		{
			// the root batch made more than was sold: the extra product units are a craft lot (same rule as any node)
			Long leftoverCost = rc.batch == null ? null : rc.batch - Shares.share(rc.batch, 0, root.getQty(), root.batch());
			MovementRecord m = MovementRecord.builder().id(Refs.id(root.getLeftover())).account(sale.account)
				.itemId(root.getItemId()).qty(rootRest).value(leftoverCost).type(MovementKind.CRAFT)
				.at(rc.inputsAt == Long.MIN_VALUE ? sale.orderTime : rc.inputsAt).origin(Origin.ENGINE).build();
			Src craft = sources.movementSrc(m, state.now);
			rb.crafts.add(craft);
			rb.makes.add(new Tx.L(craft, 0, rootRest));
			if (leftoverCost != null)
			{
				rb.retained += leftoverCost;
			}
		}
		Long cost = null;
		boolean known = !rb.unknown;
		long c = 0;
		for (Tx.L l : rb.legs)
		{
			Long v = l.src.value(l.from, l.to);
			if (v == null)
			{
				known = false;
			}
			else
			{
				c = Math.addExact(c, v);
			}
		}
		if (known)
		{
			cost = c;
		}
		Tx t = txs.newTx(TxKind.RECIPE, sale.account, sale.book, sale.key);
		t.in.addAll(rb.legs);
		t.out.add(new Tx.L(sale, a, b));
		t.mk.addAll(rb.makes);
		t.method = Method.USER;
		t.provenance = "decision:" + d.getId();
		t.tree = rb.tree;
		t.otherCost = rb.otherCost;
		t.retained = known ? rb.retained : 0;
		long last = sale.orderTime;
		for (Tx.L l : rb.legs)
		{
			last = Math.max(last, l.src.orderTime);
		}
		t.closedAt = last;
		t.costOverride = cost;
		t.costOverrideSet = true;
		t.produces.addAll(rb.crafts);
		txs.finish(t);
		for (Src craft : rb.crafts)
		{
			craft.producer = t;
			registerCraft(craft);
		}
		return true;
	}

	private NodeCost node(RecipeBuild rb, RecipeNode n, long[] unused)
	{
		NodeCost nc = new NodeCost();
		RecipeNode.RecipeNodeBuilder out = n.toBuilder().clearLegs().clearChildren();
		Long batch = n.getOtherCost();
		rb.otherCost += n.getOtherCost();
		if (n.getLegs().isEmpty() && n.getChildren().isEmpty() && n.getOtherCost() == 0)
		{
			// FIFO node: q units of its own item, causal to the sale
			Book b = sources.book(rb.sale.book.scope, n.getItemId());
			OKey at = rb.sale.key;
			// the recipe uses the ingredient at the sale: a late ingredient fact before it must recalculate (review B3)
			if (state.undo != null)
			{
				state.undo.save(b);
			}
			b.consumedTo = OKey.max(b.consumedTo, at);
			b.lastOutflow = OKey.max(b.lastOutflow, at);
			List<Tx.L> legs = matcher.fifo(b, Pool.FLIP, n.getQty(), at, null);
			long got = 0;
			for (Tx.L l : legs)
			{
				got += l.qty();
				out.leg(rb.legs.size());
				rb.legs.add(l);
				// own them now so a sibling FIFO node of the same item takes the next units
				for (Seg g : lots.cut(l.src, l.from, l.to))
				{
					g.reservedBy = "recipe:" + rb.d.getId();
				}
			}
			for (Tx.L l : legs)
			{
				state.touch(l.src);
				for (Seg g : l.src.cut(l.from, l.to))
				{
					g.reservedBy = null;
				}
			}
			if (got < n.getQty())
			{
				rb.unknown = true;
				state.wanting.computeIfAbsent(rb.sale, k -> new HashSet<>()).add(b);
			}
			batch = sumValues(legs, batch);
			for (Tx.L l : legs)
			{
				nc.inputsAt = Math.max(nc.inputsAt, l.src.orderTime);
			}
			// an ingredient with no lot at all leaves the tree (its units are a missing buy: the cost is unknown)
			nc.node = legs.isEmpty() ? null : out.build();
			nc.batch = got < n.getQty() ? null : batch;
			return nc;
		}
		for (int i : n.getLegs())
		{
			for (Tx.L l : rb.refLegs.getOrDefault(i, Collections.emptyList()))
			{
				out.leg(rb.legs.size());
				rb.legs.add(l);
				batch = sumValues(Collections.singletonList(l), batch);
				nc.inputsAt = Math.max(nc.inputsAt, l.src.orderTime);
			}
			if (rb.refLegs.getOrDefault(i, Collections.emptyList()).isEmpty() && !explicitLots(rb.d, n))
			{
				rb.unknown = true;
				batch = null;
			}
		}
		if (explicitLots(rb.d, n))
		{
			// lots of its own item: exactly its batch; units its refs no longer hold (used by a frozen result, or by
			// an earlier recipe) come from FIFO lots of the item, causal to the sale, like a FIFO node
			long got = 0;
			for (int i : n.getLegs())
			{
				for (Tx.L l : rb.refLegs.getOrDefault(i, Collections.emptyList()))
				{
					got += l.qty();
				}
			}
			if (got < n.batch())
			{
				state.stats.explicitShort += n.batch() - got;
				NodeCost rest = node(rb, RecipeNode.builder().itemId(n.getItemId()).qty(n.batch() - got).build(), unused);
				if (rest.node != null)
				{
					for (int li : rest.node.getLegs())
					{
						out.leg(li);
					}
				}
				nc.inputsAt = Math.max(nc.inputsAt, rest.inputsAt);
				batch = rest.batch == null || batch == null ? null : Math.addExact(batch, rest.batch);
				if (rest.batch == null)
				{
					rb.unknown = true;
				}
			}
		}
		for (RecipeNode child : n.getChildren())
		{
			NodeCost cc = node(rb, child, unused);
			if (cc.node != null)
			{
				out.child(cc.node);
			}
			nc.inputsAt = Math.max(nc.inputsAt, cc.inputsAt);
			if (cc.batch == null || batch == null)
			{
				batch = null;
			}
			else
			{
				batch = Math.addExact(batch, Shares.share(cc.batch, 0, child.getQty(), child.batch()));
			}
			long rest = child.batch() - child.getQty();
			if (rest > 0 && child.getLeftover() != null && cc.node != null)
			{
				Long leftoverCost = cc.batch == null ? null : cc.batch - Shares.share(cc.batch, 0, child.getQty(), child.batch());
				String id = Refs.id(child.getLeftover());
				MovementRecord m = MovementRecord.builder().id(id).account(rb.sale.account).itemId(child.getItemId())
					.qty(rest).value(leftoverCost).type(MovementKind.CRAFT).at(cc.inputsAt == Long.MIN_VALUE ? rb.sale.orderTime : cc.inputsAt)
					.origin(Origin.ENGINE).build();
				Src craft = sources.movementSrc(m, state.now);
				rb.crafts.add(craft);
				rb.makes.add(new Tx.L(craft, 0, rest));
				if (leftoverCost != null)
				{
					rb.retained += leftoverCost;
				}
			}
		}
		RecipeNode built = out.build();
		if (built.getLegs().isEmpty() && built.getChildren().isEmpty() && built.getOtherCost() == 0)
		{
			// none of its ingredients has a lot: it leaves the tree like an ingredient without one, and makes nothing to sell
			rb.unknown = true;
			return nc;
		}
		batch = coProducts(rb, n, batch, nc.inputsAt);
		nc.node = built;
		nc.batch = batch;
		return nc;
	}

	/**
	 * The other items a node's batch made (review M22): each becomes a craft lot of its own item at its weight's share of
	 * the batch cost (null when the cost is unknown); returns what is left for the node's own units.
	 */
	private Long coProducts(RecipeBuild rb, RecipeNode n, Long batch, long inputsAt)
	{
		if (n.getCoProducts().isEmpty())
		{
			return batch;
		}
		long total = n.getWeight();
		for (RecipeNode.CoProduct co : n.getCoProducts())
		{
			total += co.getWeight();
		}
		long w = n.getWeight();
		long coCost = 0;
		for (RecipeNode.CoProduct co : n.getCoProducts())
		{
			Long v = batch == null || total <= 0 ? null : Shares.share(batch, w, w + co.getWeight(), total);
			w += co.getWeight();
			MovementRecord m = MovementRecord.builder().id(Refs.id(co.getLot())).account(rb.sale.account).itemId(co.getItemId())
				.qty(co.getQty()).value(v).type(MovementKind.CRAFT).at(inputsAt == Long.MIN_VALUE ? rb.sale.orderTime : inputsAt)
				.origin(Origin.ENGINE).build();
			Src craft = sources.movementSrc(m, state.now);
			rb.crafts.add(craft);
			rb.makes.add(new Tx.L(craft, 0, co.getQty()));
			if (v != null)
			{
				rb.retained += v;
				coCost += v;
			}
		}
		return batch == null ? null : batch - coCost;
	}

	private static Long sumValues(List<Tx.L> legs, Long base)
	{
		if (base == null)
		{
			return null;
		}
		long sum = base;
		for (Tx.L l : legs)
		{
			Long v = l.src.value(l.from, l.to);
			if (v == null)
			{
				return null;
			}
			sum = Math.addExact(sum, v);
		}
		return sum;
	}

	/**
	 * The part of a recipe tree for units {@code [a, b)} of the {@code q} units it was made for: quantities, batches and
	 * other costs are conserving shares (the parts of a split add up to the whole). Leftover craft lots of a part that
	 * doesn't start at unit 0 get their own ref (two parts never share a lot). Nodes scaled to nothing are left out.
	 */
	static RecipeNode scaleTree(RecipeNode n, long a, long b, long q)
	{
		RecipeNode.RecipeNodeBuilder x = n.toBuilder().clearChildren();
		long qty = Shares.share(n.getQty(), a, b, q);
		long produced = n.getProduced() > 0 ? Shares.share(n.getProduced(), a, b, q) : 0;
		x.qty(qty).produced(produced > qty ? produced : 0).otherCost(Shares.share(n.getOtherCost(), a, b, q));
		if (n.getLeftover() != null && (a > 0 || produced <= qty))
		{
			x.leftover(produced <= qty ? null : n.getLeftover() + ".u" + a); // a part that leaves nothing over has no lot
		}
		x.clearCoProducts();
		for (RecipeNode.CoProduct co : n.getCoProducts())
		{
			long cq = Shares.share(co.getQty(), a, b, q);
			if (cq > 0)
			{
				x.coProduct(new RecipeNode.CoProduct(co.getItemId(), cq, a > 0 ? co.getLot() + ".u" + a : co.getLot(), co.getWeight()));
			}
		}
		if (x.build().getCoProducts().isEmpty())
		{
			x.weight(0);
		}
		for (RecipeNode c : n.getChildren())
		{
			RecipeNode sc = scaleTree(c, a, b, q);
			if (sc.getQty() > 0)
			{
				x.child(sc);
			}
		}
		RecipeNode out = x.build();
		boolean wasFifo = n.getLegs().isEmpty() && n.getChildren().isEmpty() && n.getOtherCost() == 0;
		if (!wasFifo && out.getLegs().isEmpty() && out.getChildren().isEmpty() && out.getOtherCost() == 0)
		{
			// everything below it scaled to nothing: never turn an intermediate into a FIFO node of its own item
			return out.toBuilder().qty(0).build();
		}
		return out;
	}

	void registerCraft(Src craft)
	{
		state.srcs.put(craft.ref, craft);
		Book b = sources.book(state.scopeOf(craft.account), craft.item);
		craft.book = b;
		b.srcs.add(craft);
		if (state.undo != null)
		{
			state.undo.added(craft);
		}
		state.newLot(craft);
		craft.basePool = policies.resolvePool(craft);
		Seg seg = new Seg(craft, 0, craft.qty, craft.inflow ? craft.basePool : null, craft.orderTime);
		craft.segs.add(seg);
		lots.index(seg);
		if (craft.inflow)
		{
			state.lateLots.add(craft);
		}
	}

	/**
	 * Recipe nodes whose lots are all of the node's own item (a v1 recipe flip's exact buys, or lots the user picked):
	 * ref index → the units still to take for that node, shared by its refs in order. Such a node uses
	 * {@link RecipeNode#batch()} units, so its refs reserve only those instead of every free unit (a buy shared by
	 * several recipes, or partly sold as a flip). Other refs (ingredient lots of a component batch) keep reserving the
	 * whole free part of the ref.
	 *
	 * @param units the units of the sale it makes: a later choice can have the others
	 */
	Map<Integer, long[]> explicitLotCaps(DecisionRecord d, List<long[]> units)
	{
		if (d.getTree() == null)
		{
			return Collections.emptyMap();
		}
		Map<Integer, long[]> out = explicitLotCaps(d, d.getTree());
		if (units.size() == 1 && units.get(0)[0] == d.getFrom() && units.get(0)[1] == d.getTo())
		{
			return out;
		}
		out.values().forEach(cap -> cap[0] = 0);
		for (long[] u : units)
		{
			Set<long[]> of = Collections.newSetFromMap(new IdentityHashMap<>()); // (the refs of a node share one)
			explicitLotCaps(d, partOf(d, u[0], u[1])).forEach((i, cap) ->
			{
				if (of.add(cap))
				{
					out.get(i)[0] += cap[0];
				}
			});
		}
		return out;
	}

	private Map<Integer, long[]> explicitLotCaps(DecisionRecord d, RecipeNode tree)
	{
		Map<Integer, long[]> out = new HashMap<>();
		explicitLotCaps(d, tree, out);
		return out;
	}

	private void explicitLotCaps(DecisionRecord d, RecipeNode n, Map<Integer, long[]> out)
	{
		if (explicitLots(d, n))
		{
			long[] cap = {n.batch()};
			for (int i : n.getLegs())
			{
				out.putIfAbsent(i, cap);
			}
		}
		for (RecipeNode c : n.getChildren())
		{
			explicitLotCaps(d, c, out);
		}
	}

	/** A leaf whose legs are all lots of its own item: it takes exactly its batch from them. */
	private boolean explicitLots(DecisionRecord d, RecipeNode n)
	{
		if (n.getLegs().isEmpty() || !n.getChildren().isEmpty() || !n.getCoProducts().isEmpty())
		{
			return false;
		}
		for (int i : n.getLegs())
		{
			Src s = i >= 0 && i < d.getRefs().size() ? sources.src(d.getRefs().get(i)) : null;
			if (s == null || s.item != n.getItemId())
			{
				return false;
			}
		}
		return true;
	}
}
