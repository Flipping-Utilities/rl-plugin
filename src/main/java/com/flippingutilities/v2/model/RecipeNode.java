package com.flippingutilities.v2.model;

import java.util.List;
import lombok.Builder;
import lombok.Singular;
import lombok.Value;

/**
 * One node of a recipe tree, stored on the recipe transaction ({@code tree}). The root is the recipe's product.
 * A node's inputs are lots (indices into the transaction's {@code in} legs), nested recipes ({@code children}), or
 * both. Its batch cost is the sum of its legs' and children's costs plus {@code otherCost}; the parent uses
 * {@code qty} of the {@code produced} units, at the conserving share {@code floor(C*qty/produced)}, and the rest of
 * the batch becomes a craft lot ({@code leftover}, a craft movement listed in the transaction's {@code mk}) at the
 * remaining cost.
 * <p>
 * Guards (checked by {@link RecordValidator}): depth at most {@link #MAX_DEPTH}, at most {@link #MAX_NODES} nodes, no
 * node of the same item as one of its ancestors (cycle), every input leg used by exactly one node.
 */
@Value
@Builder(toBuilder = true)
public class RecipeNode
{
	public static final int MAX_DEPTH = 16;
	public static final int MAX_NODES = 500;
	public static final int MAX_CO_PRODUCTS = 32;
	/** Largest weight of a node or co-product (weights add up without overflow). */
	public static final long MAX_WEIGHT = 1_000_000_000_000_000L;

	int itemId;
	/** Units the parent uses (root: units of the product the recipe outputs). */
	long qty;
	/** Units the batch makes; 0 means qty (no leftover). */
	long produced;
	long otherCost;
	/** Indices into the transaction's input legs that this node consumes directly. */
	@Singular("leg")
	List<Integer> legs;
	@Singular("child")
	List<RecipeNode> children;
	/** Ref of the craft movement holding the leftover units (produced - qty), null when none. */
	String leftover;
	/**
	 * Other items one batch makes (a set broken into its pieces, a dismantle's other parts): each is a craft lot of its
	 * own item (review M22). The batch cost is split by weight between this node's own units ({@link #weight}) and
	 * these; this node's share then goes to its {@code qty} and leftover as usual.
	 */
	@Singular("coProduct")
	List<CoProduct> coProducts;
	/** Weight of this node's own units in the batch cost against its co-products (used only with co-products). */
	long weight;

	/** Another item a batch makes, kept as a craft lot of its own item. */
	@Value
	public static class CoProduct
	{
		int itemId;
		/** Units the batch makes. */
		long qty;
		/** Ref of the craft movement holding them (listed in the transaction's {@code mk}). */
		String lot;
		/** Weight in the batch cost. */
		long weight;
	}

	/** Units the batch makes. */
	public long batch()
	{
		return produced > 0 ? produced : qty;
	}
}
