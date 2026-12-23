/*
 * Copyright (c) 2020, Belieal <https://github.com/Belieal>
 * All rights reserved.
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions are met:
 *
 * 1. Redistributions of source code must retain the above copyright notice, this
 *    list of conditions and the following disclaimer.
 *
 * 2. Redistributions in binary form must reproduce the above copyright notice,
 *    this list of conditions and the following disclaimer in the documentation
 *    and/or other materials provided with the distribution.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
 * AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
 * IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
 * DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE
 * FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
 * DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR
 * SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER
 * CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY,
 * OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
 * OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */

package com.flippingutilities.model;


import com.flippingutilities.utilities.Constants;
import com.flippingutilities.utilities.GeTax;
import com.google.gson.annotations.SerializedName;
import lombok.Data;
import lombok.Getter;
import lombok.NoArgsConstructor;
import net.runelite.api.GrandExchangeOfferState;
import net.runelite.api.events.GrandExchangeOfferChanged;

import java.time.Instant;

/**
 * A GE order in a 1.x file, as its last snapshot left it. 1.x made one of each {@code GrandExchangeOfferChanged}.
 */
@Data
@NoArgsConstructor
public class OfferEvent
{
	/** {@link #getTicksToFirstFill()} when the first fill wasn't observed live (it happened while logged out). */
	public static final int UNKNOWN_TICKS = Integer.MAX_VALUE;

	@Getter
	private String uuid;
	@SerializedName("b")
	private boolean buy;
	@SerializedName("id")
	private int itemId;
	@SerializedName("cQIT")
	private int currentQuantityInTrade;
	@SerializedName("p")
	private long price;
	@SerializedName("t")
	private Instant time;
	@SerializedName("s")
	private int slot;
	@SerializedName("st")
	private GrandExchangeOfferState state;
	@SerializedName("tAA")
	private int tickArrivedAt;

	//this isn't TRULY ticksSinceFirstOffer as the ticks don't constantly increase. This is only relevant within a
	//short time frame (before the tick counter resets). As such, it should only be used to compare two events
	//very close to each other, such as the whether an offer is a margin check.
	@SerializedName("tSFO")
	private int ticksSinceFirstOffer;
	@SerializedName("tQIT")
	private int totalQuantityInTrade;
	private Instant tradeStartedAt;
	private boolean beforeLogin;
	/**
	 * a offer always belongs to a flipping item. Every flipping item was flipped by an account and only one account and
	 * has a flipped by attribute. So, the reason this attribute is here is because during the process of creating
	 * the account wide trade list, we merge flipping items flipped by several different accounts into one. Thus, in that
	 * case, a flipping item would have been flipped by multiple accounts so each offer needs to be marked to
	 * differentiate offer. This functionality is currently only used in getFlips as, when getting the flips for the
	 * account wide list, you don't want to match offers from different accounts!
	 */
	private transient String madeBy;

	//Used in theGeHistoryTabOfferPanel and RecipeFlipPanel
	private transient String itemName;
	//used in the live slot view to show what price something was listed at
	private transient long listedPrice;
	private transient long spent;
	/**
	 * Exact average pre-tax price per item. {@link #price} is the truncated average, which drops the
	 * fraction when an offer fills at several prices (3 @ 4gp + 2 @ 5gp is 4.4gp, not 4gp). Only set when
	 * the average has a fraction, so it is null for whole-gp averages and for offers saved before it existed.
	 * Stored per item rather than as a total so it stays correct when a partial offer reduces the quantity.
	 */
	@SerializedName("pE")
	private Double exactPreTaxPrice;

	/*
	 * Fields below were added for syncing trades with osrs.cloud (prices.osrs.cloud docs/player-sync.md, the trade
	 * record; see sync.TradeMapper). They are all
	 * nullable so that old files load unchanged and so that offers which never had them set don't grow the
	 * saved json (gson skips null fields).
	 */

	/**
	 * Epoch ms of when this offer's GE order was first seen, used as the trade's createdAt when
	 * {@link #tradeStartedAt} isn't known. Carried over from the earlier snapshots of the same order.
	 */
	@SerializedName("cA")
	private Long firstSeenAt;
	/**
	 * Ticks between the order being placed and its first fill. Only stored when it differs from
	 * {@link #ticksSinceFirstOffer} (i.e. when this snapshot replaced an earlier snapshot that had already filled).
	 */
	@SerializedName("tTFF")
	private Integer ticksToFirstFillOverride;
	/** User note, editable on the site. */
	@SerializedName("n")
	private String note;
	/** When true, the trade is ignored by the flip algorithms. Null means false. */
	@SerializedName("x")
	@lombok.Getter(lombok.AccessLevel.NONE)
	@lombok.Setter(lombok.AccessLevel.NONE)
	private Boolean excluded;
	/**
	 * Tombstone flag. Deleted offers are never kept in a {@link HistoryManager}; this is only set on the copies kept
	 * in an account's sync outbox until the deletion has been pushed. Null means false.
	 */
	@SerializedName("del")
	@lombok.Getter(lombok.AccessLevel.NONE)
	@lombok.Setter(lombok.AccessLevel.NONE)
	private Boolean deleted;
	/** Epoch ms (client wall clock) of the last user edit (note/excluded/deleted). Drives last-writer-wins. */
	@SerializedName("mA")
	private Long modifiedAt;
	/** "site" or "import" for trades that did not come from this plugin's GE events. Null means "plugin". */
	@SerializedName("src")
	private String source;
	/** Server revision of the trade the last time it was pushed or pulled. */
	@SerializedName("r")
	private Long rev;

