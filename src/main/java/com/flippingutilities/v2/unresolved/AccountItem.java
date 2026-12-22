package com.flippingutilities.v2.unresolved;

import lombok.Value;

/**
 * One item on one account: the unit the detectors scan, the signatures compare and engine checks depend on. Ordered by
 * account, then item.
 */
@Value
final class AccountItem implements Comparable<AccountItem>
{
	String account;
	int item;

	static AccountItem of(String account, int item)
	{
		return new AccountItem(account, item);
	}

	@Override
	public int compareTo(AccountItem o)
	{
		int c = account.compareTo(o.account);
		return c != 0 ? c : Integer.compare(item, o.item);
	}

	@Override
	public String toString()
	{
		return account + "|" + item;
	}
}
