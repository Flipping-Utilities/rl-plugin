package com.flippingutilities.v2.unresolved;

import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.WriteoffMode;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.unresolved.UnresolvedService.Applied;
import com.flippingutilities.v2.unresolved.UnresolvedService.Options;
import com.flippingutilities.v2.unresolved.UnresolvedService.Resolved;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The answers given lately, read back by key from the snapshot's answers. Undoing one is an answer like the others
 * ({@link AnswerService#undoResolved}).
 * <p>
 * Threads: the caller's (the sidebar worker). It reads the published snapshot only and keeps no state.
 */
final class ResolvedHistory
{
	/** How long an answer can be taken back from the list. */
	static final long RECENT = 30 * Det.DAY;

	/** Prefix of the key of one that isn't in effect; the choice's id follows. */
	private static final String WAITING = "waiting:";

	private final LedgerEngine engine;
	private final Options opt;

	ResolvedHistory(LedgerEngine engine, Options opt)
	{
		this.engine = engine;
		this.opt = opt;
	}

	/**
	 * Answers (and "leave it as it is") given in the last {@link #RECENT}, newest first. Before them, however old, every choice of the
	 * player that isn't in effect, also those made on an item's page: it counts again once it can.
	 */
	public List<Resolved> recentAnswers(AccountScope scope)
	{
		long since = opt.getClock().getAsLong() - RECENT;
		Map<DecisionRecord, Integer> waiting = engine.snapshot().getNotApplied();
		Set<String> notInEffect = new HashSet<>();
		waiting.keySet().forEach(d -> notInEffect.add(d.getId()));
		Map<String, List<DecisionRecord>> byKey = new LinkedHashMap<>();
		Map<String, List<DecisionRecord>> rules = new HashMap<>();
		for (DecisionRecord d : engine.snapshot().getAnswers())
		{
			if (d.getKey() == null || at(d) < since || notInEffect.contains(d.getId()) || !scope.covers(d.getAccount()) && !anyCovered(scope, d))
			{
				continue;
			}
			(d.getType() == DecisionType.RULE ? rules : byKey).computeIfAbsent(d.getKey(), k -> new ArrayList<>()).add(d);
		}
		List<Resolved> out = new ArrayList<>();
		for (Map.Entry<String, List<DecisionRecord>> e : byKey.entrySet())
		{
			DecisionRecord d = e.getValue().get(0);
			int item = Det.itemOfKey(e.getKey());
			List<DecisionRecord> all = new ArrayList<>(e.getValue());
			all.addAll(rules.getOrDefault(e.getKey(), Collections.emptyList()));
			out.add(new Resolved(e.getKey(), d.getAccount(), item, opt.getItemNames().apply(item), describe(d), at(d),
				d.getOrigin() == Origin.BULK, all, true));
		}
		Comparator<Resolved> newestFirst = Comparator.comparingLong(Resolved::getAt).reversed().thenComparing(Resolved::getKey);
		out.sort(newestFirst);
		List<Resolved> first = new ArrayList<>();
		waiting.forEach((d, item) ->
		{
			if (scope.covers(d.getAccount()) || anyCovered(scope, d))
			{
				first.add(new Resolved(WAITING + d.getId(), d.getAccount(), item, item == 0 ? "" : opt.getItemNames().apply(item), describe(d), at(d),
					false, Collections.singletonList(d), false));
			}
		});
		first.sort(newestFirst);
		first.addAll(out);
		return first;
	}

	private static long at(DecisionRecord d)
	{
		return d.getModifiedAt() != null ? d.getModifiedAt() : d.getMadeAt();
	}

	/** What an answer just written did. */
	String describe(Applied a)
	{
		for (Applied.Batch b : a.getBatches())
		{
			for (LedgerRecord r : b.getRecords())
			{
				if (r instanceof DecisionRecord && ((DecisionRecord) r).getType() != DecisionType.RULE)
				{
					return describe((DecisionRecord) r);
				}
			}
		}
		return "Answered";
	}

	private static boolean anyCovered(AccountScope scope, DecisionRecord d)
	{
		return d.getToAccount() != null && scope.covers(d.getToAccount());
	}

	/** What leaving a question as it is says about it, as its answer was worded. */
	private static String left(String key)
	{
		if (key == null)
		{
			return "Left as it is";
		}
		return Det.saleOfKey(key) != null ? "Not counted" : key.startsWith(Det.STALE + ":") ? "Still flipping"
			: key.startsWith(Det.REVERSE + ":") ? "A regular flip" : key.startsWith(Det.BROKEN + ":") ? "Both orders are real" : "Left as it is";
	}

	private String describe(DecisionRecord d)
	{
		if (d.getType() == DecisionType.DISMISS)
		{
			return left(d.getKey());
		}
		switch (d.getOp())
		{
			case RECIPE:
				return d.getKey() != null && d.getKey().startsWith(Det.DECANT + ":") ? "Decanted" : "Made from parts";
			case MOVE:
				return d.getPool() == Pool.FLIP ? "Used ones you kept" : "Moved to " + d.getPool().label();
			case TRANSFER:
				return "Bought on " + opt.getAccountNames().apply(d.getAccount());
			case SWAP_REVERSE:
				return "Sold first, bought back";
			case WRITEOFF:
				return d.getWriteoffMode() == WriteoffMode.LOSS ? "Used up or lost" : "Gone, not counted";
			case DELETE_TRADE:
				return "Removed a double count";
			case REMATCH:
				return "Recalculated";
			case NONE:
				return d.getRefs().isEmpty() ? left(d.getKey()) : "Cost entered";
			default:
				return d.getType() == DecisionType.EDIT ? "Your edit" : "Answered";
		}
	}
}
