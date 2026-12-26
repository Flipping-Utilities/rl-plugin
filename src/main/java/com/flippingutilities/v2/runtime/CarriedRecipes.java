package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.Edits;
import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.migration.KeptRecipe;
import com.flippingutilities.v2.migration.MigrationBuild;
import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.migration.Migrator;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.RecipeNode;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.model.VoidRecord;
import com.flippingutilities.v2.storage.AccountStore;
import com.flippingutilities.v2.storage.JournalEntry;
import com.flippingutilities.v2.storage.v1.V1BackupFile;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import lombok.extern.slf4j.Slf4j;

/**
 * The recipe flips the upgrade read from the 1.x file, collected from the journal before a rebuild: 1.x forgets one along with its trades,
 * and a rebuild that only reads the file would lose what it made. As the journal of "The 2.0 way" has them they are choices, "As 1.x showed
 * it" has results, and "Start at zero" has nothing of them: those of an earlier rebuild are in account.json too ({@link Migrator#RECIPES}).
 * Not those the player changed or took apart in 2.0, which are carried as choices, nor those of a trade that is deleted.
 */
@Slf4j
final class CarriedRecipes
{
	private final String account;
	private final MigrationMode was;
	/** Null: as it was. */
	private final MigrationMode to;
	/** By id. */
	private final Map<String, StoredRecord> choices = new LinkedHashMap<>();
	private final Map<String, TransactionRecord> results = new LinkedHashMap<>(), remote = new LinkedHashMap<>();
	/** Those with their units, of results that hold numbers only now, as another PC's results have the units ({@link LedgerSync#numbersOnly}). */
	private final Map<String, TransactionRecord> replaced = new HashMap<>();
	/** Choices the player changed or took apart, by id. */
	private final Map<String, DecisionRecord> changed = new HashMap<>();

	CarriedRecipes(String account, MigrationMode was, MigrationMode to)
	{
		this.account = account;
		this.was = was;
		this.to = to;
	}

	/** A line of the journal that isn't dead. */
	void line(JournalEntry e)
	{
		LedgerRecord r = e.getRecord();
		if (r instanceof DecisionRecord && ((DecisionRecord) r).getOp() == DecisionOp.RECIPE && ((DecisionRecord) r).getOrigin() == Origin.MIGRATION)
		{
			DecisionRecord d = (DecisionRecord) r;
			if (CarriedChoices.isPlayers(d))
			{
				changed.put(d.getId(), d);
			}
			else if (!e.isRemote() && d.isActive() && d.getRef() != null && d.getTree() != null) // (another PC's come back from the site)
			{
				choices.put(d.getId(), StoredRecord.of(e.getArrivedAt(), e.getItems(), d));
			}
		}
		else if (isResult(r))
		{
			(e.isRemote() ? remote : results).put(((TransactionRecord) r).getId(), (TransactionRecord) r);
		}
		else if (r instanceof VoidRecord)
		{
			remote.remove(((VoidRecord) r).getTransactionId());
		}
	}

	/** A dead line. */
	void replaced(JournalEntry e)
	{
		if (!e.isRemote() && isResult(e.getRecord()) && !((TransactionRecord) e.getRecord()).getOutputs().isEmpty())
		{
			replaced.put(((TransactionRecord) e.getRecord()).getId(), (TransactionRecord) e.getRecord());
		}
	}

	private static boolean isResult(LedgerRecord r)
	{
		return r instanceof TransactionRecord && ((TransactionRecord) r).getMethod() == Method.LEGACY && ((TransactionRecord) r).getType() == TxKind.RECIPE;
	}

