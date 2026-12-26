package com.flippingutilities.v2.storage.v1;

import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.storage.LongIntMap;
import com.flippingutilities.v2.storage.ProfileStore;
import com.flippingutilities.v2.storage.export.RollingBackups;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * 1.x's own backup, {@code <name>.backup.json}: a second uncompressed copy of the v1 file, as of some earlier start of
 * 1.x (37 MB on the largest history). Once an account is upgraded and 2.0 keeps its v1 file compressed, it is a third
 * copy, and it goes.
 * <p>
 * It isn't always one: 1.x keeps the last backup that held trades, so when its file was damaged or emptied, the backup
 * is the only copy of the older trades. Trades the v1 file lacks are kept, compressed.
 */
@Slf4j
public final class V1BackupFile
{
	/**
	 * A 1.x client on the profile writes the backup again. It is left alone this long, so 2.0 and a 1.x client in use
	 * don't take turns writing and deleting it.
	 */
	static final long RECREATED_GRACE_MS = 30L * 24 * 3600_000L;

	private V1BackupFile()
	{
	}

	/**
	 * Removes an upgraded account's 1.x backup, once a compressed copy of the v1 file as it is now reads back the same.
	 * Reads both files in full, so not on the ledger thread. Only in the client that writes the profile.
	 *
	 * @param v1File    the account's v1 file name
	 * @param readSha   SHA-256 of the v1 file as 2.0 last read it in full (the upgrade, or an import since)
	 * @param removedAt when 2.0 last removed this account's backup, 0 if never
	 * @param mayDelete asked right before the deletion
	 * @return true when the backup was removed
	 */
	public static boolean remove(ProfileStore profile, String hash, String v1File, String readSha, long removedAt,
		BooleanSupplier mayDelete) throws IOException
	{
		Filepath file = profile.gameRoot().joinSegment(v1File);
		Filepath backup = profile.gameRoot().joinSegment(nameOf(v1File));
		if (!backup.exists() || !file.exists()
			|| removedAt > 0 && profile.options().now() - backup.getLastModifiedTime().toMillis() < RECREATED_GRACE_MS)
		{
			return false;
		}
		String sha = V1Converter.sha256(file);
		if (!sha.equals(readSha))
		{
			return false; // 1.x saved it since: imported first, then looked at again
		}
		if (!hasCopy(profile, hash, file, sha, "frozen"))
		{
			log.warn("{} stays: the compressed copy of {} doesn't read back the same", backup.getFileName(), v1File);
			return false;
		}
		if (holdsMore(backup, file))
		{
			log.info("{} holds trades {} doesn't: a compressed copy of it is kept", backup.getFileName(), v1File);
			if (!hasCopy(profile, hash, backup, V1Converter.sha256(backup), RollingBackups.V1_BACKUP))
			{
				return false;
			}
		}
		if (!mayDelete.getAsBoolean())
		{
			return false;
		}
		backup.delete();
		log.info("removed {}: {} is upgraded and kept compressed", backup.getFileName(), v1File);
		return true;
	}

	/**
	 * What an account's 1.x history is read from when its file is damaged (cut off, zeros after a power cut): the backup, as 1.x itself
	 * does. Null while the file can be read, or can't be opened at all just now, and when the backup is no better. Reads both in full.
	 */
	public static V1Source insteadOf(ProfileStore profile, String v1File) throws IOException
	{
		Filepath backup = profile.gameRoot().joinSegment(nameOf(v1File));
		Filepath file = profile.gameRoot().joinSegment(v1File);
		if (!backup.exists() || !file.exists() || !isDamaged(file) || isDamaged(backup))
		{
			return null;
		}
		return new V1Source(v1File, backup);
	}

	/** 1.x's backup of a file. */
	public static String nameOf(String v1File)
	{
		return v1File.substring(0, v1File.length() - ".json".length()) + ".backup.json";
	}

	/** Every byte can be read, but it isn't a 1.x file (any more). Throws when it can't be read now: another program can hold it. */
	public static boolean isDamaged(Filepath file) throws IOException
	{
		V1Source s = new V1Source(file.getFileName(), file);
		s.sha256();
		try
		{
			new Content(s);
			return false;
		}
		catch (IOException | RuntimeException e)
		{
			log.debug("{} can't be read", file.getFileName(), e);
			return true;
		}
	}

