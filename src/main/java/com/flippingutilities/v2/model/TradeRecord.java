package com.flippingutilities.v2.model;

import lombok.Builder;
import lombok.Value;

/**
 * One GE order ({@code k = "t"}): an upsert, the last line for an id wins. The same facts as the sync contract's
 * trade. {@code filledQty}/{@code spent} are cumulative and never decrease; fill records carry the deltas.
 * A trade line is written with every fill flush, so every journal file holding a fill also holds its trade.
 */
@Value
@Builder(toBuilder = true)
public class TradeRecord implements LedgerRecord
{
	/** Stable trade id (OfferEvent uuid, kept across fills, restarts and cancels). */
	String id;
	/** Account hash; null inside an account's own journal (implied by the folder). */
	String account;
	int itemId;
	boolean buy;
	Integer slot;
	/** Listed (offer) price per unit, persisted from 2.0 on; null when unknown. */
	Long offerPrice;
	long totalQty;
	long filledQty;
	/** Total gp exchanged for the filled units, before tax. */
	long spent;
	TradeState state;
	long createdAt;
	long updatedAt;
	Integer ticksToFirstFill;
	/** "plugin", "site" or "import". */
	String source;
	String note;
	boolean excluded;
	boolean deleted;
	/** Pool tag for this trade's units (null = the account/item default). */
	Pool pool;
	Long modifiedAt;
	/**
	 * This record is a second copy of that trade: two PCs recorded the same order, and its units are in that one. Set together with
	 * {@link #deleted}, and like a mark it goes by {@link #modifiedAt}.
	 */
	String sameAs;
	String extra;

	/** In {@code extra}, of a deleted trade, when: it left the account with its 1.x file, and another one can have it ({@code gb}). */
	static final String GIVEN_BACK = "gb";
	/** In {@code extra}: {@link #modifiedAt}, when that says that the account took the trade again. Nobody edited it then. */
	static final String TAKEN = "ta";

	/** The account gave it back: it isn't this one's, and nothing the player says here brings it back. */
	public boolean isGivenBack()
	{
		return deleted && extra != null && extra.contains("\"" + GIVEN_BACK + "\":");
	}

	public TradeRecord givenBack(long at)
	{
		return toBuilder().deleted(true).sameAs(null).modifiedAt(at).extra(noted(extra, GIVEN_BACK, at)).build();
	}

	/** The account gave it back once, whether it has it again or not: it had it from a 1.x file it took over. */
	public boolean wasGivenBack()
	{
		return extra != null && (extra.contains("\"" + GIVEN_BACK + "\":") || extra.contains("\"" + TAKEN + "\":"));
	}

	/** The account has it (again). */
	public TradeRecord taken(long at)
	{
		return toBuilder().deleted(false).sameAs(null).modifiedAt(at).extra(noted(extra, TAKEN, at)).build();
	}

	/** What the file it came with says of it, before it was given back. */
	public TradeRecord asBefore()
	{
		return notGivenBack().toBuilder().deleted(false).modifiedAt(null).build();
	}

	/** Its last change is that the account took it again, with its 1.x file. */
	public boolean isTaken()
	{
		return isTaken(extra, modifiedAt);
	}

	public TradeRecord notGivenBack()
	{
		return extra == null || !extra.contains("\"" + GIVEN_BACK + "\":") ? this : toBuilder().extra(noted(extra, null, 0)).build();
	}

	static boolean isTaken(String extra, Long modifiedAt)
	{
		return modifiedAt != null && extra != null && extra.contains("\"" + TAKEN + "\":")
			&& new com.google.gson.JsonParser().parse(extra).getAsJsonObject().get(TAKEN).getAsLong() == modifiedAt;
	}

	/** {@code extra} with one of the two, or without them. */
	static String noted(String extra, String what, long at)
	{
		com.google.gson.JsonObject o = extra == null ? new com.google.gson.JsonObject()
			: new com.google.gson.JsonParser().parse(extra).getAsJsonObject();
		o.remove(GIVEN_BACK);
		o.remove(TAKEN);
		if (what != null)
		{
			o.addProperty(what, at);
		}
		return o.size() == 0 ? null : o.toString();
	}

	/** The trade that has this copy's units, or null: it counts by itself, or the player deleted it. */
	public String copyOf()
	{
		return deleted ? sameAs : null;
	}

	@Override
	public String kind()
	{
		return Kinds.TRADE;
	}
}
