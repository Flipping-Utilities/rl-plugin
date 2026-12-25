package com.flippingutilities.v2.storage.v1;

import com.google.gson.JsonObject;
import java.util.Map;
import java.util.TreeMap;

/** What a v1 conversion or re-import did, with the totals the invariants check. */
public final class ConversionReport
{
	public String file;
	public long fileBytes;
	public String sha256;
	public Integer fileVersion;
	public String fileAccountId;
	public int items;
	public int offersRead;
	public int recipeFlipGroups;
	/** {@link V1Reader.Summary#newestRecipe}, of an import. */
	public transient long newestRecipe;
	/** Timestamp encodings seen (V1Offer.ENC_* bits). */
	public int encodings;

	public int tradesWritten;
	public int fillsWritten;
	/** Older snapshots of an order saved twice (same id): the most advanced one is kept. */
	public int duplicateSnapshots;
	/** Active orders superseded in their slot: closed as cancelled ({@code v1stuck}). */
	public int stuckClosed;
	/** GE-history imports of an order already tracked (or imported twice): converted excluded ({@code v1dup}). */
	public int geImportDuplicates;
	/** Multi-unit offers without an exact total: spent = floored average × qty ({@code est}). */
	public int estimates;
	/** Offers whose uuid was missing or unusable (deterministic {@code v1-…} id). */
	public int generatedIds;
	/** Offers whose own item id differed from their item's. */
	public int itemMismatches;
	/** Offers that couldn't be converted, by reason (never silently: they're counted here). */
	public final Map<String, Integer> skipped = new TreeMap<>();

	/** Σ over written trades (filled qty, spent) by side, for the invariants. */
	public long buyQty;
	public long buySpent;
	public long sellQty;
	public long sellSpent;
	public long firstAt = Long.MAX_VALUE;
	public long lastAt = Long.MIN_VALUE;

	public int months;
	public int sealedMonths;
	public long bytesOnDisk;
	public long uncompressedBytes;
	public long millis;

	// re-import only
	public int newTrades;
	public int filledMore;
	public int userEdits;
	public int stateChanges;
	public int deletions;
	/** Deletions found by a re-import, held for the user's decision (never applied by the re-import itself). */
	public int deletionsHeld;
	/**
	 * Trades the file lacked only because the 1.x copy that saved it was older than 2.0's last write (loaded before
	 * it): never held as deletions (an escape hatch writes them back; the file is otherwise frozen).
	 */
	public int writtenBack;
	/**
	 * Snapshots under a new id that continue an order 2.0 already has (the Plugin Hub release gives every snapshot a
	 * fresh uuid): their fills go to that order, not to a new trade.
	 */
	public int continued;
	/** Offers dated after the conversion (a wrong PC clock): journaled as arriving at the conversion. */
	public int futureDated;

	void skip(String reason)
	{
		skipped.merge(reason, 1, Integer::sum);
	}

	public int skippedTotal()
	{
		return skipped.values().stream().mapToInt(Integer::intValue).sum();
	}

	public JsonObject toJson()
	{
		JsonObject o = new JsonObject();
		o.addProperty("file", file);
		o.addProperty("bytes", fileBytes);
		o.addProperty("sha256", sha256);
		o.addProperty("items", items);
		o.addProperty("offers", offersRead);
		o.addProperty("trades", tradesWritten);
		o.addProperty("fills", fillsWritten);
		o.addProperty("dupSnapshots", duplicateSnapshots);
		o.addProperty("stuck", stuckClosed);
		o.addProperty("geDup", geImportDuplicates);
		o.addProperty("estimates", estimates);
		o.addProperty("generatedIds", generatedIds);
		o.addProperty("recipeFlipGroups", recipeFlipGroups);
		o.addProperty("encodings", encodings);
		JsonObject sk = new JsonObject();
		skipped.forEach(sk::addProperty);
		o.add("skipped", sk);
		o.addProperty("ms", millis);
		if (futureDated > 0)
		{
			o.addProperty("futureDated", futureDated);
		}
		if (newTrades + filledMore + userEdits + stateChanges + deletions + deletionsHeld + writtenBack + continued > 0)
		{
			o.addProperty("writtenBack", writtenBack);
			o.addProperty("continued", continued);
			o.addProperty("newTrades", newTrades);
			o.addProperty("filledMore", filledMore);
			o.addProperty("userEdits", userEdits);
			o.addProperty("stateChanges", stateChanges);
			o.addProperty("deletions", deletions);
			o.addProperty("deletionsHeld", deletionsHeld);
		}
		return o;
	}

	@Override
	public String toString()
	{
		return toJson().toString();
	}
}
