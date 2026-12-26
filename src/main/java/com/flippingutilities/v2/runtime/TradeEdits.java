package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.Edits;
import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.ledger.LedgerPosition;
import com.flippingutilities.v2.ledger.Preview;
import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.storage.fills.FillCoalescer;
import com.flippingutilities.v2.storage.v1.V1Mapping;
import com.flippingutilities.v2.ui.UiFormat;
import com.flippingutilities.v2.unresolved.UnresolvedService;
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
 * deleted trade stays in the item's history as "deleted" and can be brought back from there at any time, on any PC. One that was
 * deleted elsewhere (a 1.x client with sync, the site) says so in its own record.
 * <p>
 * Threading: the sidebar's worker thread (each call waits for the ledger thread).
 */
@Slf4j
@RequiredArgsConstructor
final class TradeEdits
{
	/** Keys of a history row: {@code x:account:trade} deleted, {@code m:account:trade} without a buy, a holding's lot, a transaction's id. */
	static final String DELETED = "x:";
	static final String NO_BUY = "m:";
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
		/** Every delete of a trade in force: two PCs can each have one. */
		private final Map<String, List<DecisionRecord>> deletes = new HashMap<>();
		private final Map<String, DecisionRecord> recipes = new LinkedHashMap<>();
		/** Trades with units in a result kept as 1.x had it: such a result never changes, so neither can they. */
		private final Set<String> kept = new HashSet<>();
		/** Units of each trade that a transaction has. */
		private final Map<String, Long> matched = new HashMap<>();
		/** The trades of the sales that stay as 1.x had them: what it had no purchase for isn't asked about. */
		private final Set<String> keptSales = new HashSet<>();
		private final List<StoredRecord> facts;
		/** All results of 1.x, also those that ended. */
		private final List<StoredRecord> of1x;
		private final List<DecisionRecord> choices = new ArrayList<>();

