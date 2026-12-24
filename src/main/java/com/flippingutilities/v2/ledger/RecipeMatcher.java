package com.flippingutilities.v2.ledger;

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
import java.util.List;
import java.util.Map;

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

	RecipeMatcher(LedgerState state, LotIndex lots, Sources sources, Policies policies, Transactions txs,
		Matcher matcher)
	{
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

	void recipe(DecisionRecord d, Src sale, long a, long b)
	{
		RecipeBuild rb = new RecipeBuild(d, sale);
		// explicit lots: every unit reserved for the decision, by ref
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
				if (g.owner == null && d.getId().equals(g.reservedBy))
				{
					legs.add(new Tx.L(g.src, g.from, g.to));
				}
			}
			for (Tx.L l : legs)
			{
				for (Seg g : l.src.cut(l.from, l.to))
				{
					g.reservedBy = null;
				}
			}
			rb.refLegs.put(i, legs);
		}
		long[] used = new long[1];
		RecipeNode tree = d.getTree();
		if (a != d.getFrom() || b != d.getTo())
		{
			// a later decision covers part of the sale: the recipe makes only [a, b), so every quantity of the tree is
			// its conserving share of that range (review M15)
			tree = scaleTree(tree, a - d.getFrom(), b - d.getFrom(), d.getTo() - d.getFrom());
		}
		RecipeNode root = tree.toBuilder().qty(b - a).build();
		NodeCost rc = node(rb, root, used);
		if (rc.node == null || rb.legs.isEmpty())
		{
			// nothing to make it from (no ingredient lot before the sale): never a record without inputs
			for (List<Tx.L> legs : rb.refLegs.values())
			{
				for (Tx.L l : legs)
				{
					for (Seg g : l.src.cut(l.from, l.to))
					{
						lots.index(g);
					}
				}
			}
			if (d.getId().equals(state.strictRecipe))
			{
				// the decision being made now: refused (decision-time validation)
				throw new LedgerException("recipe " + d.getId() + ": no ingredient lots before the sale");
			}
			// a recipe that can no longer be funded (its ingredients went to an earlier sale meanwhile): degraded, the
			// units stay a missing buy (Unresolved) and the decision applies again once a lot is there (review B3)
			return;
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
				for (Seg g : l.src.cut(l.from, l.to))
				{
					g.reservedBy = null;
				}
			}
			if (got < n.getQty())
			{
				rb.unknown = true;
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
		if (n.getLeftover() != null && a > 0)
		{
			x.leftover(n.getLeftover() + ".u" + a);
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
	 */
	Map<Integer, long[]> explicitLotCaps(DecisionRecord d)
	{
		if (d.getTree() == null)
		{
			return Collections.emptyMap();
		}
		Map<Integer, long[]> out = new HashMap<>();
		explicitLotCaps(d, d.getTree(), out);
		return out;
	}

	void explicitLotCaps(DecisionRecord d, RecipeNode n, Map<Integer, long[]> out)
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
