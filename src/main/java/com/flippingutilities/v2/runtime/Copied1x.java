package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.SameOrder;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.model.VoidRecord;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;

/**
 * The results of 1.x that name a copy ({@link SameOrders}): an order that ran on while the PC was upgraded, and that another PC had recorded
 * before. Such a result ends, as those of a deleted trade do. A sale finds its purchase again by itself, in the first record. What was made
 * of what, and which stock 1.x had closed, don't: the same choice says them that stands for a result whose trade was brought back
 * ({@link Recipes1x}), on the units of the first record.
 */
final class Copied1x
{
	private final Map<String, SameOrders.Order> orders;
	private final MovedChoices choices;
	/** Of 1.x and of 2.0, by id. */
	private final Map<String, StoredRecord> results = new LinkedHashMap<>();
	private final Set<String> voided = new HashSet<>();

	Copied1x(Map<String, SameOrders.Order> orders, MovedChoices choices)
	{
		this.orders = orders;
		this.choices = choices;
	}

	void line(StoredRecord s)
	{
		if (s.getRecord() instanceof TransactionRecord)
		{
			results.put(((TransactionRecord) s.getRecord()).getId(), s);
		}
		else if (s.getRecord() instanceof VoidRecord)
		{
			voided.add(((VoidRecord) s.getRecord()).getTransactionId());
		}
	}

	/** The items of the results that can name a copy: their choices need the other trades too. */
	Set<Integer> items()
	{
		Set<Integer> out = new TreeSet<>();
		for (StoredRecord s : results.values())
		{
			TransactionRecord x = (TransactionRecord) s.getRecord();
			if (isStuffOf1x(x) && TradeEdits.tradesOf(x).stream().map(orders::get)
				.anyMatch(o -> o != null && o.trade != null && SameOrder.alike(o.trade, o.trade)))
			{
				for (int i : s.getItems())
				{
					out.add(i);
				}
			}
		}
		return out;
	}

	static boolean isStuffOf1x(TransactionRecord x)
	{
		return x.getMethod() == Method.LEGACY && (x.getType() == TxKind.RECIPE || x.getType() == TxKind.WRITEOFF);
	}

	/** Makes the choices that aren't there yet. The first records have all their units by now. */
	void again()
	{
		results.keySet().removeAll(voided);
		// (what the recipes took of a copy)
		Map<String, List<long[]>> made = new HashMap<>();
		for (StoredRecord s : results.values())
		{
			TransactionRecord x = (TransactionRecord) s.getRecord();
			if (x.getType() == TxKind.RECIPE && isStuffOf1x(x) && namesACopy(x) && allCount(x))
			{
				TransactionRecord now = placed(x, choices::now);
				recipe(now, at(x)).forEach(d -> choices.add(d, s));
				if (now.getOutputs().stream().anyMatch(l -> choices.said(DecisionOp.RECIPE, l)))
				{
					addInputs(now, made);
				}
			}
		}
		for (StoredRecord s : results.values())
		{
			TransactionRecord x = (TransactionRecord) s.getRecord();
			if (x.getType() == TxKind.WRITEOFF && isStuffOf1x(x) && allCount(x))
			{
				List<Leg> closed = placed(x, choices::now).getInputs();
				TradeEdits.tradesOf(x).forEach(id -> choices.heldAsSaidLater(id, closed));
			}
		}
		for (StoredRecord s : results.values())
		{
			TransactionRecord x = (TransactionRecord) s.getRecord();
			if (x.getType() == TxKind.WRITEOFF && isStuffOf1x(x) && allCount(x) && (namesACopy(x) || isIn(x, made)))
			{
				closed(placed(x, choices::now), at(x), made).forEach(d -> choices.add(d, s));
			}
		}
		choices.notClosed(made);
	}

	/** (Every PC that does this writes the same.) */
	private static long at(TransactionRecord x)
	{
		return x.getCreatedAt() == null ? x.getClosedAt() : x.getCreatedAt();
	}

