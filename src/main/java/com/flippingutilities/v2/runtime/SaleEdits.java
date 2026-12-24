package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.Preview;
import com.flippingutilities.v2.ledger.RecipeCatalog;
import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.recipes.CatalogRecipe;
import com.flippingutilities.v2.recipes.RecipeTemplates;
import com.flippingutilities.v2.ui.UiFormat;
import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.ChangePreview;
import com.flippingutilities.v2.ui.model.SwapPreview;
import com.flippingutilities.v2.ui.model.TradeChoice;
import com.google.gson.JsonObject;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * What a sale's profit is worked out against, changed by the user: the buy before it or the one after it ("Change
 * pairing"), or the parts it was made of ("Made from parts"). A row of the item page can stand for several parts of one
 * offer: they change together, in one step.
 * <p>
 * Threading: the sidebar's worker thread (each call waits for the ledger thread).
 */
@Slf4j
@RequiredArgsConstructor
final class SaleEdits
{
	private static final String SEPARATOR = "|";

	private final Supplier<V2Runtime> runtimes;
	private final Supplier<ZoneId> zone;
	private final TradeEdits edits;
	private final IntFunction<String> names;
	private final IntFunction<List<CatalogRecipe>> recipesFor;

	/** A sale as a row of the item page has it. */
	private static final class Sale
	{
		String account;
		TradeEdits.Item item;
		/** What it is counted as now; empty for units without a known buy. */
		List<TransactionRecord> parts;
		/** Its units. */
		List<Leg> units = new ArrayList<>();

		boolean reverse()
		{
			return !parts.isEmpty() && parts.get(0).getType() == TxKind.REVERSE;
		}

		long qty()
		{
			return units.stream().mapToLong(Leg::qty).sum();
		}
	}

	private Sale sale(Collection<String> accounts, int itemId, String key)
	{
		for (String account : accounts)
		{
			TradeEdits.Item item = edits.read(account, itemId);
			Sale s = new Sale();
			s.account = account;
			s.item = item;
			String noBuy = TradeEdits.NO_BUY + account + ":";
			if (key.startsWith(noBuy))
			{
				s.parts = Collections.emptyList();
				s.units = item.open(key.substring(noBuy.length()));
			}
			else
			{
				s.parts = ItemPages.sale(item.transactions(), account, itemId, key, zone.get());
				boolean fits = !s.parts.isEmpty() && s.parts.stream().allMatch(x -> x.getMethod() != Method.LEGACY
					&& (x.getType() == TxKind.FLIP || x.getType() == TxKind.REVERSE));
				s.parts.forEach(x -> s.units.addAll(fits ? x.getOutputs() : Collections.<Leg>emptyList()));
			}
			if (!s.units.isEmpty())
			{
				return s;
			}
		}
		return null;
	}

	private DecisionRecord.DecisionRecordBuilder decision(Sale s, Leg l, DecisionOp op)
	{
		return DecisionRecord.builder().id(UUID.randomUUID().toString()).account(s.account).type(DecisionType.EDIT).op(op).ref(l.getRef())
			.from(l.getFrom()).to(l.getTo()).madeAt(runtimes.get().options().now()).origin(Origin.USER);
	}

	private Preview preview(Sale s, List<DecisionRecord> ds, int... items)
	{
		try
		{
			return runtimes.get().engine().previewInSteps(s.account, ds, items);
		}
		catch (RuntimeException e)
		{
			log.debug("no preview", e);
			return null;
		}
	}

	// ------------------------------------------------------------------ pairing

	private List<DecisionRecord> swaps(Sale s)
	{
		List<DecisionRecord> out = new ArrayList<>();
		s.units.forEach(l -> out.add(decision(s, l, s.reverse() ? DecisionOp.SWAP_REGULAR : DecisionOp.SWAP_REVERSE).build()));
		return out;
	}

	/** What pairing it the other way gives, or null when that can't be done (any more). */
	SwapPreview previewSwap(Collection<String> accounts, int itemId, String key)
	{
		Sale s = sale(accounts, itemId, key);
		if (s == null || s.parts.isEmpty())
		{
			return null;
		}
		Preview p = preview(s, swaps(s), itemId);
		if (p == null)
		{
			return null;
		}
		After now = new After(s.parts, s.units);
		After then = new After(p.getAdded(), s.units);
		if (then.qty == 0 && p.getAdded().isEmpty())
		{
			return null;
		}
		TransactionRecord first = s.parts.get(0);
		long proceeds = s.parts.stream().mapToLong(x -> x.getProceeds() == null ? 0 : x.getProceeds()).sum();
		long at = s.reverse() && first.getOpenedAt() != null ? first.getOpenedAt() : first.getClosedAt();
		return new SwapPreview(key, UiFormat.qty(s.qty()) + " sold at " + UiFormat.price(proceeds / Math.max(1, s.qty())) + ", "
			+ UiFormat.day(Instant.ofEpochMilli(at).atZone(zone.get()).toLocalDate()), s.reverse(),
			side(now, s.reverse()), side(then, !s.reverse()), effects(s, p, now, then));
	}

