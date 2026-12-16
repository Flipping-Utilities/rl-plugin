package com.flippingutilities.v2.model;

import java.util.List;
import lombok.Builder;
import lombok.Singular;
import lombok.Value;

/**
 * An account group ({@code k = "grp"}): member accounts share lots, so a buy on one account can fund a sale on
 * another; the selling account claims the profit. One group per account. Membership applies to the whole history:
 * changing it is a previewed recalculation, never an incremental edit.
 */
@Value
@Builder(toBuilder = true)
public class GroupRecord implements LedgerRecord
{
	String id;
	String name;
	@Singular("member")
	List<String> members;
	boolean deleted;
	Long modifiedAt;
	String extra;

	@Override
	public String kind()
	{
		return Kinds.GROUP;
	}
}