	private boolean allCount(TransactionRecord x)
	{
		return TradeEdits.tradesOf(x).stream().allMatch(this::counts);
	}

	private static void addInputs(TransactionRecord x, Map<String, List<long[]>> units)
	{
		x.getInputs().forEach(l -> units.computeIfAbsent(l.getRef(), k -> new ArrayList<>()).add(new long[]{l.getFrom(), l.getTo()}));
	}

	private static boolean isIn(TransactionRecord x, Map<String, List<long[]>> units)
	{
		return x.getInputs().stream().anyMatch(l -> units.getOrDefault(l.getRef(), Collections.emptyList()).stream()
			.anyMatch(u -> u[0] < l.getTo() && l.getFrom() < u[1]));
	}

	private boolean namesACopy(TransactionRecord x)
	{
		return TradeEdits.tradesOf(x).stream().anyMatch(id -> !choices.of(id).equals(id));
	}

	/** The result with its units where they are now. */
	static TransactionRecord placed(TransactionRecord x, Function<Leg, List<Leg>> now)
	{
		TransactionRecord.TransactionRecordBuilder b = x.toBuilder().clearInputs().clearOutputs();
		x.getInputs().forEach(l -> now.apply(l).forEach(b::input));
		x.getOutputs().forEach(l -> now.apply(l).forEach(b::output));
		return b.build();
	}

	private boolean counts(String trade)
	{
		SameOrders.Order o = orders.get(choices.of(trade));
		return o != null && !choices.deleted(o.trade);
	}

	private List<DecisionRecord> recipe(TransactionRecord x, long at)
	{
		return Recipes1x.choices(x, TradeEdits.ownId(x), this::fill, l -> choices.said(DecisionOp.RECIPE, l) ? Collections.emptyList()
			: Collections.singletonList(l), at);
	}

	/**
	 * What is left of the stock: the other PC can have sold units of the first record. Two PCs that were each upgraded can both have closed
	 * it; the second one finds the choice made of the first. A closing of the first record's own is said again when a recipe of the copy had
	 * some of its units: one PC's 1.x saw what became of them, the other one's only that they were gone.
	 */
	private List<DecisionRecord> closed(TransactionRecord x, long at, Map<String, List<long[]>> made)
	{
		Map<String, List<long[]>> used = new HashMap<>();
		if (x.getInputs().stream().anyMatch(choices::closedAgain))
		{
			made.forEach((ref, l) -> used.put(ref, new ArrayList<>(l)));
		}
		// (else one is made for those units too, and taken back at once: a closing ends with a choice about its units)
		for (StoredRecord s : results.values())
		{
			TransactionRecord o = (TransactionRecord) s.getRecord();
			if (!o.getId().equals(x.getId()) && (!isStuffOf1x(o) || !namesACopy(o)))
			{
				addInputs(placed(o, choices::now), used);
			}
		}
		choices.addTaken(used);
		TransactionRecord left = LedgerSync.withoutTaken(x, used, "");
		List<DecisionRecord> out = new ArrayList<>();
		for (Leg l : left == null ? Collections.<Leg>emptyList() : left.getInputs())
		{
			if (Refs.isFill(l.getRef()))
			{
				out.add(DecisionRecord.builder().id(Recipes1x.id(TradeEdits.ownId(x), l)).account(x.getAccount()).type(DecisionType.EDIT)
					.op(DecisionOp.WRITEOFF).ref(l.getRef()).from(l.getFrom()).to(l.getTo()).writeoffMode(x.getWriteoffMode()).reason(x.getReason())
					.pinned(true).madeAt(at).modifiedAt(at).origin(Origin.USER).build());
			}
		}
		return out;
	}

	private FillRecord fill(String ref)
	{
		SameOrders.Order o = Refs.isFill(ref) ? orders.get(Refs.id(ref)) : null;
		StoredRecord s = o == null ? null : o.fills.get(Refs.seq(ref));
		return s == null ? null : (FillRecord) s.getRecord();
	}
}
