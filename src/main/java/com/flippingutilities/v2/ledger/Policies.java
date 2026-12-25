package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.ApplyTo;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.PolicyType;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.ProducedMode;
import com.flippingutilities.v2.model.Rule;
import com.flippingutilities.v2.model.TradeRecord;
import java.util.Collections;
import java.util.List;

/**
 * What the policies, standing rules and trade flags in force say about a source: its pool, the pools a sale draws
 * from, a merch_next policy, a consumed or produced rule, and whether its trade is usable at all.
 */
final class Policies
{
	// All fields belong to the ledger thread, like the ledger (not thread-safe).
	private final LedgerState state;
	private final DecisionIndex decisionIndex;

	Policies(LedgerState state, DecisionIndex decisionIndex)
	{
		this.state = state;
		this.decisionIndex = decisionIndex;
	}

	Pool resolvePool(Src s)
	{
		if (s.fill)
		{
			Pool tag = null;
			TradeRecord t = state.trades.get(s.id);
			if (t != null && t.getPool() != null)
			{
				tag = t.getPool();
			}
			DecisionRecord d = decisionIndex.entries().poolTags.get(s.id);
			if (d != null)
			{
				tag = d.getPool();
			}
			if (tag != null)
			{
				return tag;
			}
		}
		else if (s.movement != null && s.movement.getPool() != null)
		{
			return s.movement.getPool();
		}
		DecisionRecord rule = rule(s, PolicyType.POOL);
		if (rule != null && rule.getRule().getPool() != null)
		{
			return rule.getRule().getPool();
		}
		PolicyRecord p = policy(s, PolicyType.POOL);
		return p != null && p.getPool() != null ? p.getPool() : Pool.FLIP;
	}

	List<Pool> sellPools(Src s)
	{
		DecisionRecord rule = rule(s, PolicyType.SELL);
		if (rule != null && !rule.getRule().getPools().isEmpty())
		{
			return rule.getRule().getPools();
		}
		if (s.movement != null && s.movement.getPool() != null)
		{
			return Collections.singletonList(s.movement.getPool());
		}
		PolicyRecord p = policy(s, PolicyType.SELL);
		return p != null && !p.getPools().isEmpty() ? p.getPools() : Collections.singletonList(Pool.FLIP);
	}

	PolicyRecord merchNext(Src s)
	{
		PolicyRecord best = null;
		for (PolicyRecord p : state.policies.values())
		{
			if (p.getType() == PolicyType.MERCH_NEXT && p.getItemId() != null && p.getItemId() == s.item
				&& accountMatches(p.getAccount(), s.account) && s.orderTime >= p.getSince() && p.getCount() != null)
			{
				best = p;
			}
		}
		return best;
	}

	String consumedBy(Src s)
	{
		DecisionRecord rule = rule(s, PolicyType.CONSUMED);
		if (rule != null)
		{
			return "decision:" + rule.getId();
		}
		PolicyRecord p = policy(s, PolicyType.CONSUMED);
		return p == null ? null : "policy:" + p.getId();
	}

	/** [mode, provenance] when a produced policy or rule covers the sale, else null. */
	Object[] producedBy(Src s)
	{
		DecisionRecord rule = rule(s, PolicyType.PRODUCED);
		if (rule != null)
		{
			ProducedMode m = rule.getRule().getProducedMode();
			return new Object[]{m == null ? ProducedMode.NONE : m, "decision:" + rule.getId()};
		}
		PolicyRecord p = policy(s, PolicyType.PRODUCED);
		if (p == null)
		{
			return null;
		}
		return new Object[]{p.getProducedMode() == null ? ProducedMode.NONE : p.getProducedMode(), "policy:" + p.getId()};
	}

	/** Item policy beats account policy; the one edited last wins among equals. */
	private PolicyRecord policy(Src s, PolicyType type)
	{
		PolicyRecord item = null;
		PolicyRecord acct = null;
		for (PolicyRecord p : state.policies.values())
		{
			if (p.getType() != type || !accountMatches(p.getAccount(), s.account))
			{
				continue;
			}
			if (p.getApplyTo() != ApplyTo.FUTURE_AND_PAST && s.orderTime < p.getSince())
			{
				continue;
			}
			if (p.getItemId() == null)
			{
				acct = p;
			}
			else if (p.getItemId() == s.item)
			{
				item = p;
			}
		}
		return item != null ? item : acct;
	}

	private static boolean accountMatches(String policyAccount, String account)
	{
		return policyAccount == null || policyAccount.equals(account);
	}

	/** Newest matching standing rule with the given policy template. */
	private DecisionRecord rule(Src s, PolicyType type)
	{
		DecisionRecord best = null;
		for (DecisionRecord d : decisionIndex.entries().rules)
		{
			if (d.getRule().getPolicy() != type)
			{
				continue;
			}
			if (!accountMatches(d.getAccount(), s.account))
			{
				continue;
			}
			long since = d.getSince() != null ? d.getSince() : d.getMadeAt();
			if (d.getApplyTo() != ApplyTo.FUTURE_AND_PAST && s.orderTime < since)
			{
				continue;
			}
			Rule.Predicate w = d.getRule().getWhen();
			if (w != null)
			{
				if (!w.getItems().isEmpty() && !w.getItems().contains(s.item))
				{
					continue;
				}
				if (w.getBuy() != null && w.getBuy() != s.inflow)
				{
					continue;
				}
				if (w.getMinQty() != null && s.qty < w.getMinQty())
				{
					continue;
				}
				if (w.getMinGp() != null && (s.total == null || s.total < w.getMinGp()))
				{
					continue;
				}
				if (!w.getAccounts().isEmpty() && !w.getAccounts().contains(s.account))
				{
					continue;
				}
			}
			best = d;
		}
		return best;
	}

	boolean tradeUsable(String tradeId)
	{
		TradeRecord t = state.trades.get(tradeId);
		if (t != null && t.isGivenBack())
		{
			return false; // whatever a choice from before says
		}
		boolean usable = t == null || (!t.isExcluded() && !t.isDeleted());
		DecisionRecord last = decisionIndex.entries().tradeToggles.get(tradeId);
		if (last != null)
		{
			usable = last.getOp() == DecisionOp.INCLUDE_TRADE;
		}
		return usable;
	}
}
