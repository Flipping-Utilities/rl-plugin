package com.flippingutilities.v2.model;

import java.util.List;
import lombok.Builder;
import lombok.Singular;
import lombok.Value;

/**
 * A setting the matcher reads ({@code k = "pol"}), for an account (itemId null) or one item of it. An upsert, last
 * line wins; deleting it is {@code deleted}. Effective for data whose order time is at or after {@code since}
 * ({@code applyTo = future}), or for everything via a previewed recalculation ({@code future+past}).
 * <p>
 * Precedence for one fill: per-trade decision &gt; rule (newest first) &gt; item policy &gt; account policy &gt;
 * built-in default (pool flip, sells consume [flip], produced mode none, not consumed).
 */
@Value
@Builder(toBuilder = true)
public class PolicyRecord implements LedgerRecord
{
	String id;
	String account;
	/** Null = account-wide. */
	Integer itemId;
	PolicyType type;
	/** produced. */
	ProducedMode producedMode;
	/** pool. */
	Pool pool;
	/** sell: pools a sell consumes, in order. */
	@Singular("addPool")
	List<Pool> pools;
	/**
	 * merch_next: units of the next sells that consume merch first. Units already used are counted from the
	 * transactions with provenance {@code policy:<id>}, so replays are deterministic.
	 */
	Long count;
	long since;
	ApplyTo applyTo;
	boolean deleted;
	Long modifiedAt;
	String extra;

	@Override
	public String kind()
	{
		return Kinds.POLICY;
	}
}
