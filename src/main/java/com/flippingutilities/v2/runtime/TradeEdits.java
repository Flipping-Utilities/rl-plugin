package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.ledger.LedgerPosition;
import com.flippingutilities.v2.ledger.Preview;
import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.ui.UiFormat;
import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.ChangePreview;
import com.flippingutilities.v2.ui.model.HistoryEntry;
import com.flippingutilities.v2.ui.model.HistoryKind;
import com.flippingutilities.v2.ui.model.TradeChoice;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * The rows of an item's history that no transaction stands for (sales without a known buy, deleted trades), and what the item
 * page can take back: one trade ("Delete this trade…"), or a recipe. Each is a decision: nothing is erased, a
 * deleted trade stays in the item's history as "deleted" and can be brought back from there at any time, on any PC.
 * <p>
 * Threading: the sidebar's worker thread (each call waits for the ledger thread).
 */
@Slf4j
@RequiredArgsConstructor
final class TradeEdits
{
	/** Keys of a history row: {@code x:account:trade} deleted, {@code m:account:trade} without a buy, a holding's lot, a transaction's id. */
	static final String DELETED = "x:";
	private static final String NO_BUY = "m:";
	private static final String LOCKED = "Kept as 1.x had it. To change it, recalculate the account (Data, Review…)";
	private static final String TRADE = "t:";
	private static final String RECIPE = "r:";

	private final Supplier<V2Runtime> runtimes;
	private final Supplier<ZoneId> zone;

	/** One account's lines about an item, as far as the edits need them. */
	final class Item
	{
		private final String account;
		private final List<TransactionRecord> transactions;
		/** The account's own (a group's history has the others' too). */
		private final Map<String, TradeRecord> trades = new LinkedHashMap<>();
		/** The delete / bring back decision of each trade that counts: the latest active one, as {@code Policies} has it. */
		private final Map<String, DecisionRecord> toggles = new LinkedHashMap<>();
		private final Map<String, DecisionRecord> recipes = new LinkedHashMap<>();
		/** Trades with units in a result kept as 1.x had it: such a result never changes, so neither can they. */
		private final Set<String> kept = new HashSet<>();
		/** Units of each trade that a transaction has. */
		private final Map<String, Long> matched = new HashMap<>();
		/** When the kept 1.x history ends, or null: what was sold before isn't asked about. */
		private final Long frozenBefore;

		private Item(String account, LedgerEngine.ItemHistory h)
		{
			this.account = account;
			this.transactions = h.getTransactions();
			this.frozenBefore = runtimes.get().engine().frozenBefore(account).join();
			Map<String, DecisionRecord> latest = new LinkedHashMap<>();
			for (StoredRecord s : h.getFacts())
			{
				if (s.getRecord() instanceof TradeRecord)
				{
					TradeRecord t = (TradeRecord) s.getRecord();
					if (account.equals(t.getAccount()))
					{
						trades.put(t.getId(), t);
					}
				}
				else if (s.getRecord() instanceof DecisionRecord)
				{
					// a later line of a decision replaces it, and counts as made then
					DecisionRecord d = (DecisionRecord) s.getRecord();
					latest.remove(d.getId());
					latest.put(d.getId(), d);
				}
			}
			for (DecisionRecord d : latest.values())
			{
				if (!d.isActive())
				{
					continue;
				}
				if (d.getOp() == DecisionOp.DELETE_TRADE || d.getOp() == DecisionOp.INCLUDE_TRADE)
				{
					toggles.put(d.getTradeId(), d);
				}
				else if (d.getOp() == DecisionOp.RECIPE && d.getRef() != null)
				{
					recipes.put(d.getId(), d);
				}
			}
			for (TransactionRecord x : transactions)
			{
				if (x.getMethod() == Method.LEGACY)
				{
					kept.addAll(tradesOf(x));
				}
				for (Leg out : x.getOutputs())
				{
					if (Refs.isFill(out.getRef()))
					{
						matched.merge(Refs.id(out.getRef()), out.qty(), Long::sum);
					}
				}
			}
		}