	/**
	 * Those the file could have lost: it has fewer units of one of their sales in recipe flips than this history.
	 *
	 * @param before of {@link Migrator#RECIPES}, or null
	 * @param ids    those that change with this rebuild ({@link OldOrders#ids})
	 * @param stays  false: it came from a file the account gives back or gave back
	 */
	KeptRecipe.All of(AccountStore store, Set<Long> dead, V1BackupFile.Content file, JsonElement before, Map<String, String> ids, Predicate<KeptRecipe> stays) throws IOException
	{
		choices.keySet().removeAll(changed.keySet());
		boolean fresh = was == MigrationMode.FRESH; // (such a history says nothing of recipe flips from before the upgrade)
		Map<String, KeptRecipe> byResult = new LinkedHashMap<>();
		for (JsonElement e : before != null && before.isJsonArray() ? before.getAsJsonArray() : new JsonArray())
		{
			KeptRecipe k = KeptRecipe.fromJson(e.getAsJsonObject());
			byResult.put(k.getResult(), k);
		}
		Map<String, KeptRecipe> known = new LinkedHashMap<>();
		remote.forEach((id, x) ->
		{
			// (they come back from the site, but not in another way; and one of this PC's file is made again, as if the file still had it)
			if (was == MigrationMode.HYBRID && (to != null && to != was || byResult.containsKey(TradeEdits.ownId(x)) || replaced.containsKey(TradeEdits.ownId(x))))
			{
				results.putIfAbsent(id, x);
			}
		});
		for (TransactionRecord x : new ArrayList<>(results.values()))
		{
			String of = TradeEdits.ownId(x);
			KeptRecipe k = byResult.get(of);
			if (k != null || x.getOutputs().isEmpty())
			{
				results.remove(x.getId());
			}
			if (k != null)
			{
				known.put(of, k);
			}
			else if (x.getOutputs().isEmpty() && replaced.containsKey(of))
			{
				results.put(of, replaced.get(of));
			}
		}
		Map<String, Long> sold = new HashMap<>();
		known.values().forEach(k -> k.getSold().values().forEach(orders -> orders.forEach((id, n) -> sold.merge(id, n, Long::sum))));
		choices.values().forEach(s -> soldBy(s).forEach((id, n) -> sold.merge(id, n, Long::sum)));
		results.values().forEach(x -> soldBy(x).forEach((id, n) -> sold.merge(id, n, Long::sum)));
		sold.entrySet().removeIf(e -> file.unitsSoldInRecipes(e.getKey()) >= e.getValue());
		known.values().removeIf(k -> k.getSold().values().stream().noneMatch(orders -> orders.keySet().stream().anyMatch(sold::containsKey)));
		choices.values().removeIf(s -> soldBy(s).keySet().stream().noneMatch(sold::containsKey));
		results.values().removeIf(x -> soldBy(x).keySet().stream().noneMatch(sold::containsKey));
		List<KeptRecipe> found = new ArrayList<>();
		if (fresh)
		{
			byResult.values().stream().filter(k -> k.getChoice() == null || !changed.containsKey(((DecisionRecord) k.getChoice().getRecord()).getId())).forEach(found::add);
		}
		else
		{
			found.addAll(known.values());
		}
		if (found.isEmpty() && choices.isEmpty() && results.isEmpty())
		{
			return KeptRecipe.All.NONE;
		}
		// what osrs.cloud has of those that are choices here: it goes on with the account as 1.x showed it, whatever this PC made of it
		List<TransactionRecord> there = new ArrayList<>(remote.values());
		there.removeIf(x -> x.getOutputs().isEmpty());
		List<KeptRecipe> flips = new ArrayList<>(found);
		flips.addAll(byResult.values());
		Journal j = new Journal(store, dead, flips, there);
		for (TransactionRecord x : results.values())
		{
			add(found, j.of(x));
		}
		for (StoredRecord s : choices.values())
		{
			add(found, j.of(s));
		}
		if (!choices.isEmpty() || fresh)
		{
			Map<KeptRecipe, TransactionRecord> known1x = new LinkedHashMap<>();
			for (TransactionRecord x : there)
			{
				KeptRecipe k = j.of(x);
				if (k != null)
				{
					known1x.put(k, x);
				}
			}
			found = new RecipeOrigins(account, byResult.values(), known1x, ids).of(found, changed.values());
		}
		Map<String, Long> filled = new HashMap<>();
		List<KeptRecipe> out = new ArrayList<>();
		for (KeptRecipe k : found)
		{
			boolean whole = k.getOf() == null || k.getOf().units().keySet().stream().allMatch(j::counts);
			if (k.units().keySet().stream().allMatch(j::counts) && stays.test(k) && (k.getOf() == null || stays.test(k.getOf())))
			{
				KeptRecipe kept = whole ? k : k.withOf(null);
				for (KeptRecipe with = kept; with != null; with = with.getOf())
				{
					with.units().keySet().forEach(id -> filled.put(ids.getOrDefault(id, id), j.trades.get(id).getFilledQty()));
				}
				out.add(renamed(kept, ids));
			}
		}
		out = (to == null ? was : to) != MigrationMode.HYBRID ? RecipeOrigins.parts(out)
			: RecipeOrigins.whole(out, there.stream().map(TradeEdits::ownId).collect(java.util.stream.Collectors.toSet()));
		Map<String, String> repeats = new HashMap<>();
		j.repeats.forEach((id, of) -> repeats.put(ids.getOrDefault(id, id), ids.getOrDefault(of, of)));
		return new KeptRecipe.All(out, repeats, filled, fresh);
	}

	private static void add(List<KeptRecipe> found, KeptRecipe k)
	{
		if (k != null)
		{
			found.add(k);
		}
	}

	private static Map<String, Long> soldBy(StoredRecord choice)
	{
		DecisionRecord d = (DecisionRecord) choice.getRecord();
		Map<String, Long> out = new HashMap<>();
		if (Refs.isFill(d.getRef()))
		{
			out.put(Refs.id(d.getRef()), d.getTree().getQty());
		}
		return out;
	}

