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
import net.runelite.api.GrandExchangeOffer;
import net.runelite.api.GrandExchangeOfferState;
import net.runelite.api.events.GrandExchangeOfferChanged;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;

/**
 * This class stores information from a {@link GrandExchangeOfferChanged} event and is populated with
 * extra information such as ticksSinceFirstOffer and quantitySinceLastOffer based on previous offers
 * belonging to the same trade as it.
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
	 * Makes this snapshot continue the trade (GE order) of an earlier snapshot it replaces: it keeps the
	 * earlier snapshot's id, so the trade id is stable across fills, along with when the order started and the
	 * user edits made to it.
	 */
	public void inheritTradeIdentity(OfferEvent predecessor)
	{
		uuid = predecessor.getUuid();
		if (tradeStartedAt == null)
		{
			if (predecessor.getTradeStartedAt() != null)
			{
				tradeStartedAt = predecessor.getTradeStartedAt();
			}
			else
			{
				firstSeenAt = predecessor.getCreatedAt() == null ? null : predecessor.getCreatedAt().toEpochMilli();
			}
		}
		if (predecessor.getCurrentQuantityInTrade() > 0)
		{
			int first = predecessor.getTicksToFirstFill();
			//only elided when this snapshot's own ticks give the same answer, which they don't when it arrived at login
			ticksToFirstFillOverride = first == ticksSinceFirstOffer && !beforeLogin ? null : first;
		}
		note = predecessor.getNote();
		excluded = predecessor.excluded;
		modifiedAt = predecessor.getModifiedAt();
		source = predecessor.getSource();
		rev = predecessor.getRev();
	}

	/**
	 * Whether this snapshot can be a later snapshot of the same GE order as the given earlier one: fills never
	 * go backwards and the order's item, side and size don't change.
	 */
	public boolean canContinueTradeOf(OfferEvent earlier)
	{
		return earlier.getItemId() == itemId
			&& earlier.isBuy() == buy
			&& earlier.getTotalQuantityInTrade() == totalQuantityInTrade
			&& earlier.getCurrentQuantityInTrade() <= currentQuantityInTrade;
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
	 * @return post-tax gp value of all the items traded in this offer
	 */
	public long getTotalValue()
	{
		return getValueOf(currentQuantityInTrade);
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

	public long getTaxPaid() {
		return (getPreTaxPrice() - getPrice()) * currentQuantityInTrade;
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

	public static boolean isBuy(GrandExchangeOfferState state) {
		return state == GrandExchangeOfferState.BOUGHT
			|| state == GrandExchangeOfferState.CANCELLED_BUY
			|| state == GrandExchangeOfferState.BUYING;
	}

	/**
	 * when an offer is complete, two events are generated: a buying/selling event and a bought/sold event.
	 * this method identifies the redundant buying/selling event before the bought/sold event.
	 */
	public boolean isRedundantEventBeforeOfferCompletion()
	{
		return (state == GrandExchangeOfferState.BUYING || state == GrandExchangeOfferState.SELLING) && currentQuantityInTrade == totalQuantityInTrade;
	}

	/**
	 * A margin check is defined as an offer that is either a BOUGHT or SOLD offer and has a currentQuantityInTrade of 1. This
	 * resembles the typical margin check process wherein you buy an item (currentQuantityInTrade of 1) for a high press, and then
	 * sell that item (currentQuantityInTrade of 1), to figure out the optimal buying and selling prices.
	 *
	 * @return boolean value representing whether the offer is a margin check or not
	 */
	public boolean isMarginCheck()
	{
		return (state == GrandExchangeOfferState.BOUGHT || state == GrandExchangeOfferState.SOLD) && totalQuantityInTrade == 1
			&& ticksSinceFirstOffer <= 2;
	}

	/**
	 * We get an event for every empty slot on login and when a slot is cleared
	 *
	 * @return whether this OfferEvent was caused by an empty slot
	 */
	public boolean isCausedByEmptySlot()
	{
		return (itemId == 0 || state == GrandExchangeOfferState.EMPTY);
	}

	/**
	 * When we first place an offer for a slot we get an offer event that has a quantity traded of 0. This offer marks
	 * the tick the offer was placed. The reason we need to also check if it wasn't a complete offer is because you can
	 * cancel a buy or a sell, and provided you didn't buy or sell anything, the quantity in the offer can be 0, but its
	 * not the start of the offer.
	 *
	 * @return boolean value representing whether the offer is a start of a trade.
	 */
	public boolean isStartOfOffer()
	{
		return currentQuantityInTrade == 0 && !isComplete() && !isCausedByEmptySlot();
	}

	public OfferEvent clone()
	{
		OfferEvent copy = new OfferEvent(
				uuid,
				buy,
				itemId,
				currentQuantityInTrade,
				price,
				time,
				slot,
				state,
				tickArrivedAt,
				ticksSinceFirstOffer,
				totalQuantityInTrade,
				tradeStartedAt,
				beforeLogin,
				madeBy,
				itemName,
				listedPrice,
				spent,
				exactPreTaxPrice
		);
		copy.firstSeenAt = firstSeenAt;
		copy.ticksToFirstFillOverride = ticksToFirstFillOverride;
		copy.note = note;
		copy.excluded = excluded;
		copy.deleted = deleted;
		copy.modifiedAt = modifiedAt;
		copy.source = source;
		copy.rev = rev;
		return copy;
	}

	/**
	 * Same GE event: {@link #isDuplicate} plus the same arrival tick, ticks since the first offer and time. Lombok's
	 * {@code @Data} generates neither equals nor hashCode when one is hand-written, so {@link #hashCode} below must
	 * hash exactly these fields.
	 */
	@Override
	public boolean equals(Object other)
	{
		if (other == this)
		{
			return true;
		}

		if (!(other instanceof OfferEvent))
		{
			return false;
		}

		OfferEvent otherOffer = (OfferEvent) other;

		return state == otherOffer.state
			&& currentQuantityInTrade == otherOffer.currentQuantityInTrade
			&& slot == otherOffer.slot
			&& totalQuantityInTrade == otherOffer.totalQuantityInTrade
			&& itemId == otherOffer.itemId
			&& tickArrivedAt == otherOffer.tickArrivedAt
			&& ticksSinceFirstOffer == otherOffer.ticksSinceFirstOffer
			&& java.util.Objects.equals(time, otherOffer.time)
			&& comparedPrice() == otherOffer.comparedPrice();
	}

	@Override
	public int hashCode()
	{
		return java.util.Objects.hash(state, currentQuantityInTrade, slot, totalQuantityInTrade, itemId, tickArrivedAt,
			ticksSinceFirstOffer, time, comparedPrice());
	}

	/** The post-tax price equality compares; the raw price when the time (which decides the tax) is unknown. */
	private long comparedPrice()
	{
		return time == null ? price : getPrice();
	}

	/**
	 * This checks whether the given OfferEvent is a "duplicate" of this OfferEvent. Some fields such as
	 * tickArrivedAt are omitted because even if they are different, the given offer is still redundant due to all
	 * the other information being the same and should be screened out by screenOfferEvent in FlippingPlugin, where
	 * this method is used.
	 *
	 * @param other the OfferEvent being compared.
	 * @return whether or not the given offer event is redundant
	 */
	public boolean isDuplicate(OfferEvent other)
	{
		return state == other.getState()
			&& currentQuantityInTrade == other.getCurrentQuantityInTrade()
			&& slot == other.getSlot()
			&& totalQuantityInTrade == other.getTotalQuantityInTrade() && itemId == other.getItemId()
			&& getPrice() == other.getPrice();
	}

	public boolean isUpdateForCancelled(OfferEvent other) {
		return ((state == GrandExchangeOfferState.SELLING
				&& other.getState() == GrandExchangeOfferState.CANCELLED_SELL)
				|| (state == GrandExchangeOfferState.BUYING
				&& other.getState() == GrandExchangeOfferState.CANCELLED_BUY))
				&& slot == other.getSlot()
				&& totalQuantityInTrade == other.getTotalQuantityInTrade()
				&& itemId == other.getItemId()
				&& getPrice() == other.getPrice()
				&& currentQuantityInTrade != other.getCurrentQuantityInTrade()
				&& tickArrivedAt == (other.tickArrivedAt + 1);
	}

	public static OfferEvent fromGrandExchangeEvent(GrandExchangeOfferChanged event)
	{
		GrandExchangeOffer offer = event.getOffer();

		boolean isBuy = offer.getState() == GrandExchangeOfferState.BOUGHT
			|| offer.getState() == GrandExchangeOfferState.CANCELLED_BUY
			|| offer.getState() == GrandExchangeOfferState.BUYING;

		return new OfferEvent(
			UUID.randomUUID().toString(),
			isBuy,
			offer.getItemId(),
			offer.getQuantitySold(),
			offer.getQuantitySold() == 0 ? 0 : offer.getSpent() / offer.getQuantitySold(),
			Instant.now().truncatedTo(ChronoUnit.SECONDS),
			event.getSlot(),
			offer.getState(),
			0,
			0,
			offer.getTotalQuantity(),
			null,
			false,
			null,
			null,
			offer.getPrice(),
			offer.getSpent(),
			exactAveragePrice(offer.getSpent(), offer.getQuantitySold()));
	}

	/**
	 * Sets the ticks since the first offer event of the trade that this offer event belongs to. The ticks since first
	 * offer event is used to determine whether an offer event is a margin check or not.
	 *
	 * @param lastOfferForSlot the last offer event for the slot this offer event belongs to
	 */
	public void setTicksSinceFirstOffer(OfferEvent lastOfferForSlot)
	{
		int tickDiffFromLastOffer = Math.abs(tickArrivedAt - lastOfferForSlot.getTickArrivedAt());
		ticksSinceFirstOffer = tickDiffFromLastOffer + lastOfferForSlot.getTicksSinceFirstOffer();
	}

	public String prettyRepr() {
		return String.format("slot=%d, buy=%b, itemId=%d, state=%s, tq=%d",slot, buy, itemId, state, totalQuantityInTrade);
	}

	public static OfferEvent dummyOffer(boolean buyState, boolean marginCheck, long price, int id, String itemName) {
		return new OfferEvent(
				UUID.randomUUID().toString(),
				buyState,
				id,
				0,
				price,
				Instant.now(),
				-1,
				buyState ? GrandExchangeOfferState.BOUGHT : GrandExchangeOfferState.SOLD,
				1,
				marginCheck? 1 : 10,
				1,
				null,
				false,
				"",
				itemName,
				0,
				0,
				null);
	}
}

