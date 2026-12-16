package com.flippingutilities.flips;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Units sold with no earlier buy to fund them (fifo_v2): their cost is unknown, so they are reported instead of
 * being counted as profit. revenue is the pre-tax share of the sell trade's spent.
 */
@Data
@AllArgsConstructor
@NoArgsConstructor
public class UnmatchedSale
{
	private String accountId;
	private int itemId;
	private long qty;
	private long revenue;
	/** Epoch ms of the sell trade's updatedAt. Not part of the fixture output. */
	private transient long closedAt;
}