	private static Map<String, Long> soldBy(TransactionRecord x)
	{
		Map<String, Long> out = new HashMap<>();
		x.getOutputs().stream().filter(l -> Refs.isFill(l.getRef())).forEach(l -> out.merge(Refs.id(l.getRef()), l.qty(), Long::sum));
		return out;
	}

	private KeptRecipe renamed(KeptRecipe k, Map<String, String> ids)
	{
		if (ids.isEmpty())
		{
			return k;
		}
		StoredRecord c = k.getChoice();
		return new KeptRecipe(account, k.getTime(), k.getCoins(), renamedSide(k.getSold(), ids), renamedSide(k.getBought(), ids), k.getResult(),
			c == null ? null : StoredRecord.of(c.getArrivedAt(), c.getItems(), OldOrders.renamed(c.getRecord(), ids)))
			.withOf(k.getOf() == null ? null : renamed(k.getOf(), ids));
	}

	private static Map<Integer, Map<String, Long>> renamedSide(Map<Integer, Map<String, Long>> side, Map<String, String> ids)
	{
		Map<Integer, Map<String, Long>> out = new LinkedHashMap<>();
		side.forEach((item, orders) -> orders.forEach((id, n) -> put(out, item, ids.getOrDefault(id, id), n)));
		return out;
	}

	private static void put(Map<Integer, Map<String, Long>> side, int item, String order, long units)
	{
		side.computeIfAbsent(item, k -> new LinkedHashMap<>()).merge(order, units, Long::sum);
	}

	/** What the journal has about those recipe flips. */
	private final class Journal
	{
		private final Map<String, TradeRecord> trades = new HashMap<>();
		/** Trades 1.x added twice. */
		private final Map<String, String> repeats = new HashMap<>();
		/** By trade: the last time the player deleted it, or brought it back. */
		private final Map<String, DecisionRecord> toggles = new HashMap<>();
		/** The results of 2.0 that sold what such a choice made: by its sale, and by the lot of another product. */
		private final Map<String, List<TransactionRecord>> made = new HashMap<>();

		private Journal(AccountStore store, Set<Long> dead, List<KeptRecipe> found, List<TransactionRecord> there) throws IOException
		{
			Set<String> refs = new HashSet<>(), orders = new HashSet<>();
			for (StoredRecord s : choices.values())
			{
				DecisionRecord d = (DecisionRecord) s.getRecord();
				refs.add(d.getRef());
				d.getTree().getCoProducts().forEach(c -> refs.add(c.getLot()));
				addOrder(orders, d.getRef());
				d.getRefs().forEach(ref -> addOrder(orders, ref));
			}
			results.values().forEach(x -> orders.addAll(TradeEdits.tradesOf(x)));
			there.forEach(x -> orders.addAll(TradeEdits.tradesOf(x)));
			found.forEach(k -> orders.addAll(k.units().keySet()));
			found.stream().filter(k -> k.getOf() != null).forEach(k -> orders.addAll(k.getOf().units().keySet()));
			Set<String> more = new HashSet<>();
			store.loadAll(e ->
			{
				LedgerRecord r = e.getRecord();
				if (dead.contains(e.getPosition()))
				{
					return;
				}
				if (r instanceof TradeRecord)
				{
					String of = MigrationBuild.duplicateOf((TradeRecord) r);
					if (of != null)
					{
						repeats.put(((TradeRecord) r).getId(), of);
					}
				}
				else if (r instanceof DecisionRecord && ((DecisionRecord) r).getTradeId() != null
					&& (((DecisionRecord) r).getOp() == DecisionOp.DELETE_TRADE || ((DecisionRecord) r).getOp() == DecisionOp.INCLUDE_TRADE))
				{
					toggles.merge(((DecisionRecord) r).getTradeId(), (DecisionRecord) r, (a, b) -> Edits.changedAt(b) >= Edits.changedAt(a) ? b : a);
				}
				else if (r instanceof TransactionRecord && ((TransactionRecord) r).getMethod() != Method.LEGACY)
				{
					TransactionRecord x = (TransactionRecord) r;
					for (Leg l : x.getType() == TxKind.RECIPE ? x.getOutputs() : x.getInputs())
					{
						if (refs.contains(l.getRef()))
						{
							made.computeIfAbsent(l.getRef(), k -> new ArrayList<>()).add(x);
							more.addAll(TradeEdits.tradesOf(x));
						}
					}
				}
			});
			orders.addAll(more);
			store.loadAll(e ->
			{
				if (e.getRecord() instanceof TradeRecord && orders.contains(((TradeRecord) e.getRecord()).getId()) && !dead.contains(e.getPosition()))
				{
					trades.put(((TradeRecord) e.getRecord()).getId(), (TradeRecord) e.getRecord());
				}
			});
		}

