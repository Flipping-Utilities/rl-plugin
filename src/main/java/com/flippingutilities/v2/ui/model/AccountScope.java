package com.flippingutilities.v2.ui.model;

import lombok.Value;

/** Which account(s) a view covers: one account by hash, or all of them (per-account attribution on rows). */
@Value
public class AccountScope
{
	public static final AccountScope ALL = new AccountScope(null);

	/** Account hash, null for "All accounts". */
	String accountId;

	public static AccountScope of(String accountId)
	{
		return accountId == null ? ALL : new AccountScope(accountId);
	}

	public boolean isAll()
	{
		return accountId == null;
	}

	public boolean covers(String account)
	{
		return accountId == null || accountId.equals(account);
	}
}