	/** A compressed copy with this content exists and reads back in full; one is made when there is none. */
	private static boolean hasCopy(ProfileStore profile, String hash, Filepath file, String sha, String reason)
		throws IOException
	{
		if (RollingBackups.v1Copy(profile, hash, sha) != null)
		{
			return true;
		}
		RollingBackups.v1File(profile, hash, file, reason);
		return RollingBackups.v1Copy(profile, hash, sha) != null;
	}

	/** What an older copy has that the v1 file lacks. */
	@Value
	static class Missing
	{
		/** Finished orders, by trade id. Open ones don't count: the released 1.x gives each snapshot of one a new id. */
		List<String> trades;
		boolean recipeFlips;

		boolean isEmpty()
		{
			return trades.isEmpty() && !recipeFlips;
		}
	}

	/** What a v1 file holds, to look trades up in. */
	public static final class Content
	{
		private final LongIntMap known = new LongIntMap(1 << 12);
		private final V1Reader.Summary summary;
		private final java.util.Map<String, Long> soldInRecipes = new java.util.HashMap<>();
		private final java.util.Set<String> boughtForRecipes = new java.util.HashSet<>();

		/** An unreadable file throws. */
		public Content(V1Source file) throws IOException
		{
			V1Reader.Summary last = null;
			for (V1Source f : file.files())
			{
				try (InputStream in = f.open())
				{
					last = V1Reader.read(in, (itemId, name, by, offers) ->
					{
						for (V1Offer o : offers)
						{
							f.rename(o, itemId);
							long id = LongIntMap.hash(V1Mapping.tradeId(o, itemId));
							known.put(id, (int) Math.max(known.get(id, 0), 1 + Math.min(Math.max(o.filled, 0), Integer.MAX_VALUE - 1)));
							known.put(content(itemId, o.buy, o.time, o.filled, o.price), 1);
							if (o.spentIsEstimate())
							{
								known.put(estimate(V1Mapping.tradeId(o, itemId), o.filled, o.price), 1);
							}
							else if (o.filled > 0)
							{
								known.put(estimate(V1Mapping.tradeId(o, itemId), o.filled, -o.spent()), 1);
							}
						}
					});
				}
				last.soldInRecipes.forEach((id, n) -> soldInRecipes.merge(f.getOrderIds().getOrDefault(id, id), n, Math::max));
				last.boughtForRecipes.forEach(id -> boughtForRecipes.add(f.getOrderIds().getOrDefault(id, id)));
			}
			summary = last;
		}

		/** The units of this sale that are in recipe flips of the file, by 2.0's id of it. */
		public long unitsSoldInRecipes(String tradeId)
		{
			return soldInRecipes.getOrDefault(tradeId, 0L);
		}

		/** A recipe flip of the file has units of this trade, be the trade itself there or not. */
		public boolean isInRecipes(String tradeId)
		{
			return soldInRecipes.containsKey(tradeId) || boughtForRecipes.contains(tradeId);
		}

		public boolean has(String tradeId)
		{
			return known.get(LongIntMap.hash(tradeId), 0) != 0;
		}

		/** It has this order with all of its units, under its id or another one. */
		boolean hasUnitsOf(TradeRecord t)
		{
			return known.get(LongIntMap.hash(t.getId()), 0) > t.getFilledQty()
				|| known.get(content(t.getItemId(), t.isBuy(), t.getUpdatedAt(), t.getFilledQty(), t.getSpent() / t.getFilledQty()), 0) != 0;
		}

		/** It says that it is another account's. Files of older versions of 1.x say nothing. */
		public boolean isAnothers(String hash)
		{
			return summary.accountId != null && !summary.accountId.equals(hash);
		}

		/** The file has this order with as many units, and an average price without the fraction this one has. */
		public boolean onlyEstimates(TradeRecord exact)
		{
			return exact.getFilledQty() > 0 && !V1Mapping.isEstimate(exact.getExtra())
				&& known.get(estimate(exact.getId(), exact.getFilledQty(), exact.getSpent() / exact.getFilledQty()), 0) != 0;
		}