		private Item(String account, LedgerEngine.ItemHistory h)
		{
			this.account = account;
			this.transactions = h.getTransactions();
			this.facts = h.getFacts();
			this.of1x = h.getOf1x();
			h.getKeptSales().forEach(ref -> keptSales.add(Refs.id(ref)));
			Map<String, DecisionRecord> latest = new LinkedHashMap<>();
			for (StoredRecord s : h.getFacts())
			{
				if (s.getRecord() instanceof TradeRecord)
				{
					TradeRecord t = (TradeRecord) s.getRecord();
					if (account.equals(t.getAccount()))
					{
						trades.merge(t.getId(), t, Edits::latest);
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
				choices.add(d);
				if (d.getOp() == DecisionOp.DELETE_TRADE || d.getOp() == DecisionOp.INCLUDE_TRADE)
				{
					toggles.put(d.getTradeId(), d);
					if (d.getOp() == DecisionOp.DELETE_TRADE)
					{
						deletes.computeIfAbsent(d.getTradeId(), k -> new ArrayList<>()).add(d);
					}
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

		/**
		 * Not one that repeats another trade (1.x added it twice from the GE history): that never counted, and would count twice. Nor the
		 * second record of an order two PCs recorded: nobody deleted it, the first one has its units.
		 */
		private boolean canComeBack(TradeRecord t)
		{
			return deleted(t) && t.copyOf() == null && !(t.isExcluded() && V1Mapping.repeats(t));
		}

		private boolean deleted(TradeRecord t)
		{
			DecisionRecord d = toggles.get(t.getId());
			return d == null ? t.isDeleted() : d.getOp() == DecisionOp.DELETE_TRADE;
		}

		Collection<TradeRecord> trades()
		{
			return trades.values();
		}

		/** The account's own trade, or null. */
		TradeRecord trade(String id)
		{
			return trades.get(id);
		}

		/** Whether a fill is part of what counts: not one of a deleted trade, nor of another one's double. */
		boolean countsFill(String tradeId)
		{
			int alias = tradeId.indexOf(FillCoalescer.ALIAS_SEPARATOR);
			TradeRecord t = trades.get(trades.containsKey(tradeId) || alias < 0 ? tradeId : tradeId.substring(0, alias));
			return t == null || counts(t);
		}

		/** Neither deleted nor left out as another one's double. */
		boolean counts(TradeRecord t)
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

		/**
		 * Says on a history row whether its trades can be taken back.
		 *
		 * @param parts the transactions it stands for, if any
		 * @param ids its trades
		 */
		void mark(HistoryEntry.HistoryEntryBuilder row, List<TransactionRecord> parts, Set<String> ids)
		{
			if (!parts.isEmpty() && parts.get(0).getMethod() == Method.LEGACY)
			{
				row.locked(LOCKED);
				return;
			}
			boolean recipe = parts.stream().anyMatch(x -> account.equals(x.getAccount()) && recipeOf(x) != null);
			row.editable(recipe || ids.stream().anyMatch(this::editable))
				.locked(!recipe && !ids.isEmpty() && kept.containsAll(ids) ? LOCKED : null);
		}

		/** The trades no transaction stands for: sales (of units) without a known buy, and those the user deleted. */
		List<ItemPages.Row> rows()
		{
			List<ItemPages.Row> out = new ArrayList<>();
			for (TradeRecord t : trades.values())
			{
				long open = t.getFilledQty() - matched.getOrDefault(t.getId(), 0L);
				if (t.getFilledQty() > 0 && canComeBack(t))
				{
					out.add(ItemPages.tradeRow(DELETED, HistoryKind.DELETED, account, t, t.getFilledQty()));
				}
				else if (!t.isBuy() && open > 0 && counts(t) && !keptSales.contains(t.getId()))
				{
					out.add(ItemPages.tradeRow(NO_BUY, HistoryKind.MISSING_BUY, account, t, open));
				}
			}
			return out;
		}

		/** What it made so far, or null when that is only part of the story: some of it went into something else. */
		private Long profit(int itemId)
		{
			long out = 0;
			for (TransactionRecord x : transactions)
			{
				if (account.equals(x.getAccount()) && x.getProfit() != null)
				{
					if (x.getTree() != null && x.getTree().getItemId() != itemId)
					{
						return null;
					}
					out += x.getProfit();
				}
			}
			return out;
		}

		List<TransactionRecord> transactions()
		{
			return transactions;
		}

		/** The units of a sale nothing is counted for. */
		List<Leg> open(String tradeId)
		{
			return editable(tradeId) ? SaleEdits.open(tradeId, facts, transactions) : Collections.<Leg>emptyList();
		}
	}

	/** The trades a transaction is made of, what was sold first. */
	static Set<String> tradesOf(TransactionRecord x)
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

	Item read(String account, int itemId)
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
			else if (historyKey.startsWith(ItemPages.OFFER + account + ":"))
			{
				trades.add(historyKey.substring(ItemPages.OFFER.length() + account.length() + 1));
			}
			else if (historyKey.startsWith(account + ":h:"))
			{
				String of = historyKey.substring(account.length() + 3, historyKey.lastIndexOf(':'));
				if (!Refs.isMovement(of))
				{
					trades.add(of);
				}
			}
			Set<String> recipes = new HashSet<>();
			for (TransactionRecord x : ItemPages.sale(item.transactions, account, itemId, historyKey, zone.get()))
			{
				if (x.getMethod() == Method.LEGACY)
				{
					continue;
				}
				DecisionRecord recipe = item.recipeOf(x);
				if (recipe != null && recipes.add(recipe.getId()))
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
					out.add(new TradeChoice(account + ":" + TRADE + id, (t.isBuy() ? "Bought " : "Sold ") + UiFormat.qty(t.getFilledQty()) + " at "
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

	/** The latest edit stands on every PC: one made here is later than what it changes, also when the other PC's clock is ahead. */
	private long after(long edited)
	{
		return Math.max(now(), edited + 1);
	}

	private DecisionRecord reverted(DecisionRecord d)
	{
		long at = after(Edits.changedAt(d));
		return d.toBuilder().revertedAt(at).modifiedAt(at).build();
	}

	private long now()
	{
		return runtimes.get().options().now();
	}

	/** The changes a choice's key stands for, none when it is gone meanwhile. */
	private List<DecisionRecord> changes(int itemId, String key)
	{
		String account = accountOf(key);
		String what = key.substring(account.length() + 1);
		if (what.startsWith(RECIPE))
		{
			// more than one can stand for the same sale (the player's and 1.x's, or 1.x's from two PCs): the next one would take its place
			Map<String, DecisionRecord> recipes = read(account, itemId).recipes;
			DecisionRecord d = recipes.get(what.substring(RECIPE.length()));
			return d == null ? Collections.emptyList() : recipes.values().stream().filter(o -> o == d || sameUnits(o, d)).map(this::reverted)
				.collect(java.util.stream.Collectors.toList());
		}
		String id = what.substring(TRADE.length());
		return read(account, itemId).editable(id) ? Collections.singletonList(toggle(account, id, DecisionOp.DELETE_TRADE)) : Collections.emptyList();
	}

	/** About units of the same part of a sale, at least one of them the same. */
	private static boolean sameUnits(DecisionRecord a, DecisionRecord b)
	{
		return a.getRef().equals(b.getRef()) && (a.getFrom() == null || b.getTo() == null || a.getFrom() < b.getTo())
			&& (b.getFrom() == null || a.getTo() == null || b.getFrom() < a.getTo());
	}

	private static String accountOf(String key)
	{
		return key.substring(0, key.indexOf(':'));
	}

	/** What taking it back changes for this item, or null when it can't be done any more. */
	ChangePreview preview(int itemId, String key)
	{
		String account = accountOf(key);
		List<DecisionRecord> changes = changes(itemId, key);
		if (changes.isEmpty())
		{
			return null;
		}
		V2Runtime r = runtimes.get();
		Preview p;
		try
		{
			p = r.engine().previewInSteps(account, changes, itemId);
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
		Long profit = item.profit(itemId);
		lines.add(changes.get(0).getOp() == DecisionOp.RECIPE || profit == null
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
		List<DecisionRecord> changes = changes(itemId, key);
		if (changes.isEmpty())
		{
			return ActionResult.failed("That changed meanwhile");
		}
		boolean trade = changes.get(0).getOp() == DecisionOp.DELETE_TRADE;
		return applyAll(accountOf(key), changes, trade ? "Trade deleted. It stays in this item's history, where you can bring it back"
			: "Not a recipe any more", itemId);
	}

	/**
	 * Takes back what deleted the trade: the choices made here, and the marks in its own record (deleted, or left out on the site). The
	 * site goes by the record alone, and refuses every result with units of a trade that has one, whatever a choice says.
	 *
	 * @param historyKey a {@link #DELETED} row
	 */
	ActionResult bringBack(int itemId, String historyKey)
	{
		String key = historyKey.substring(DELETED.length());
		String account = accountOf(key);
		Item item = read(account, itemId);
		TradeRecord t = item.trade(key.substring(account.length() + 1));
		if (t == null || !item.canComeBack(t))
		{
			return ActionResult.failed("That changed meanwhile");
		}
		List<LedgerRecord> back = new ArrayList<>();
		for (DecisionRecord d : item.deletes.getOrDefault(t.getId(), Collections.emptyList()))
		{
			back.add(reverted(d));
		}
		if (t.isDeleted() || t.isExcluded())
		{
			back.add(marked(t, false, false));
		}
		List<LedgerRecord> costs = costsInstead(account, itemId, item, t, back);
		String done = costs.isEmpty() ? "The trade counts again" : "The trade counts again, instead of the cost you entered";
		back.addAll(costs);
		Made1x made = new Made1x(account, itemId, item, t.getId());
		if (!made.choices.isEmpty())
		{
			List<LedgerRecord> all = new ArrayList<>(back);
			all.addAll(made.choices);
			ActionResult r = applyAll(account, all, done, made.items.keySet().stream().mapToInt(Integer::intValue).toArray());
			if (r.isOk())
			{
				return r;
			}
			// (the trade comes back all the same: its sales are matched as usual, and "To review" asks about the rest)
			log.warn("account {}: what 1.x made of {} can't be made again", account, t.getId());
		}
		return applyAll(account, back, done, itemId);
	}

	/**
	 * What the player said that sales cost, since this purchase of theirs was deleted: taken back with it, or the purchase would be in stock
	 * and nothing would sell it. Only as far as no sale is without a purchase by that.
	 *
	 * @param back what brings the trade back
	 */
	private List<LedgerRecord> costsInstead(String account, int itemId, Item item, TradeRecord t, List<LedgerRecord> back)
	{
		long since = Long.MAX_VALUE;
		for (LedgerRecord r : back)
		{
			// (deleted twice, on two PCs: since the first)
			since = Math.min(since, r instanceof DecisionRecord ? ((DecisionRecord) r).getMadeAt() : Edits.markedAt(t));
		}
		Map<String, MovementRecord> entered = new HashMap<>();
		item.facts.stream().filter(s -> s.getRecord() instanceof MovementRecord).map(s -> (MovementRecord) s.getRecord())
			.forEach(m -> entered.merge(m.getId(), m, (a, b) -> Edits.changedAt(b) >= Edits.changedAt(a) ? b : a));
		// an answer goes with those for what its order sold later
		Map<String, List<LedgerRecord>> answers = new LinkedHashMap<>();
		for (DecisionRecord d : item.choices)
		{
			MovementRecord cost = d.getType() != DecisionType.ANSWER || d.getOp() != DecisionOp.NONE ? null
				: d.getRefs().stream().filter(Refs::isMovement).map(r -> entered.get(Refs.id(r))).filter(m -> m != null && !m.isDeleted() && m.isInflow()).findFirst().orElse(null);
			if (cost != null && t.isBuy() && account.equals(d.getAccount()) && Edits.changedAt(d) >= since)
			{
				List<LedgerRecord> all = answers.computeIfAbsent(UnresolvedService.firstAnswer(d.getId()), k -> new ArrayList<>());
				all.add(reverted(d));
				all.add(cost.toBuilder().deleted(true).modifiedAt(after(Edits.changedAt(cost))).build());
			}
		}
		List<LedgerRecord> out = new ArrayList<>();
		if (!answers.isEmpty())
		{
			LedgerEngine engine = runtimes.get().engine();
			List<LedgerRecord> all = new ArrayList<>(back);
			long asked = engine.previewInSteps(account, all, itemId).getUnresolvedQtyDelta();
			for (List<LedgerRecord> answer : answers.values())
			{
				List<LedgerRecord> with = new ArrayList<>(all);
				with.addAll(answer);
				if (engine.previewInSteps(account, with, itemId).getUnresolvedQtyDelta() <= asked)
				{
					all = with;
					out.addAll(answer);
				}
			}
		}
		return out;
	}

	/**
	 * What 1.x made of a trade that is about to come back, where nothing else says so: a recipe flip, and stock the upgrade closed as older
	 * than 2.0. Those results ended with the trade, here and on osrs.cloud, and stay so. The player's choice takes their place, as if made in
	 * 2.0. Its id comes from the result: two PCs that do it at once make one. A flip needs none, as its sale is matched again.
	 */
	private final class Made1x
	{
		private final String account, back;
		/** The first one is the trade's own. */
		private final Map<Integer, Item> items = new LinkedHashMap<>();
		private final List<DecisionRecord> choices = new ArrayList<>();

		private Made1x(String account, int itemId, Item item, String back)
		{
			this.account = account;
			this.back = back;
			items.put(itemId, item);
			Set<String> seen = new HashSet<>();
			for (StoredRecord s : item.of1x)
			{
				TransactionRecord x = (TransactionRecord) s.getRecord();
				if (account.equals(x.getAccount()) && x.getType() != TxKind.FLIP && tradesOf(x).stream().map(this::first).anyMatch(back::equals)
					&& seen.add(ownId(x)))
				{
					for (int i : s.getItems())
					{
						items.computeIfAbsent(i, k -> read(account, k));
					}
					TransactionRecord now = Copied1x.placed(x, this::placed);
					(x.getType() == TxKind.RECIPE ? recipe(now) : closed(now)).forEach(d -> choices.add(latest(d)));
				}
			}
		}

		private List<DecisionRecord> recipe(TransactionRecord x)
		{
			// another of its trades is still deleted: the last one that comes back brings the flip along
			if (!tradesOf(x).stream().allMatch(this::counts)
				|| items.values().stream().anyMatch(i -> i.transactions.stream().anyMatch(o -> o.getMethod() == Method.LEGACY && tradesOf(o).isEmpty() && ownId(o).equals(ownId(x)))))
			{
				return Collections.emptyList(); // (a copy without its trades: the numbers count already)
			}
			List<DecisionRecord> out = Recipes1x.choices(x, ownId(x), this::fill, l -> notChosen(l, DecisionOp.RECIPE), now());
			if (!out.isEmpty())
			{
				// (what "The 2.0 way" made of the same flip in between: the two would have to be taken apart one after the other)
				Set<String> seen = new HashSet<>();
				items.values().stream().flatMap(i -> i.choices.stream()).filter(d -> d.getOp() == DecisionOp.RECIPE && d.getOrigin() == Origin.MIGRATION
					&& x.getOutputs().stream().anyMatch(l -> on(d, l)) && seen.add(d.getId())).forEach(d -> out.add(reverted(d)));
			}
			return out;
		}

		/** What is still there of the stock: the purchase that is back, and those that were closed along with it. */
		private List<DecisionRecord> closed(TransactionRecord x)
		{
			List<DecisionRecord> out = new ArrayList<>();
			Map<String, List<long[]>> used = new HashMap<>();
			items.values().forEach(i -> i.transactions.stream().filter(o -> !o.getId().equals(x.getId())).forEach(o -> o.getInputs().forEach(l ->
				used.computeIfAbsent(l.getRef(), k -> new ArrayList<>()).add(new long[]{l.getFrom(), l.getTo()}))));
			TransactionRecord left = LedgerSync.withoutTaken(x, used, "");
			for (Leg in : left == null ? Collections.<Leg>emptyList() : left.getInputs())
			{
				for (Leg l : Refs.isFill(in.getRef()) && counts(Refs.id(in.getRef())) ? toClose(in) : Collections.<Leg>emptyList())
				{
					out.add(DecisionRecord.builder().id(Recipes1x.id(ownId(x), l)).account(account).type(DecisionType.EDIT).op(DecisionOp.WRITEOFF)
						.ref(l.getRef()).from(l.getFrom()).to(l.getTo()).writeoffMode(x.getWriteoffMode()).reason(x.getReason()).pinned(true)
						.madeAt(now()).modifiedAt(now()).origin(Origin.USER).build());
				}
			}
			return out;
		}

		/** It was made before, and taken back with the trade: an edit of it now, later than that one also when another PC's clock is ahead. */
		private DecisionRecord latest(DecisionRecord d)
		{
			long at = d.getModifiedAt();
			for (StoredRecord s : items.values().stream().flatMap(i -> i.facts.stream()).filter(s -> s.getRecord() instanceof DecisionRecord
				&& ((DecisionRecord) s.getRecord()).getId().equals(d.getId())).collect(java.util.stream.Collectors.toList()))
			{
				at = Math.max(at, after(Edits.changedAt(s.getRecord())));
			}
			return d.toBuilder().modifiedAt(at).build();
		}

		private boolean counts(String trade)
		{
			String id = first(trade);
			return id.equals(back) || items.values().stream().anyMatch(i -> i.trades.containsKey(id) && i.counts(i.trades.get(id)));
		}

		/** The record that has the units of this one, when another PC recorded the order too. */
		private String first(String trade)
		{
			String id = trade;
			for (int n = 0; n < 16; n++)
			{
				String next = id.equals(back) ? null : copyOf(id);
				if (next == null)
				{
					return id;
				}
				id = next;
			}
			return trade;
		}

		private String copyOf(String trade)
		{
			for (Item i : items.values())
			{
				TradeRecord t = i.trades.get(trade);
				if (t != null)
				{
					DecisionRecord d = i.toggles.get(trade);
					List<String> two = d == null || d.getOp() != DecisionOp.DELETE_TRADE ? Collections.emptyList() : MovedChoices.twoOrders(d.getKey());
					return t.copyOf() != null ? t.copyOf() : two.size() == 2 && two.contains(trade) ? two.get(two.get(0).equals(trade) ? 1 : 0) : null;
				}
			}
			return null;
		}

		/** Units of a copy as the first record has them: a choice about the copy's would be about a deleted trade. */
		private List<Leg> placed(Leg l)
		{
			String trade = Refs.isFill(l.getRef()) ? Refs.id(l.getRef()) : null, first = trade == null ? null : first(trade);
			return trade == null || trade.equals(first) ? Collections.singletonList(l) : MovedChoices.now(l, fills(trade), fills(first));
		}

		private List<FillRecord> fills(String trade)
		{
			Map<Integer, FillRecord> out = new java.util.TreeMap<>();
			items.values().stream().flatMap(i -> i.facts.stream()).filter(s -> s.getRecord() instanceof FillRecord)
				.map(s -> (FillRecord) s.getRecord()).filter(f -> f.getTradeId().equals(trade)).forEach(f -> out.putIfAbsent(f.getSeq(), f));
			return new ArrayList<>(out.values());
		}

		/** The units the player said nothing about yet. What an upgrade made of 1.x's flip goes with the next change of how the past counts. */
		private List<Leg> notChosen(Leg l, DecisionOp op)
		{
			List<long[]> free = Collections.singletonList(new long[]{l.getFrom(), l.getTo()});
			// (each of two PCs can have closed the same stock: once is enough)
			for (List<DecisionRecord> some : java.util.stream.Stream.concat(items.values().stream().map(i -> i.choices), java.util.stream.Stream.of(choices))
				.collect(java.util.stream.Collectors.toList()))
			{
				for (DecisionRecord d : some)
				{
					if (d.getOp() == op && d.getOrigin() != Origin.MIGRATION && on(d, l))
					{
						free = StillHeld.without(free, d.getFrom(), d.getTo());
					}
				}
			}
			return free.stream().map(u -> Leg.of(l.getRef(), u[0], u[1])).collect(java.util.stream.Collectors.toList());
		}

		/** Of the units that were closed: not those the player had still, on this PC or another one. */
		private List<Leg> toClose(Leg in)
		{
			List<LedgerRecord> choices = new ArrayList<>();
			items.values().forEach(i -> choices.addAll(i.choices));
			List<long[]> held = StillHeld.units(StillHeld.notes(choices)).getOrDefault(in.getRef(), Collections.emptyList());
			List<Leg> out = new ArrayList<>();
			for (Leg l : notChosen(in, DecisionOp.WRITEOFF))
			{
				List<long[]> free = Collections.singletonList(new long[]{l.getFrom(), l.getTo()});
				for (long[] u : held)
				{
					free = StillHeld.without(free, u[0], u[1]);
				}
				free.forEach(u -> out.add(Leg.of(l.getRef(), u[0], u[1])));
			}
			return out;
		}

		private boolean on(DecisionRecord d, Leg l)
		{
			return l.getRef().equals(d.getRef()) && d.getFrom() != null && d.getTo() != null && d.getFrom() < l.getTo() && l.getFrom() < d.getTo();
		}

		private FillRecord fill(String ref)
		{
			for (Item i : items.values())
			{
				for (StoredRecord s : i.facts)
				{
					if (s.getRecord() instanceof FillRecord && ((FillRecord) s.getRecord()).ref().equals(ref))
					{
						return (FillRecord) s.getRecord();
					}
				}
			}
			return null;
		}
	}

	/** Without the suffix of a copy that keeps its numbers only, or that was moved to other units ({@link LedgerSync}): that is it, too. */
	static String ownId(TransactionRecord x)
	{
		return x.getId().endsWith(".n") || x.getId().endsWith(".m") ? x.getId().substring(0, x.getId().length() - 2) : x.getId();
	}

	private TradeRecord marked(TradeRecord t, boolean deleted, boolean excluded)
	{
		return t.toBuilder().deleted(deleted).excluded(excluded).modifiedAt(after(Edits.markedAt(t))).build();
	}

	/**
	 * What undoes a change made here. A trade's facts can have moved on since: only its marks go back.
	 *
	 * @param was the trade before, null for a decision
	 */
	private LedgerRecord undone(String account, int item, LedgerRecord r, TradeRecord was)
	{
		if (r instanceof DecisionRecord)
		{
			DecisionRecord d = (DecisionRecord) r;
			return d.isActive() ? reverted(d) : d.toBuilder().revertedAt(null).modifiedAt(after(d.getRevertedAt())).build();
		}
		if (r instanceof MovementRecord)
		{
			MovementRecord m = (MovementRecord) r;
			return m.toBuilder().deleted(!m.isDeleted()).modifiedAt(after(Edits.changedAt(m))).build();
		}
		TradeRecord t = (TradeRecord) r, latest = read(account, item).trade(t.getId());
		return marked(latest == null ? t : latest, was.isDeleted(), was.isExcluded());
	}

	/** Applies changes together, all or none, with one undo for them all. */
	ActionResult applyAll(String account, List<? extends LedgerRecord> changes, String message, int... items)
	{
		try
		{
			LedgerEngine engine = runtimes.get().engine();
			Map<LedgerRecord, TradeRecord> was = new java.util.IdentityHashMap<>();
			for (LedgerRecord r : changes)
			{
				if (r instanceof TradeRecord)
				{
					was.put(r, read(account, items[0]).trade(((TradeRecord) r).getId()));
				}
			}
			long delta = engine.applyAll(account, changes, items).join().getProfitDelta();
			return ActionResult.done(message + (delta == 0 ? "" : UiFormat.DOT + UiFormat.signedGp(delta)), () ->
			{
				try
				{
					List<LedgerRecord> undo = new ArrayList<>();
					for (LedgerRecord r : changes)
					{
						undo.add(0, undone(account, items[0], r, was.get(r)));
					}
					engine.applyAll(account, undo, items).join();
				}
				catch (RuntimeException e)
				{
					log.warn("undo failed", e);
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