		private void addOrder(Set<String> orders, String ref)
		{
			if (Refs.isFill(ref))
			{
				orders.add(Refs.id(ref));
			}
		}

		private boolean counts(String trade)
		{
			DecisionRecord d = toggles.get(trade);
			return trades.containsKey(trade) && !trades.get(trade).isDeleted() && (d == null || !d.isActive() || d.getOp() != DecisionOp.DELETE_TRADE);
		}

		/** Null: some of its orders aren't known. */
		private KeptRecipe of(TransactionRecord x)
		{
			Map<Integer, Map<String, Long>> sold = new LinkedHashMap<>(), bought = new LinkedHashMap<>();
			if (!put(sold, x.getOutputs()) || !put(bought, x.getInputs()))
			{
				return null;
			}
			long parts = 0;
			for (Map<String, Long> orders : bought.values())
			{
				for (Map.Entry<String, Long> e : orders.entrySet())
				{
					// (1.x knows an average price without its fraction)
					parts += e.getValue() * (trades.get(e.getKey()).getSpent() / trades.get(e.getKey()).getFilledQty());
				}
			}
			return new KeptRecipe(account, x.getClosedAt(), x.getCost() == null ? 0 : x.getCost() - parts, sold, bought, x.getId(), null);
		}

		private boolean put(Map<Integer, Map<String, Long>> side, Collection<Leg> legs)
		{
			for (Leg l : legs)
			{
				TradeRecord t = Refs.isFill(l.getRef()) ? trades.get(Refs.id(l.getRef())) : null;
				if (t == null || t.getFilledQty() == 0)
				{
					return false;
				}
				CarriedRecipes.put(side, t.getItemId(), t.getId(), l.qty());
			}
			return true;
		}

		private KeptRecipe of(StoredRecord choice)
		{
			DecisionRecord d = (DecisionRecord) choice.getRecord();
			TradeRecord sale = Refs.isFill(d.getRef()) ? trades.get(Refs.id(d.getRef())) : null;
			if (sale == null)
			{
				return null;
			}
			Map<Integer, Map<String, Long>> sold = new LinkedHashMap<>(), bought = new LinkedHashMap<>();
			CarriedRecipes.put(sold, sale.getItemId(), sale.getId(), d.getTree().getQty());
			for (RecipeNode.CoProduct c : d.getTree().getCoProducts())
			{
				long left = c.getQty();
				for (TransactionRecord x : made.getOrDefault(c.getLot(), new ArrayList<>()))
				{
					long of = x.getInputs().stream().filter(l -> l.getRef().equals(c.getLot())).mapToLong(Leg::qty).sum();
					for (Leg l : x.getOutputs())
					{
						TradeRecord t = Refs.isFill(l.getRef()) ? trades.get(Refs.id(l.getRef())) : null;
						long n = Math.min(Math.min(l.qty(), of), left);
						if (t != null && n > 0)
						{
							CarriedRecipes.put(sold, t.getItemId(), t.getId(), n);
							of -= n;
							left -= n;
						}
					}
				}
			}
			Set<Integer> oldest = new HashSet<>();
			for (RecipeNode n : d.getTree().getChildren())
			{
				n.getLegs().forEach(i -> addPart(bought, d.getRefs().get(i), n.getQty()));
				if (n.getLegs().isEmpty())
				{
					oldest.add(n.getItemId());
				}
			}
			// (what it took of an item it names no purchase of)
			for (TransactionRecord x : oldest.isEmpty() ? new ArrayList<TransactionRecord>() : made.getOrDefault(d.getRef(), new ArrayList<>()))
			{
				if (x.getOutputs().stream().anyMatch(l -> l.getRef().equals(d.getRef()) && l.getFrom() < d.getTo() && d.getFrom() < l.getTo()))
				{
					x.getInputs().stream().filter(l -> Refs.isFill(l.getRef()) && !d.getRefs().contains(l.getRef()) && trades.containsKey(Refs.id(l.getRef()))
						&& oldest.contains(trades.get(Refs.id(l.getRef())).getItemId())).forEach(l -> addPart(bought, l.getRef(), l.qty()));
				}
			}
			return new KeptRecipe(account, sale.getUpdatedAt(), d.getTree().getOtherCost(), sold, bought, null, choice);
		}

		private void addPart(Map<Integer, Map<String, Long>> bought, String ref, long units)
		{
			TradeRecord t = Refs.isFill(ref) ? trades.get(Refs.id(ref)) : null;
			if (t != null)
			{
				CarriedRecipes.put(bought, t.getItemId(), t.getId(), units);
			}
		}
	}
}
