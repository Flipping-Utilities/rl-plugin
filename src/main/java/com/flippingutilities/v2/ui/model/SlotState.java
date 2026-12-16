package com.flippingutilities.v2.ui.model;

/**
 * One state per GE slot, each drawn with its own shape so colour is never the only cue. Mirrors
 * {@code v2.live.SlotView.State} (W11).
 */
public enum SlotState
{
	EMPTY,
	/** At or better than the wiki price on your side: check mark. */
	COMPETITIVE,
	/** The wiki price moved past your offer: down triangle. */
	OUTBID,
	/** No fill for a while: pause bars. */
	IDLE,
	/** Bought / sold / cancelled, waiting to be collected: filled dot. */
	DONE,
	/** Active, no wiki price to judge it: hollow dot. */
	UNKNOWN
}
