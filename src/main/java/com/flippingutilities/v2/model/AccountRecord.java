package com.flippingutilities.v2.model;

import java.util.List;
import lombok.Builder;
import lombok.Singular;
import lombok.Value;

/**
 * An account ({@code k = "acct"}), keyed by the account hash (unsigned decimal of {@code Client.getAccountHash()}),
 * with its display names over time (the UI shows the latest, older ones in a tooltip). Lives in account.json.
 */
@Value
@Builder(toBuilder = true)
public class AccountRecord implements LedgerRecord
{
	String id;
	/** "osrs", "osrs-hc" or "rs3"; null = osrs. */
	String game;
	/** Display names in the order they were seen. */
	@Singular("name")
	List<NameSince> names;
	/** Group id (one group per account), null when none. */
	String group;
	/**
	 * Hybrid migration freeze cutover ({@code fz}, added after M1): outflows ordered before it keep their v1 result
	 * ({@code m: legacy} transactions) and are never re-matched. Null = no freeze.
	 */
	Long frozenBefore;
	Long modifiedAt;
	String extra;

	@Override
	public String kind()
	{
		return Kinds.ACCOUNT;
	}

	public String currentName()
	{
		return names.isEmpty() ? null : names.get(names.size() - 1).getName();
	}

	/** A display name and when it was first seen. Encoded as {@code [name, since]}. */
	@Value
	public static class NameSince
	{
		String name;
		long since;
	}
}