	private static SwapPreview.Side side(After x, boolean reverse)
	{
		String waits = x.waiting == 0 ? "" : UiFormat.qty(x.waiting) + (x.waiting == 1 ? " waits" : " wait") + " for your next buy";
		if (x.qty == 0)
		{
			return new SwapPreview.Side(x.waiting == 0 ? "No known buy" : "Waits for your next buy", null);
		}
		return new SwapPreview.Side("Bought " + (reverse ? "after" : "before") + " it, at " + x.price() + (waits.isEmpty() ? "" : "; " + waits),
			x.unknown ? null : Long.valueOf(x.profit));
	}

	/** What pairing it the other way does besides this sale. */
	private static List<String> effects(Sale s, Preview p, After now, After then)
	{
		List<String> out = new ArrayList<>();
		moved(s, p).forEach((pool, n) ->
		{
			String type = "{" + Holdings.typeOf(pool).label + "}";
			if (n > 0 && !s.reverse())
			{
				out.add((n == 1 ? "The one" : "The " + UiFormat.qty(n)) + " you had bought" + (now.known() ? " at " + now.price() : "")
					+ (n == 1 ? " moves" : " move") + " to " + type + ".");
			}
			else if (n > 0)
			{
				out.add(UiFormat.qty(n) + (n == 1 ? " goes" : " go") + " back to " + type + ".");
			}
			else if (pool != Pool.FLIP && n < 0)
			{
				out.add(UiFormat.qty(-n) + (n == -1 ? " comes" : " come") + " out of " + type + ".");
			}
		});
		long others = p.getProfitDelta() - (then.profit - now.profit);
		if (others != 0)
		{
			out.add("Your other flips change by " + UiFormat.signedGp(others) + ".");
		}
		long open = p.getUnresolvedQtyDelta();
		if (open != 0)
		{
			out.add(UiFormat.qty(Math.abs(open)) + (open > 0 ? " more" : " fewer") + " sold without a known buy.");
		}
		return out;
	}

	/** How many units each kind of stock gains or loses. */
	private static Map<Pool, Long> moved(Sale s, Preview p)
	{
		Map<Pool, Long> moved = new LinkedHashMap<>();
		for (Preview.LotDelta l : p.getLots())
		{
			if (Refs.isFill(l.getRef()) && s.item.trade(Refs.id(l.getRef())) != null)
			{
				moved.merge(l.getPool() == null ? Pool.FLIP : l.getPool(), l.getQtyAfter() - l.getQtyBefore(), Long::sum);
			}
		}
		return moved;
	}

	/** What making it from parts does besides this sale. */
	private static void rest(List<ChangePreview.Line> lines, Sale s, Preview p, long ofThisSale)
	{
		long others = p.getProfitDelta() - ofThisSale;
		if (others != 0)
		{
			lines.add(new ChangePreview.Line("Other flips", null, UiFormat.signedGp(others), Long.signum(others)));
		}
		long open = p.getUnresolvedQtyDelta();
		if (open != 0)
		{
			lines.add(new ChangePreview.Line("Sold without a known buy", null, (open > 0 ? "+" : "-") + UiFormat.qty(Math.abs(open)), open > 0 ? -1 : 1));
		}
		moved(s, p).forEach((pool, n) ->
		{
			if (n != 0)
			{
				lines.add(new ChangePreview.Line(Holdings.typeOf(pool).label, null, (n > 0 ? "+" : "-") + UiFormat.qty(Math.abs(n)), 0));
			}
		});
	}

	/** What some units of a sale are counted as. */
	private static final class After
	{
		long qty;
		long cost;
		long profit;
		long waiting;
		boolean unknown;

		After(List<TransactionRecord> all, List<Leg> units)
		{
			for (TransactionRecord x : all)
			{
				if (x.getOutputs().stream().noneMatch(l -> units.stream().anyMatch(l::overlaps)))
				{
					continue;
				}
				if (x.isOpen())
				{
					waiting += x.outputQty();
					continue;
				}
				qty += x.outputQty();
				unknown |= x.getCost() == null || x.getProfit() == null;
				cost += x.getCost() == null ? 0 : x.getCost() + x.getOtherCost() - x.getRetained();
				profit += x.getProfit() == null ? 0 : x.getProfit();
			}
		}

		boolean known()
		{
			return qty > 0 && !unknown;
		}

		String price()
		{
			return known() ? UiFormat.price(cost / qty) : qty > 0 ? "unknown" : "not yet";
		}

		String profit()
		{
			return known() ? UiFormat.signedGp(profit) : qty > 0 ? "unknown" : "after your next buy";
		}
	}

	ActionResult swap(Collection<String> accounts, int itemId, String key)
	{
		Sale s = sale(accounts, itemId, key);
		if (s == null || s.parts.isEmpty())
		{
			return ActionResult.failed("That sale changed meanwhile");
		}
		return edits.applyAll(s.account, swaps(s), s.reverse() ? "Paired with the buy before it" : "Paired with the buy after it", itemId);
	}

	// ------------------------------------------------------------------ made from parts

