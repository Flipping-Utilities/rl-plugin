package com.flippingutilities.v2.live;

import lombok.Builder;
import lombok.Value;

/**
 * One GE slot as the live loop sees it. Time-dependent parts (idle) are derived at render time from
 * {@link #lastActivityAt}, so a snapshot stays valid between recomputes.
 */
@Value
@Builder(toBuilder = true)
public class SlotView
{
	public enum Phase
	{
		EMPTY,
		ACTIVE,
		/** Bought / sold / cancelled, waiting to be collected. */
		DONE
	}

	public enum Competition
	{
		/** Between the two wiki prices, or on one of them. */
		COMPETITIVE,
		/** Past both: a buy above them, a sell below them. */
		OVERCUT,
		/** The wiki price moved past your offer. */
		OUTBID,
		/** No wiki price to compare with. */
		UNKNOWN
	}

	/** What the slot shows: one state per slot, each with its own shape (colour-blind safe). */
	public enum State
	{
		EMPTY,
		COMPETITIVE,
		OVERCUT,
		OUTBID,
		IDLE,
		DONE,
		/** Active but no wiki price to judge it. */
		UNKNOWN
	}

	int index;
	int itemId;
	String itemName;
	boolean buy;
	Phase phase;
	long listedPrice;
	long filledQty;
	long totalQty;
	/** Epoch ms of the slot's last fill or change, or null when it happened while logged out (unknown time). */
	Long lastActivityAt;

	Competition competition;
	/** The wiki price your offer is compared with (instant-sell for buys, instant-buy for sells), 0 when unknown. */
	long marketPrice;
	/** Epoch seconds of {@link #marketPrice}, 0 when unknown. */
	long marketPriceTime;
	/** How far past your offer the market is (gp, positive), when outbid. */
	long outbidBy;
	/** The undercut price a re-price would set (wiki price -/+ the undercut setting), or null. */
	Long repricePrice;
	/** Profit after tax if the offer fills completely, for a finished one of what it traded; null when it can't be known. */
	Long profitIfFilled;
	/** For a buy: the wiki price {@link #profitIfFilled} resells at, or null. */
	Long resalePrice;
	/** Short reason when {@link #profitIfFilled} is null ("missing buy", "cost unknown", "no wiki price"); null when nothing traded. */
	String profitUnknownReason;

	public static SlotView empty(int index)
	{
		return SlotView.builder().index(index).phase(Phase.EMPTY).competition(Competition.UNKNOWN).build();
	}

	/** The slot state at {@code nowMs}. Priority: done, outbid, idle, then how the price stands. */
	public State state(long nowMs, long idleAfterMs)
	{
		switch (phase)
		{
			case EMPTY:
				return State.EMPTY;
			case DONE:
				return State.DONE;
			default:
				break;
		}
		if (competition == Competition.OUTBID)
		{
			return State.OUTBID;
		}
		if (isIdle(nowMs, idleAfterMs))
		{
			return State.IDLE;
		}
		return competition == Competition.COMPETITIVE ? State.COMPETITIVE : competition == Competition.OVERCUT ? State.OVERCUT : State.UNKNOWN;
	}

	public boolean isIdle(long nowMs, long idleAfterMs)
	{
		return phase == Phase.ACTIVE && lastActivityAt != null && idleAfterMs > 0 && nowMs - lastActivityAt >= idleAfterMs;
	}

	/** Millis since the last fill/change, or null when unknown. */
	public Long sinceLastActivity(long nowMs)
	{
		return lastActivityAt == null ? null : Math.max(0, nowMs - lastActivityAt);
	}
}
