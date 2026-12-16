package com.flippingutilities.v2.live;

import lombok.Value;

/** One of your trades of an item, reduced to what charts need (a dot at time / average unit price). */
@Value
public class Fill
{
	long atMs;
	long unitPrice;
	long qty;
	boolean buy;
}