	/** What the sale can have been made of. */
	List<TradeChoice> recipes(Collection<String> accounts, int itemId, String key)
	{
		Sale s = sale(accounts, itemId, key);
		if (s == null)
		{
			return Collections.emptyList();
		}
		List<TradeChoice> out = new ArrayList<>();
		for (CatalogRecipe r : recipesFor.apply(itemId))
		{
			RecipeCatalog.Template t = RecipeTemplates.template(r, itemId);
			if (t.getComponents().isEmpty())
			{
				continue;
			}
			List<String> parts = new ArrayList<>();
			for (RecipeCatalog.Component c : t.getComponents())
			{
				parts.add((c.getQty() == 1 ? "" : UiFormat.qty(c.getQty()) + " x ") + names.apply(c.getItemId()));
			}
			String sub = (t.getMakes() == 1 ? "" : "Makes " + UiFormat.qty(t.getMakes()))
				+ (t.getOtherCost() <= 0 ? "" : (t.getMakes() == 1 ? "" : ", ") + UiFormat.gp(t.getOtherCost()) + " gp fee");
			out.add(new TradeChoice(s.account + SEPARATOR + key + SEPARATOR + r.getId(), String.join(" + ", parts), sub, "Use this recipe"));
		}
		return out;
	}

	private static final class Making
	{
		Sale sale;
		RecipeCatalog.Template recipe;
		List<DecisionRecord> decisions = new ArrayList<>();
		int[] items;
	}

	private Making making(int itemId, String choice)
	{
		int first = choice.indexOf(SEPARATOR);
		int second = choice.indexOf(SEPARATOR, first + 1);
		Making m = new Making();
		m.sale = sale(Collections.singleton(choice.substring(0, first)), itemId, choice.substring(first + 1, second));
		String id = choice.substring(second + 1);
		m.recipe = recipesFor.apply(itemId).stream().filter(r -> r.getId().equals(id)).findFirst().map(r -> RecipeTemplates.template(r, itemId))
			.orElse(null);
		if (m.sale == null || m.recipe == null)
		{
			return null;
		}
		m.items = java.util.stream.IntStream.concat(java.util.stream.IntStream.of(itemId),
			m.recipe.getComponents().stream().mapToInt(RecipeCatalog.Component::getItemId)).distinct().toArray();
		JsonObject extra = new JsonObject();
		extra.addProperty("rid", id);
		long now = runtimes.get().options().now();
		for (Leg l : m.sale.units)
		{
			m.decisions.add(RecipeCatalog.decision(UUID.randomUUID().toString(), m.sale.account, m.recipe, l.getRef(), l.getFrom(), l.getTo(),
				now).toBuilder().extra(extra.toString()).build());
		}
		return m;
	}

	/** What making it so changes, or null when the parts weren't bought before the sale. */
	ChangePreview previewRecipe(int itemId, String choice)
	{
		Making m = making(itemId, choice);
		Preview p = m == null ? null : preview(m.sale, m.decisions, m.items);
		if (p == null)
		{
			return null;
		}
		After now = new After(m.sale.parts, m.sale.units);
		After then = new After(p.getAdded(), m.sale.units);
		List<ChangePreview.Line> lines = new ArrayList<>();
		lines.add(new ChangePreview.Line("Cost each", now.qty == 0 ? "unknown" : now.price(), then.price(), 0));
		lines.add(new ChangePreview.Line("Profit", now.qty == 0 ? "unknown" : now.profit(), then.profit(),
			!then.known() ? 0 : Long.signum(then.profit - now.profit)));
		rest(lines, m.sale, p, then.profit - now.profit);
		return new ChangePreview(lines);
	}

	ActionResult makeFrom(int itemId, String choice)
	{
		Making m = making(itemId, choice);
		if (m == null)
		{
			return ActionResult.failed("That sale changed meanwhile");
		}
		return edits.applyAll(m.sale.account, m.decisions, "Counted as made from parts", m.items);
	}

	/** The units {@code [from, to)} of a trade's fills that nothing is counted for yet. */
	static List<Leg> open(String tradeId, Collection<StoredRecord> facts, Collection<TransactionRecord> transactions)
	{
		Map<String, Long> fills = new LinkedHashMap<>();
		for (StoredRecord r : facts)
		{
			if (r.getRecord() instanceof FillRecord && tradeId.equals(((FillRecord) r.getRecord()).getTradeId()))
			{
				FillRecord f = (FillRecord) r.getRecord();
				fills.put(Refs.fill(tradeId, f.getSeq()), f.getQty());
			}
		}
		List<Leg> out = new ArrayList<>();
		fills.forEach((ref, qty) ->
		{
			List<Leg> taken = new ArrayList<>();
			transactions.forEach(x -> x.getOutputs().stream().filter(l -> l.getRef().equals(ref)).forEach(taken::add));
			taken.sort(java.util.Comparator.comparingLong(Leg::getFrom));
			long at = 0;
			for (Leg l : taken)
			{
				if (l.getFrom() > at)
				{
					out.add(Leg.of(ref, at, l.getFrom()));
				}
				at = Math.max(at, l.getTo());
			}
			if (at < qty)
			{
				out.add(Leg.of(ref, at, qty));
			}
		});
		return out;
	}
}