	/**
	 * Kept for the many callers that predate the sync fields; the sync fields start out unset.
	 */
	public OfferEvent(String uuid, boolean buy, int itemId, int currentQuantityInTrade, long price, Instant time,
					  int slot, GrandExchangeOfferState state, int tickArrivedAt, int ticksSinceFirstOffer,
					  int totalQuantityInTrade, Instant tradeStartedAt, boolean beforeLogin, String madeBy,
					  String itemName, long listedPrice, long spent, Double exactPreTaxPrice)
	{
		this.uuid = uuid;
		this.buy = buy;
		this.itemId = itemId;
		this.currentQuantityInTrade = currentQuantityInTrade;
		this.price = price;
		this.time = time;
		this.slot = slot;
		this.state = state;
		this.tickArrivedAt = tickArrivedAt;
		this.ticksSinceFirstOffer = ticksSinceFirstOffer;
		this.totalQuantityInTrade = totalQuantityInTrade;
		this.tradeStartedAt = tradeStartedAt;
		this.beforeLogin = beforeLogin;
		this.madeBy = madeBy;
		this.itemName = itemName;
		this.listedPrice = listedPrice;
		this.spent = spent;
		this.exactPreTaxPrice = exactPreTaxPrice;
	}

	public boolean isExcluded()
	{
		return Boolean.TRUE.equals(excluded);
	}

	public void setExcluded(boolean excluded)
	{
		this.excluded = excluded ? Boolean.TRUE : null;
	}

	public boolean isDeleted()
	{
		return Boolean.TRUE.equals(deleted);
	}

	public void setDeleted(boolean deleted)
	{
		this.deleted = deleted ? Boolean.TRUE : null;
	}

	/**
	 * @return when the GE order was placed if the plugin saw it, otherwise when it was first seen.
	 */
	public Instant getCreatedAt()
	{
		if (tradeStartedAt != null)
		{
			return tradeStartedAt;
		}
		if (firstSeenAt != null)
		{
			return Instant.ofEpochMilli(firstSeenAt);
		}
		return time;
	}

	/**
	 * @return ticks between the order being placed and its first fill. For orders whose first fill completed them
	 * (such as margin checks) this is the same as {@link #ticksSinceFirstOffer}. {@link #UNKNOWN_TICKS} when the
	 * first fill happened while logged out.
	 */
	public int getTicksToFirstFill()
	{
		if (ticksToFirstFillOverride != null)
		{
			return ticksToFirstFillOverride;
		}
		//a first fill that arrived at login happened while logged out: its tick count spans two sessions
		return beforeLogin ? UNKNOWN_TICKS : ticksSinceFirstOffer;
	}

	/**
	 * @return exact total gp exchanged for the filled items before tax. {@link #price} is truncated when an
	 * offer fills at several prices, so the exact average is used when it is known.
	 */
	public long getExactSpent()
	{
		if (exactPreTaxPrice == null)
		{
			return price * currentQuantityInTrade;
		}
		return Math.round(exactPreTaxPrice * currentQuantityInTrade);
	}

	/**
	 * @return the exact average price per item if the average isn't a whole number of gp, otherwise null.
	 */
	public static Double exactAveragePrice(long total, long quantity)
	{
		if (quantity == 0 || total % quantity == 0)
		{
			return null;
		}
		return (double) total / quantity;
	}

	/**
	 * @return exact average pre-tax price per item, falling back to the whole-gp price
	 */
	public double getExactPreTaxPrice()
	{
		return exactPreTaxPrice != null ? exactPreTaxPrice : price;
	}

	/**
	 * @return exact average post-tax price per item. The tax is taken from the whole-gp price, as the GE
	 * applies it per item and the individual fill prices aren't known.
	 */
	public double getExactPrice()
	{
		return getExactPreTaxPrice() - getTaxPaidPerItem();
	}

	/**
	 * @return post-tax gp value of the given number of items from this offer, using the exact average price
	 */
	public long getValueOf(long quantity)
	{
		if (exactPreTaxPrice == null)
		{
			return quantity * getPrice();
		}
		return Math.round(getExactPrice() * quantity);
	}

	/**
	 * @return post tax values
	 */
	public long getPrice() {
		final long t = time.getEpochSecond();
		if (buy || t < Constants.GE_TAX_START || Constants.TAX_EXEMPT_ITEMS.contains(itemId) ||
			(t >= Constants.GE_TAX_INCREASED && Constants.NEW_TAX_EXEMPT_ITEMS.contains(itemId))) {
			return price;
		}
		// if this occurred prior to the tax rate increasing, use the old rate
		if (t < Constants.GE_TAX_INCREASED) {
			return GeTax.getOldPostTaxPrice(price);
		}
		return GeTax.getPostTaxPrice(price);
	}

	public long getPreTaxPrice() {
		return price;
	}

	public long getTaxPaidPerItem() {
		return getPreTaxPrice() - getPrice();
	}

	/**
	 * Returns a boolean representing that the offer is a complete offer. A complete offer signifies
	 * the end of that trade, thus the end of the slot's history. The HistoryManager uses this to decide when
	 * to clear the history for a slot.
	 *
	 * @return boolean value representing that the offer is a complete offer
	 */
	public boolean isComplete()
	{
		return isComplete(state);
	}

	public boolean isCancelled()
	{
		return state == GrandExchangeOfferState.CANCELLED_BUY || state == GrandExchangeOfferState.CANCELLED_SELL;
	}

	public static boolean isComplete(GrandExchangeOfferState state) {
		return
			state == GrandExchangeOfferState.BOUGHT ||
				state == GrandExchangeOfferState.SOLD ||
				state == GrandExchangeOfferState.CANCELLED_BUY ||
				state == GrandExchangeOfferState.CANCELLED_SELL;
	}
}