		private boolean deleted(TradeRecord t)
		{
			DecisionRecord d = toggles.get(t.getId());
			return d == null ? t.isDeleted() : d.getOp() == DecisionOp.DELETE_TRADE;
		}

		/** Neither deleted nor left out as another one's double. */
		private boolean counts(TradeRecord t)
		{
			return t.getFilledQty() > 0 && !deleted(t) && (toggles.containsKey(t.getId()) || !t.isExcluded());
		}

		private boolean editable(String tradeId)
		{
			TradeRecord t = trades.get(tradeId);
			return t != null && counts(t) && !kept.contains(tradeId);
		}

		/** The decision that made a transaction a recipe, or null. */
		private DecisionRecord recipeOf(TransactionRecord x)
		{
			if (x.getType() != TxKind.RECIPE || x.getMethod() == Method.LEGACY)
			{
				return null;
			}
			for (Leg out : x.getOutputs())
			{
				for (DecisionRecord d : recipes.values())
				{
					if (d.getRef().equals(out.getRef()) && (d.getFrom() == null || d.getFrom() < out.getTo())
						&& (d.getTo() == null || out.getFrom() < d.getTo()))
					{
						return d;
					}
				}
			}
			return null;
		}

		/** Says on a history row whether its trades can be taken back. */
		HistoryEntry.HistoryEntryBuilder mark(HistoryEntry.HistoryEntryBuilder row, TransactionRecord x)
		{
			if (x.getMethod() == Method.LEGACY)
			{
				return row.locked(LOCKED);
			}
			mark(row, tradesOf(x));
			return recipeOf(x) != null ? row.editable(true).locked(null) : row;
		}

		/** The same for the row of a lot that is held. */
		HistoryEntry.HistoryEntryBuilder mark(HistoryEntry.HistoryEntryBuilder row, String lotRef)
		{
			return mark(row, Refs.isFill(lotRef) ? Collections.singleton(Refs.id(lotRef)) : Collections.<String>emptySet());
		}

		private HistoryEntry.HistoryEntryBuilder mark(HistoryEntry.HistoryEntryBuilder row, Set<String> ids)
		{
			return row.editable(ids.stream().anyMatch(this::editable))
				.locked(!ids.isEmpty() && kept.containsAll(ids) ? LOCKED : null);
		}

		/** The trades no transaction stands for: sales (of units) without a known buy, and those the user deleted. */
		List<HistoryEntry> rows(String accountName)
		{
			List<HistoryEntry> out = new ArrayList<>();
			for (TradeRecord t : trades.values())
			{
				long open = t.getFilledQty() - matched.getOrDefault(t.getId(), 0L);
				if (t.getFilledQty() > 0 && deleted(t))
				{
					out.add(row(DELETED, HistoryKind.DELETED, t, t.getFilledQty(), "counts nowhere", accountName).sideText("deleted").build());
				}
				else if (!t.isBuy() && open > 0 && counts(t) && (frozenBefore == null || t.getUpdatedAt() >= frozenBefore))
				{
					out.add(row(NO_BUY, HistoryKind.MISSING_BUY, t, open, "not counted in profit", accountName).editable(editable(t.getId()))
						.build());
				}
			}
			return out;
		}

		private HistoryEntry.HistoryEntryBuilder row(String key, HistoryKind kind, TradeRecord t, long qty, String says, String accountName)
		{
			return HistoryEntry.builder().key(key + account + ":" + t.getId()).kind(kind).atMs(t.getUpdatedAt())
				.qtyText(UiFormat.qty(qty) + (t.isBuy() ? " bought" : " sold"))
				.detail(UiFormat.price(t.getSpent() / t.getFilledQty()) + " ea" + UiFormat.DOT + says).accountName(accountName);
		}

		private long profit()
		{
			long out = 0;
			for (TransactionRecord x : transactions)
			{
				out += account.equals(x.getAccount()) && x.getProfit() != null ? x.getProfit() : 0;
			}
			return out;
		}
	}

