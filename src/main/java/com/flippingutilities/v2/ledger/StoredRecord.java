package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.LedgerRecord;
import lombok.Value;

/**
 * One journal line as the engine hands it to a {@link LedgerStore} and gets it back.
 * <ul>
 *   <li>{@code position}: strictly increasing per account in arrival (append) order, stable across restarts. Gaps are
 *   allowed (e.g. {@code month << 32 | line}). The engine never interprets it beyond ordering and comparing it with
 *   {@link DerivedState#getPosition()}. On append the engine passes {@code 0}; the store assigns it.</li>
 *   <li>{@code arrivedAt}: wall-clock epoch ms when the line was appended. Late-data rules and month partitioning use it.</li>
 *   <li>{@code items}: the item ids this line concerns, set by the engine so the store can build its per-item index
 *   (trades/fills/movements: their item; a transaction: the items of its legs; a void: its transaction's items; a
 *   decision: its target's item). Empty = account-wide (policies, account-wide decisions).</li>
 * </ul>
 */
@Value
public class StoredRecord
{
	long position;
	long arrivedAt;
	int[] items;
	LedgerRecord record;

	public static StoredRecord of(long arrivedAt, int[] items, LedgerRecord record)
	{
		return new StoredRecord(0, arrivedAt, items, record);
	}

	public StoredRecord withPosition(long position)
	{
		return new StoredRecord(position, arrivedAt, items, record);
	}

	public boolean concerns(int itemId)
	{
		for (int i : items)
		{
			if (i == itemId)
			{
				return true;
			}
		}
		return false;
	}
}
