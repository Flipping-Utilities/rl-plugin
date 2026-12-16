package com.flippingutilities.v2.ui.model;

/**
 * Holding types and where "Move to…" can send a holding. FLIP / INVEST / KEPT are the pools flip / merch / personal
 * (never named that in the UI); USED counts the cost as an expense and ends the holding.
 */
public enum MoveTarget
{
	FLIP("flip", "Flip stock", "trade it"),
	INVEST("invest", "Investments", "hold long term"),
	KEPT("kept", "Kept", "I use it"),
	USED("used", "Used up", "counts as expense");

	public final String tag;
	public final String label;
	public final String hint;

	MoveTarget(String tag, String label, String hint)
	{
		this.tag = tag;
		this.label = label;
		this.hint = hint;
	}
}
