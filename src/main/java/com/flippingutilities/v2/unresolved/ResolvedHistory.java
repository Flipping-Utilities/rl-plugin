package com.flippingutilities.v2.unresolved;

import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.unresolved.UnresolvedService.Options;
import com.flippingutilities.v2.unresolved.UnresolvedService.Resolved;
import java.time.Instant;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * "Resolved this month": the answers given this calendar month, read back by key from the snapshot's answers. Undoing
 * one is an answer like the others ({@link AnswerService#undoResolved}).
 * <p>
 * Threads: the caller's (the sidebar worker). It reads the published snapshot only and keeps no state.
 */
final class ResolvedHistory
{
	private final LedgerEngine engine;
	private final Options opt;

	ResolvedHistory(LedgerEngine engine, Options opt)
	{
		this.engine = engine;
		this.opt = opt;
	}

	/** Answers (and "leave unresolved") given this calendar month, newest first. */
	public List<Resolved> resolvedThisMonth(AccountScope scope)
	{
		long now = opt.getClock().getAsLong();
		YearMonth month = YearMonth.from(Instant.ofEpochMilli(now).atZone(opt.getZone()));
		Map<String, List<DecisionRecord>> byKey = new LinkedHashMap<>();
		for (DecisionRecord d : engine.snapshot().getAnswers())
		{
			if (d.getKey() == null || d.getType() == DecisionType.RULE || !scope.covers(d.getAccount()) && !anyCovered(scope, d))
			{
				continue;
			}
			long at = d.getModifiedAt() != null ? d.getModifiedAt() : d.getMadeAt();
			if (!YearMonth.from(Instant.ofEpochMilli(at).atZone(opt.getZone())).equals(month))
			{
				continue;
			}
			byKey.computeIfAbsent(d.getKey(), k -> new ArrayList<>()).add(d);
		}
		List<Resolved> out = new ArrayList<>();
		for (Map.Entry<String, List<DecisionRecord>> e : byKey.entrySet())
		{
			DecisionRecord d = e.getValue().get(0);
			int item = Det.itemOfKey(e.getKey());
			long at = d.getModifiedAt() != null ? d.getModifiedAt() : d.getMadeAt();
			out.add(new Resolved(e.getKey(), d.getAccount(), item, opt.getItemNames().apply(item), describe(d), at, e.getValue()));
		}
		out.sort(Comparator.comparingLong(Resolved::getAt).reversed().thenComparing(Resolved::getKey));
		return out;
	}

	private static boolean anyCovered(AccountScope scope, DecisionRecord d)
	{
		return d.getToAccount() != null && scope.covers(d.getToAccount());
	}

	private String describe(DecisionRecord d)
	{
		if (d.getType() == DecisionType.DISMISS)
		{
			return "Left unresolved";
		}
		switch (d.getOp())
		{
			case RECIPE:
				return "Made from parts";
			case MOVE:
				return d.getPool() == com.flippingutilities.v2.model.Pool.FLIP ? "Used Kept stock" : "Moved to " + d.getPool().label();
			case TRANSFER:
				return "Bought on " + opt.getAccountNames().apply(d.getAccount());
			case SWAP_REVERSE:
				return "Reverse flip";
			case WRITEOFF:
				return "consumed".equals(d.getReason()) ? "Used up" : Det.OUTSIDE.equals(d.getReason()) ? "Sold or used elsewhere" : "Marked as gone";
			case DELETE_TRADE:
				return "Removed a double count";
			case REMATCH:
				return "Recalculated";
			case NONE:
				return d.getRefs().isEmpty() ? "Left unresolved" : "Entered what it cost";
			default:
				return "Answered";
		}
	}
}
