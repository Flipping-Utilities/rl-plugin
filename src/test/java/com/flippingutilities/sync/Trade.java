package com.flippingutilities.sync;

import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * A trade (one GE order) in the shape of the osrs.cloud sync v1 contract (prices.osrs.cloud docs/player-sync.md, "Trade
 * record"): the input of the 1.x flip algorithms, so that the plugin and the site compute 1.x flips from the same facts.
 * Sync v1 itself is gone (2.0 syncs its ledger over v2); this goes with the 1.x flip code.
 */
@Data
@NoArgsConstructor
public class Trade
{
	public static final String ACTIVE = "ACTIVE";
	public static final String COMPLETE = "COMPLETE";
	public static final String CANCELLED = "CANCELLED";

	public static final String SOURCE_PLUGIN = "plugin";
	public static final String SOURCE_SITE = "site";

	/** Contract margin check: a 1-unit order that filled within this many ticks of being placed. */
	public static final int MARGIN_CHECK_MAX_TICKS = 2;

	private String id;
	private String accountId;
	private String game;
	private int itemId;
	private boolean isBuy;
	private Integer slot;
	private Long offerPrice;
	private long totalQty;
	private long filledQty;
	/** Total gp exchanged for the filled units, before tax. */
	private long spent;
	private String state;
	private long createdAt;
	private long updatedAt;
	private Integer ticksToFirstFill;
	private String source;
	private String note;
	private boolean excluded;
	private boolean deleted;
	private Long modifiedAt;
	private Long rev;

	public boolean isTerminal()
	{
		return COMPLETE.equals(state) || CANCELLED.equals(state);
	}

	/**
	 * A completed 1-unit order that filled within {@link #MARGIN_CHECK_MAX_TICKS} ticks. This matches
	 * {@code OfferEvent.isMarginCheck()}: a BOUGHT/SOLD offer with a total quantity of 1 (a completed order's total
	 * quantity is its filled quantity) and ticksSinceFirstOffer <= 2.
	 */
	public boolean isMarginCheck()
	{
		return COMPLETE.equals(state) && filledQty == 1 && ticksToFirstFill != null
			&& ticksToFirstFill <= MARGIN_CHECK_MAX_TICKS;
	}

	public Trade copy()
	{
		Trade t = new Trade();
		t.id = id;
		t.accountId = accountId;
		t.game = game;
		t.itemId = itemId;
		t.isBuy = isBuy;
		t.slot = slot;
		t.offerPrice = offerPrice;
		t.totalQty = totalQty;
		t.filledQty = filledQty;
		t.spent = spent;
		t.state = state;
		t.createdAt = createdAt;
		t.updatedAt = updatedAt;
		t.ticksToFirstFill = ticksToFirstFill;
		t.source = source;
		t.note = note;
		t.excluded = excluded;
		t.deleted = deleted;
		t.modifiedAt = modifiedAt;
		t.rev = rev;
		return t;
	}
}
