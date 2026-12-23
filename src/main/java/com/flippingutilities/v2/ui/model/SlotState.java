package com.flippingutilities.v2.ui.model;

import com.flippingutilities.v2.live.SlotView;

/** One state per GE slot, as {@link SlotView.State} has them. {@code SlotLook} says how each looks. */
public enum SlotState
{
	EMPTY,
	/** Between the two wiki prices. */
	COMPETITIVE,
	/** Past both wiki prices: a buy above them, a sell below them. */
	OVERCUT,
	/** The wiki price moved past your offer. */
	OUTBID,
	/** No fill for a while. */
	IDLE,
	/** Bought / sold / cancelled, waiting to be collected. */
	DONE,
	/** Active, no wiki price to judge it. */
	UNKNOWN;

	public static SlotState of(SlotView.State s)
	{
		switch (s)
		{
			case EMPTY:
				return EMPTY;
			case COMPETITIVE:
				return COMPETITIVE;
			case OVERCUT:
				return OVERCUT;
			case OUTBID:
				return OUTBID;
			case IDLE:
				return IDLE;
			case DONE:
				return DONE;
			default:
				return UNKNOWN;
		}
	}
}