	/** The trades a transaction is made of, what was sold first. */
	private static Set<String> tradesOf(TransactionRecord x)
	{
		Set<String> out = new LinkedHashSet<>();
		x.getOutputs().forEach(l -> addTrade(out, l.getRef()));
		x.getInputs().forEach(l -> addTrade(out, l.getRef()));
		return out;
	}

	private static void addTrade(Set<String> trades, String ref)
	{
		if (Refs.isFill(ref))
		{
			trades.add(Refs.id(ref));
		}
	}

	/** An item's history, already read. Not on the ledger thread. */
	Item item(String account, LedgerEngine.ItemHistory h)
	{
		return new Item(account, h);
	}

	private Item read(String account, int itemId)
	{
		return new Item(account, runtimes.get().engine().itemHistory(account, itemId).join());
	}

	/** What a history row is made of that can be taken back: the recipe itself, then its trades of this item, the sale first. */
	List<TradeChoice> choices(Collection<String> accounts, int itemId, String historyKey)
	{
		List<TradeChoice> out = new ArrayList<>();
		for (String account : accounts)
		{
			Item item = read(account, itemId);
			Set<String> trades = new LinkedHashSet<>();
			if (historyKey.startsWith(NO_BUY + account + ":"))
			{
				trades.add(historyKey.substring(NO_BUY.length() + account.length() + 1));
			}
			else if (historyKey.startsWith(account + ":h:"))
			{
				addTrade(trades, historyKey.substring(account.length() + 3, historyKey.lastIndexOf(':')));
			}
			for (TransactionRecord x : item.transactions)
			{
				if (!x.getId().equals(historyKey) || x.getMethod() == Method.LEGACY)
				{
					continue;
				}
				DecisionRecord recipe = account.equals(x.getAccount()) ? item.recipeOf(x) : null;
				if (recipe != null)
				{
					out.add(new TradeChoice(account + ":" + RECIPE + recipe.getId(), "Not a recipe",
						"What was sold and what was used stand on their own again", "Take apart"));
				}
				trades.addAll(tradesOf(x));
			}
			for (String id : trades)
			{
				if (item.editable(id))
				{
					TradeRecord t = item.trades.get(id);
					out.add(new TradeChoice(account + ":" + TRADE + id, (t.isBuy() ? "Bought " : "Sold ") + UiFormat.qty(t.getFilledQty()) + " @ "
						+ UiFormat.price(t.getSpent() / t.getFilledQty()), UiFormat.day(Instant.ofEpochMilli(t.getUpdatedAt()).atZone(zone.get())
						.toLocalDate()), "Delete"));
				}
			}
		}
		return out;
	}

	// ------------------------------------------------------------------ taking back

	private DecisionRecord toggle(String account, String tradeId, DecisionOp op)
	{
		return DecisionRecord.builder().id(UUID.randomUUID().toString()).account(account).type(DecisionType.EDIT).op(op).tradeId(tradeId)
			.madeAt(now()).origin(Origin.USER).build();
	}

	private DecisionRecord reverted(DecisionRecord d)
	{
		return d.toBuilder().revertedAt(now()).modifiedAt(now()).build();
	}

	private long now()
	{
		return runtimes.get().options().now();
	}

	/** The change a choice's key stands for, or null when it is gone meanwhile. */
	private DecisionRecord change(int itemId, String key)
	{
		String account = accountOf(key);
		String what = key.substring(account.length() + 1);
		if (what.startsWith(RECIPE))
		{
			DecisionRecord d = read(account, itemId).recipes.get(what.substring(RECIPE.length()));
			return d == null ? null : reverted(d);
		}
		String id = what.substring(TRADE.length());
		return read(account, itemId).editable(id) ? toggle(account, id, DecisionOp.DELETE_TRADE) : null;
	}

	private static String accountOf(String key)
	{
		return key.substring(0, key.indexOf(':'));
	}

