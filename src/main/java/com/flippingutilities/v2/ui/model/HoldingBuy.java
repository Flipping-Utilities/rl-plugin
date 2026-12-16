package com.flippingutilities.v2.ui.model;

import lombok.Value;

/** One buy behind a holding ("flip 2 · 4 Nov · 1.83M ea"). */
@Value
public class HoldingBuy
{
	HistoryKind kind;
	long qty;
	long atMs;
	long unitCost;
}
