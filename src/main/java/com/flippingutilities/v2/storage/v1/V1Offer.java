package com.flippingutilities.v2.storage.v1;

/**
 * One persisted v1 {@code OfferEvent} as found in an account file, read field by field so every plugin version's
 * shape loads (missing fields stay null/0). Times are epoch ms whatever their encoding.
 */
public final class V1Offer
{
	public String uuid;
	public boolean buy;
	public int itemId;
	/** cQIT: filled quantity. */
	public long filled;
	/** p: truncated average price per unit (before tax). */
	public long price;
	/** pE: exact average price when it has a fraction (2.0-era files only). */
	public Double exactPrice;
	/** t: last update (the snapshot's time). */
	public Long time;
	/** s: slot 0-7, -1 for GE-history imports. */
	public int slot = -1;
	/** st: GrandExchangeOfferState name. */
	public String state;
	/** tAA: tick of arrival (-1 for GE-history imports). */
	public int tickArrivedAt;
	public int ticksSinceFirstOffer;
	/** tQIT: total quantity of the order. */
	public long total;
	public Long tradeStartedAt;
	public boolean beforeLogin;
	/** cA: first seen (ms), when tradeStartedAt is unknown. */
	public Long firstSeenAt;
	public Integer ticksToFirstFillOverride;
	public String note;
	public Boolean excluded;
	public Boolean deleted;
	public Long modifiedAt;
	public String source;
	public Long rev;
	/** Which timestamp encodings this offer used (for the report). */
	public int encodings;

	public static final int ENC_MILLIS = 1;
	public static final int ENC_OBJECT = 2;
	public static final int ENC_ISO = 4;

	public boolean isComplete()
	{
		return "BOUGHT".equals(state) || "SOLD".equals(state) || "CANCELLED_BUY".equals(state)
			|| "CANCELLED_SELL".equals(state);
	}

	public boolean isActive()
	{
		return "BUYING".equals(state) || "SELLING".equals(state);
	}

	public boolean isGeHistoryImport()
	{
		return slot < 0 && tickArrivedAt == -1;
	}

	/** Exact spent when known: {@code round(pE × filled)}, else {@code p × filled} (an estimate if filled > 1). */
	public long spent()
	{
		if (exactPrice != null)
		{
			return Math.round(exactPrice * filled);
		}
		return price * filled;
	}

	/** True when {@link #spent} comes from a floored average over several units (v1 lost the exact total). */
	public boolean spentIsEstimate()
	{
		return exactPrice == null && filled > 1;
	}

	/** When the order was placed if known, else first seen, else the snapshot time (never after it). */
	public long createdAt()
	{
		long t = time == null ? 0 : time;
		Long c = tradeStartedAt != null ? tradeStartedAt : firstSeenAt;
		return c == null ? t : Math.min(c, t);
	}

	/** Mirrors {@code OfferEvent.getTicksToFirstFill}: null when unknown. */
	public Integer ticksToFirstFill()
	{
		if (filled <= 0)
		{
			return null;
		}
		if (ticksToFirstFillOverride != null)
		{
			return ticksToFirstFillOverride == Integer.MAX_VALUE ? null : ticksToFirstFillOverride;
		}
		if (beforeLogin || ticksSinceFirstOffer == Integer.MAX_VALUE || ticksSinceFirstOffer < 0)
		{
			return null;
		}
		return ticksSinceFirstOffer;
	}
}