		/** The file has this order with as many units and gp, exactly. */
		public boolean hasAllOf(TradeRecord exact)
		{
			return exact.getFilledQty() > 0 && known.get(estimate(exact.getId(), exact.getFilledQty(), -exact.getSpent()), 0) != 0;
		}

		boolean has(String tradeId, int itemId, boolean buy, Long time, long filled, long price)
		{
			return known.get(LongIntMap.hash(tradeId), 0) != 0 || known.get(content(itemId, buy, time, filled, price), 0) != 0;
		}
	}

	/** The two have an order in common: a finished one, or one that was open in the first file and can have gone on in the other. */
	public static boolean share(V1Source a, V1Source b) throws IOException
	{
		Content one = new Content(a);
		boolean[] any = {false};
		try (InputStream in = b.open())
		{
			V1Reader.read(in, (itemId, name, by, offers) ->
			{
				for (V1Offer o : offers)
				{
					any[0] |= o.isComplete() && o.filled > 0 && one.has(V1Mapping.tradeId(o, itemId), itemId, o.buy, o.time, o.filled, o.price);
				}
			});
		}
		catch (RuntimeException e)
		{
			throw new IOException(b.getFile().getFileName() + " can't be read", e);
		}
		return any[0] || V1OpenOrders.share(a, b);
	}

	/** Offers of {@code file} the other file has under another id: the id here, the id there. */
	static Map<String, String> sameOrders(V1Source file, V1Source other) throws IOException
	{
		Map<Long, String> there = new HashMap<>();
		Set<String> ids = new HashSet<>();
		try (InputStream in = other.open())
		{
			V1Reader.read(in, (itemId, name, by, offers) -> offers.forEach(o ->
			{
				ids.add(V1Mapping.tradeId(o, itemId));
				there.put(content(itemId, o.buy, o.time, o.filled, o.price), V1Mapping.tradeId(o, itemId));
			}));
		}
		Map<String, String> out = new HashMap<>();
		try (InputStream in = file.open())
		{
			V1Reader.read(in, (itemId, name, by, offers) -> offers.forEach(o ->
			{
				String id = V1Mapping.tradeId(o, itemId);
				String same = o.time == null || o.filled <= 0 || ids.contains(id) ? null : there.get(content(itemId, o.buy, o.time, o.filled, o.price));
				if (same != null)
				{
					out.put(id, same);
				}
			}));
		}
		return out;
	}

	/** @throws IOException when one of the two can't be read */
	static Missing missing(V1Source older, V1Source file) throws IOException
	{
		Content now = new Content(file);
		List<String> out = new ArrayList<>();
		try (InputStream in = older.open())
		{
			V1Reader.Summary b = V1Reader.read(in, (itemId, name, by, offers) ->
			{
				for (V1Offer o : offers)
				{
					String id = V1Mapping.tradeId(o, itemId);
					if (o.isComplete() && o.filled > 0 && !now.has(id, itemId, o.buy, o.time, o.filled, o.price))
					{
						out.add(id);
					}
				}
			});
			return new Missing(out, b.recipeFlipGroups > now.summary.recipeFlipGroups);
		}
		catch (RuntimeException e)
		{
			throw new IOException(older.getFile().getFileName() + " can't be read", e);
		}
	}

	private static boolean holdsMore(Filepath backup, Filepath file) throws IOException
	{
		new Content(new V1Source(file.getFileName(), file)); // it has to be readable itself
		try
		{
			return !missing(new V1Source(backup.getFileName(), backup), new V1Source(file.getFileName(), file)).isEmpty();
		}
		catch (IOException e)
		{
			log.debug("{} can't be read", backup.getFileName(), e);
			return true;
		}
	}

	private static long estimate(String tradeId, long filled, long price)
	{
		return LongIntMap.hash("estimate|" + tradeId + "|" + filled + "|" + price);
	}

	/** The same order under another id: versions from before ids gave one at each load. */
	static long content(int itemId, boolean buy, Long time, long filled, long price)
	{
		return LongIntMap.hash("order|" + itemId + "|" + buy + "|" + time + "|" + filled + "|" + price);
	}
}
