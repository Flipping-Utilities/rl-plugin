package com.flippingutilities.v2.unresolved;

import com.flippingutilities.v2.ledger.RecipeCatalog.Template;
import com.flippingutilities.v2.model.ApplyTo;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.MovementKind;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.RecipeNode;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.Rule;
import com.flippingutilities.v2.model.WriteoffMode;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * Builds the engine records a choice writes. Templates carry the placeholder id {@link #PLACEHOLDER} (and leftover refs
 * derived from it) until {@link #finish} gives them real ids, the suggestion key, the origin and the times.
 * <p>
 * Event decisions (move, transfer) are ordered at their {@code madeAt} (records.md §6, the engine's decision key), so a
 * guess that must fund a past sale is dated one millisecond before it: the moved or transferred units are then
 * available to that sale and to nothing earlier.
 */
public final class Guesses
{
	public static final String PLACEHOLDER = "pending";

	private Guesses()
	{
	}

	public static DecisionRecord recipe(String account, Template t, String saleRef, long from, long to)
	{
		DecisionRecord d = com.flippingutilities.v2.ledger.RecipeCatalog.decision(PLACEHOLDER, account, t, saleRef, from, to, 0);
		return d.toBuilder().type(DecisionType.ANSWER).itemId(t.getProductItemId()).build();
	}

	public static DecisionRecord move(String account, int item, String lotRef, long from, long to, Pool pool, long at)
	{
		return DecisionRecord.builder().id(PLACEHOLDER).account(account).type(DecisionType.ANSWER).op(DecisionOp.MOVE)
			.ref(lotRef).from(from).to(to).pool(pool).itemId(item).madeAt(at).build();
	}

	public static DecisionRecord transfer(String fromAccount, String toAccount, int item, String lotRef, long from, long to, long at)
	{
		return DecisionRecord.builder().id(PLACEHOLDER).account(fromAccount).type(DecisionType.ANSWER).op(DecisionOp.TRANSFER)
			.ref(lotRef).from(from).to(to).toAccount(toAccount).itemId(item).madeAt(at).build();
	}

	public static DecisionRecord swapReverse(String account, int item, String saleRef, long from, long to, String rebuyRef, boolean cascade)
	{
		DecisionRecord.DecisionRecordBuilder b = DecisionRecord.builder().id(PLACEHOLDER).account(account).type(DecisionType.ANSWER)
			.op(DecisionOp.SWAP_REVERSE).ref(saleRef).from(from).to(to).itemId(item).cascade(cascade);
		if (rebuyRef != null)
		{
			b.addRef(rebuyRef);
		}
		return b.build();
	}

	public static DecisionRecord writeoff(String account, int item, String lotRef, long from, long to, WriteoffMode mode, String why)
	{
		return writeoff(account, item, lotRef, from, to, mode, why, 0);
	}

	/**
	 * @param at when the write-off happened (its transaction's time), 0 = when it is answered. Old stock "used up" is
	 *           dated when it was bought, so a loss of long ago doesn't land in this month's profit.
	 */
	public static DecisionRecord writeoff(String account, int item, String lotRef, long from, long to, WriteoffMode mode, String why,
		long at)
	{
		return DecisionRecord.builder().id(PLACEHOLDER).account(account).type(DecisionType.ANSWER).op(DecisionOp.WRITEOFF)
			.ref(lotRef).from(from).to(to).writeoffMode(mode).reason(why).itemId(item).madeAt(at).build();
	}

	/** When old stock was bought, for a write-off dated then (units are free in their pool from this time). */
	public static long boughtAt(com.flippingutilities.v2.ledger.Ledger.OpenUnits u)
	{
		return Math.max(u.availableAt, u.orderTime);
	}

	/**
	 * When old stock "used up" is dated: at the item's last 1.x trade (its last sale or newest buy before
	 * {@code until}, the end of 1.x data; null = no bound), never before the lot was bought. Dated at each lot's own buy,
	 * every lot would recalculate the item's history from that time (~100 ms an item on a 25k-line file); dated at the
	 * item's last trade, nothing comes after it to recalculate, and the loss still lands in the past, not this month.
	 */
	public static long usedUpAt(com.flippingutilities.v2.ledger.Ledger.OpenUnits u, Long lastFactAt, Long until)
	{
		long t = lastFactAt == null ? boughtAt(u) : lastFactAt;
		if (until != null)
		{
			t = Math.min(t, until);
		}
		return Math.max(boughtAt(u), t);
	}

	public static DecisionRecord deleteTrade(String account, int item, String tradeId)
	{
		return DecisionRecord.builder().id(PLACEHOLDER).account(account).type(DecisionType.ANSWER).op(DecisionOp.DELETE_TRADE)
			.tradeId(tradeId).itemId(item).build();
	}

	/** "Enter what it cost…": opening stock just before the sale, at the cost the user typed. */
	public static MovementRecord opening(String account, int item, long qty, long cost, long at)
	{
		return MovementRecord.builder().id(PLACEHOLDER).account(account).itemId(item).qty(qty).value(cost)
			.type(MovementKind.OPENING).at(at).build();
	}

	public static DecisionRecord dismiss(String account, int item, String key)
	{
		return DecisionRecord.builder().id(PLACEHOLDER).account(account).type(DecisionType.DISMISS).op(DecisionOp.NONE)
			.key(key).itemId(item).build();
	}

	public static DecisionRecord rule(String account, Rule rule, ApplyTo applyTo, long since)
	{
		return DecisionRecord.builder().id(PLACEHOLDER).account(account).type(DecisionType.RULE)
			.op(rule.isDismiss() ? DecisionOp.NONE : DecisionOp.POLICY).rule(rule).applyTo(applyTo).since(since).pinned(true).build();
	}

	/**
	 * Real ids, times and origin for a choice's records; decisions also get the suggestion key. A movement answer gets
	 * a marker decision ({@code answer}, op {@code none}, refs = the movement) so the answer is listed and undone like
	 * the others.
	 */
	public static List<LedgerRecord> finish(List<LedgerRecord> templates, String key, Supplier<String> ids, long now,
		Origin origin, boolean pinned)
	{
		List<LedgerRecord> out = new ArrayList<>();
		for (LedgerRecord r : templates)
		{
			if (r instanceof DecisionRecord)
			{
				DecisionRecord d = (DecisionRecord) r;
				String id = ids.get();
				DecisionRecord.DecisionRecordBuilder b = d.toBuilder().id(id).modifiedAt(now).origin(origin)
					.madeAt(d.getMadeAt() > 0 ? d.getMadeAt() : now)
					.pinned(pinned || d.getType() == DecisionType.RULE)
					.tree(rekey(d.getTree(), id));
				// a standing rule carries it too: taking the answer back later turns off the rule made with it
				out.add(b.key(key).build());
			}
			else if (r instanceof MovementRecord)
			{
				MovementRecord m = (MovementRecord) r;
				String id = ids.get();
				out.add(m.toBuilder().id(id).modifiedAt(now).origin(Origin.USER).build());
				out.add(DecisionRecord.builder().id(ids.get()).account(m.getAccount()).type(DecisionType.ANSWER).op(DecisionOp.NONE)
					.key(key).itemId(m.getItemId()).addRef(Refs.movement(id)).madeAt(now).modifiedAt(now).origin(origin)
					.pinned(pinned).build());
			}
			else
			{
				out.add(r);
			}
		}
		return out;
	}

	private static RecipeNode rekey(RecipeNode n, String id)
	{
		if (n == null)
		{
			return null;
		}
		String lo = n.getLeftover();
		if (lo != null && lo.startsWith("m:" + PLACEHOLDER + "."))
		{
			lo = "m:" + id + lo.substring(2 + PLACEHOLDER.length());
		}
		List<RecipeNode> kids = new ArrayList<>();
		for (RecipeNode c : n.getChildren())
		{
			kids.add(rekey(c, id));
		}
		List<RecipeNode.CoProduct> cos = new ArrayList<>();
		for (RecipeNode.CoProduct co : n.getCoProducts())
		{
			String lot = co.getLot();
			if (lot != null && lot.startsWith("m:" + PLACEHOLDER + "."))
			{
				lot = "m:" + id + lot.substring(2 + PLACEHOLDER.length());
			}
			cos.add(new RecipeNode.CoProduct(co.getItemId(), co.getQty(), lot, co.getWeight()));
		}
		return n.toBuilder().leftover(lo).clearChildren().children(kids).clearCoProducts().coProducts(cos).build();
	}

	/** What {@link #revert} undid, back in force: decisions active again, movements back (a failed undo puts it back). */
	public static List<LedgerRecord> restore(List<LedgerRecord> applied, long now)
	{
		List<LedgerRecord> out = new ArrayList<>();
		for (LedgerRecord r : applied)
		{
			if (r instanceof DecisionRecord)
			{
				out.add(((DecisionRecord) r).toBuilder().revertedAt(null).modifiedAt(now).build());
			}
			else if (r instanceof MovementRecord)
			{
				out.add(((MovementRecord) r).toBuilder().deleted(false).modifiedAt(now).build());
			}
		}
		return out;
	}

	/** The undo of what {@link #finish} wrote: decisions reverted, movements deleted. */
	public static List<LedgerRecord> revert(List<LedgerRecord> applied, long now)
	{
		List<LedgerRecord> out = new ArrayList<>();
		for (LedgerRecord r : applied)
		{
			if (r instanceof DecisionRecord)
			{
				out.add(((DecisionRecord) r).toBuilder().revertedAt(now).modifiedAt(now).build());
			}
			else if (r instanceof MovementRecord)
			{
				out.add(((MovementRecord) r).toBuilder().deleted(true).modifiedAt(now).build());
			}
		}
		return out;
	}
}
