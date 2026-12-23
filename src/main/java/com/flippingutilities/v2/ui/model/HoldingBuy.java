package com.flippingutilities.v2.ui.model;

import lombok.Value;

/** What is left of one buy: "11 Nov, 4 at 26.1M". */
@Value
public class HoldingBuy
{
	long qty;
	long atMs;
	/** Null when it isn't known. */
	Long unitCost;
}