	/** What taking it back changes for this item, or null when it can't be done any more. */
	ChangePreview preview(int itemId, String key)
	{
		String account = accountOf(key);
		DecisionRecord d = change(itemId, key);
		if (d == null)
		{
			return null;
		}
		V2Runtime r = runtimes.get();
		Preview p;
		try
		{
			p = r.engine().previewInSteps(account, Collections.singletonList(d), itemId);
		}
		catch (RuntimeException e)
		{
			log.debug("no preview of {}", key, e);
			return null;
		}
		Item item = read(account, itemId);
		LedgerPosition position = r.snapshot().position(account, itemId);
		long held = position == null ? 0 : position.getHeldQty();
		long heldAfter = held;
		for (Preview.LotDelta l : p.getLots())
		{
			if (Refs.isFill(l.getRef()) && item.trades.containsKey(Refs.id(l.getRef())))
			{
				heldAfter += l.getQtyAfter() - l.getQtyBefore();
			}
		}
		List<ChangePreview.Line> lines = new ArrayList<>();
		// taking a recipe apart changes the profit of the items it used too: only the difference is right for all of them
		long profit = item.profit();
		lines.add(d.getOp() == DecisionOp.RECIPE
			? new ChangePreview.Line("Profit", null, UiFormat.signedGp(p.getProfitDelta()), Long.signum(p.getProfitDelta()))
			: new ChangePreview.Line("Profit, all time", UiFormat.gp(profit), UiFormat.gp(profit + p.getProfitDelta()),
				Long.signum(p.getProfitDelta())));
		lines.add(new ChangePreview.Line("You hold", UiFormat.qty(held), UiFormat.qty(heldAfter), 0));
		if (p.getUnresolvedQtyDelta() != 0)
		{
			long more = p.getUnresolvedQtyDelta();
			lines.add(new ChangePreview.Line("Sold without a known buy", null, (more > 0 ? "+" : "-") + UiFormat.qty(Math.abs(more)),
				more > 0 ? -1 : 1));
		}
		return new ChangePreview(lines);
	}

	ActionResult apply(int itemId, String key)
	{
		DecisionRecord d = change(itemId, key);
		if (d == null)
		{
			return ActionResult.failed("That changed meanwhile");
		}
		boolean trade = d.getOp() == DecisionOp.DELETE_TRADE;
		return apply(accountOf(key), itemId, d, trade ? "Trade deleted. It stays in this item's history, where you can bring it back"
			: "Not a recipe any more");
	}

	/** @param historyKey a {@link #DELETED} row */
	ActionResult bringBack(int itemId, String historyKey)
	{
		String key = historyKey.substring(DELETED.length());
		String account = accountOf(key);
		return apply(account, itemId, toggle(account, key.substring(account.length() + 1), DecisionOp.INCLUDE_TRADE), "The trade counts again");
	}

	private ActionResult apply(String account, int itemId, DecisionRecord d, String message)
	{
		try
		{
			LedgerEngine engine = runtimes.get().engine();
			long delta = engine.apply(account, d, itemId).join().getProfitDelta();
			DecisionRecord undo = d.isActive() ? reverted(d) : d.toBuilder().revertedAt(null).modifiedAt(now()).build();
			return ActionResult.done(message + (delta == 0 ? "" : UiFormat.DOT + UiFormat.signedGp(delta)), () ->
			{
				try
				{
					engine.apply(account, undo.toBuilder().modifiedAt(now()).build(), itemId).join();
				}
				catch (RuntimeException e)
				{
					log.warn("undo of {} failed", d.getId(), e);
				}
			});
		}
		catch (RuntimeException e)
		{
			log.warn("edit failed", e);
			Throwable c = e;
			while (c.getCause() != null)
			{
				c = c.getCause();
			}
			return ActionResult.failed("Couldn't do that: " + (c.getMessage() == null ? c.getClass().getSimpleName() : c.getMessage()));
		}
	}
}
