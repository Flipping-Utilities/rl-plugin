package com.flippingutilities.v2.model;

import java.util.List;
import lombok.Builder;
import lombok.Singular;
import lombok.Value;

/**
 * The realized event ({@code k = "x"}): inputs (units of inflows, at their cost) turned into outputs (units of
 * outflows) and, for recipes, crafted lots. Create-only and locked: a change is a {@link VoidRecord} plus a new
 * transaction with {@code supersedes}. Recognized at {@code closedAt}.
 * <p>
 * Money is exact long gp. Totals are stored so reports never need the sources; each one equals the sum of its
 * legs' conserving shares (checked by the engine and the site validator):
 * <pre>
 * profit = proceeds - tax - cost - otherCost + retained
 * </pre>
 * with these exceptions: writeoff {@code close} has profit 0; produced {@code none} has cost = proceeds - tax.
 * A null cost/proceeds/profit is unknown, never zero; profit is null iff cost or proceeds is null.
 * Units of an outflow that no active transaction covers are a "missing buy": they are derived, never stored.
 */
@Value
@Builder(toBuilder = true)
public class TransactionRecord implements LedgerRecord
{
	/** How the id of a 1.x result starts that the engine made again ({@link #isMadeAgain}). */
	public static final String MADE_AGAIN = "back-";

	String id;
	/** Attribution account: the account that sold / owns the outflow. Null inside its own journal. */
	String account;
	/** Account group whose members' lots funded it (legs may be on any member); null = single account. */
	String group;
	TxKind type;
	/** CLOSED is omitted on the wire. */
	@Builder.Default
	TxState state = TxState.CLOSED;
	Method method;
	/** Pool the inputs came from (one pool per transaction: a sale spanning pools is split). FLIP is omitted. */
	@Builder.Default
	Pool pool = Pool.FLIP;
	@Singular("input")
	List<Leg> inputs;
	@Singular("output")
	List<Leg> outputs;
	/** Craft movements (inflows) this transaction produces: recipe products kept and leftovers. */
	@Singular("make")
	List<Leg> makes;
	/** Sum of input costs (+ produced/market rules); null if unknown. */
	Long cost;
	/** Sum of output values before tax; null if unknown (e.g. a player trade of unknown value). */
	Long proceeds;
	long tax;
	/** Extra costs (recipe fees, repair coins...). Signed: coins received by a recipe are negative. */
	long otherCost;
	/** Cost carried into the crafted lots of {@code makes}. */
	long retained;
	Long profit;
	/** Order time of the earliest input (reverse: of the sale); null when no inputs. */
	Long openedAt;
	/** Recognition time: the last leg's order time (flip: the sale; reverse: the re-buy). */
	long closedAt;
	/** writeoff only. */
	WriteoffMode writeoffMode;
	/** writeoff only: "gone", "consumed", "dropped", "death"... */
	String reason;
	/** produced only. */
	ProducedMode producedMode;
	/** produced/market only: market unit value used, locked with the transaction. */
	Long unitValue;
	/** recipe only: the tree (null = flat recipe: every input feeds the outputs directly). */
	RecipeNode tree;
	/**
	 * What made it: "fifo@1" (engine rule and version), "decision:&lt;id&gt;", "policy:&lt;id&gt;", "legacy@1", "fresh@1",
	 * "migration@1", "site".
	 */
	String provenance;
	/** Id of the transaction this one replaces (voided in the same batch). */
	String supersedes;
	String note;
	/** Wall-clock creation time. */
	Long createdAt;
	String extra;

	@Override
	public String kind()
	{
		return Kinds.TRANSACTION;
	}

	public boolean isOpen()
	{
		return state == TxState.AWAITING_REBUY;
	}

	public long inputQty()
	{
		return inputs.stream().mapToLong(Leg::qty).sum();
	}

	public long outputQty()
	{
		return outputs.stream().mapToLong(Leg::qty).sum();
	}

	/** A 1.x result whose deleted trade is back: 1.x's figures, but it is written and sent like a result of the engine. */
	public boolean isMadeAgain()
	{
		return method == Method.LEGACY && id != null && id.startsWith(MADE_AGAIN);
	}
}
