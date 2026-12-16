package com.flippingutilities.flips;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * A flip in the normalized form shared with the site (see {@link FlipCalculator} for the exact semantics).
 * All money is whole gp: buyTotal and sellTotal are before tax, profit = sellTotal - tax - buyTotal.
 */
@Data
@AllArgsConstructor
@NoArgsConstructor
public class ComputedFlip
{
	private String accountId;
	private int itemId;
	private long qty;
	private long buyTotal;
	private long sellTotal;
	private long tax;
	private long profit;
	/** Epoch ms; null when the algorithm doesn't track it (legacy). */
	private Long openedAt;
	/** Epoch ms of the sell trade's updatedAt. */
	private long closedAt;
	private boolean marginCheck;
}
