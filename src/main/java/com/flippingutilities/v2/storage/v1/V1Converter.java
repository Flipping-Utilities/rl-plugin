package com.flippingutilities.v2.storage.v1;

import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.storage.AccountState;
import com.flippingutilities.v2.storage.JournalBuilder;
import com.flippingutilities.v2.storage.LongIntMap;
import com.flippingutilities.v2.storage.Months;
import com.flippingutilities.v2.storage.ProfileStore;
import com.flippingutilities.v2.storage.StoreOptions;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.io.InputStream;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * Converts a v1 account file into a new v2 account folder (docs/v2/storage.md, "v1 conversion"). The v1 file is only
 * read, never modified. Two streaming passes over the file (it is never held whole in memory):
 * <ol>
 * <li>collect per offer its id hash, slot, times and progress, to find duplicate snapshots of one order (the most
 * advanced is kept) and active orders superseded in their slot ("stuck": closed as cancelled);</li>
 * <li>convert item by item ({@link V1Mapping}), excluding GE-history imports of orders already tracked, into a
 * {@link JournalBuilder} (arrival = the offer's last update, so months load lazily as for live data).</li>
 * </ol>
 * The file's SHA-256 must be the same in both passes (1.x could be writing it); the result is swapped in only
 * when everything is written. {@code account.json} records the link to the v1 file (for re-import and the escape hatch)
 * and the conversion report.
 */
@Slf4j
public final class V1Converter
{
	/** Window in which a GE-history import with the same side, quantity and price duplicates a tracked order. */
	static final long GE_IMPORT_WINDOW_MS = 14L * 24 * 3600_000L;
	/** Two identical GE-history imports this close are one import done twice. */
	static final long GE_REIMPORT_WINDOW_MS = 3600_000L;

	/** Lets W3 add records (frozen legacy transactions…) to the same build. */
	public interface Extra
	{
		/** Each converted trade and fill, as it is added (W3 keeps what its legacy results may refer to), and when it arrives. */
		default void fact(LedgerRecord record, long arrival)
		{
		}

		/** What {@link #fact} gets from now on is of this file ({@link V1Source#files}). */
		default void of(V1Source file)
		{
		}

		/** An order of the file as an earlier conversion read it, when it went on since; null: as the file has it. */
		default TradeRecord tradeThen(String id)
		{
			return null;
		}

		/** The fill that belongs to {@link #tradeThen}, null when nothing had filled. */
		default FillRecord fillThen(String id)
		{
			return null;
		}

		/**
		 * An order that didn't change, but that the file knows less of, its price or when it filled: as it is known exactly, or null. {@link
		 * #fillThen} and {@link #since} go with it.
		 *
		 * @param spent null when the file has the average price only
		 */
		default TradeRecord exact(String id, long units, long price, Long spent)
		{
			return null;
		}

		/** Orders that are {@link #tradeThen} only: the file lacks them now. */
		default List<String> dropped()
		{
			return Collections.emptyList();
		}

		/** What came of that order since: its later fills, and its last trade. Empty: whoever converts adds that itself. */
		default List<StoredRecord> since(String id)
		{
			return Collections.emptyList();
		}

		/** Called after the facts and the account record, before the build is finished. */
		void emit(JournalBuilder builder, ConversionReport report, AccountRecord account) throws IOException;

		/** The account state the converted folder appears with (W3 marks it unfinished: other clients wait). */
		default void state(AccountState state)
		{
		}
	}

	private V1Converter()
	{
	}

	/**
	 * @param v1FileName the v1 file at the profile's game root ({@code <rsn>.json})
	 * @param displayName the account's current name (recorded in the account record)
	 * @param game "osrs", "osrs-hc"… (null = osrs)
	 */
	public static ConversionReport convert(ProfileStore profile, String v1FileName, String accountHash,
		String displayName, String game, Extra extra) throws IOException
	{
		return convert(profile, V1Source.file(profile, v1FileName), accountHash, displayName, game, extra);
	}

	/** @param source the v1 file, or the compressed copy that stands in for it */
	public static ConversionReport convert(ProfileStore profile, V1Source source, String accountHash,
		String displayName, String game, Extra extra) throws IOException
	{
		StoreOptions options = profile.options();
		long started = System.currentTimeMillis();
		String v1FileName = source.getName();
		Filepath file = source.getFile();
		ConversionReport report = new ConversionReport();
		report.file = v1FileName;
		report.fileBytes = file.size();
		long mtime = file.getLastModifiedTime().toMillis();

		Scan scan = new Scan();
		String sha1 = null;
		Long stamp = null;
		java.util.Map<Integer, V1Offer> last = null;
		for (V1Source from : source.files())
		{
			try (InputStream in = digest(from.open()))
			{
				V1Reader.Summary s = V1Reader.read(in, (itemId, name, by, offers) ->
				{
					for (V1Offer o : offers)
					{
						from.rename(o, itemId);
						scan.add(o, itemId);
					}
				});
				// (the account's link is about the source itself, the last one)
				sha1 = hex(((DigestInputStream) in).getMessageDigest().digest());
				report.fileVersion = s.version;
				report.fileAccountId = s.accountId;
				report.recipeFlipGroups += s.recipeFlipGroups;
				report.encodings = s.encodings;
				stamp = s.lastModifiedAt;
				last = s.lastOffers;
			}
		}
		scan.findStuck();

		long now = options.now();
		String sha2 = null;
		try (JournalBuilder builder = new JournalBuilder(profile.accountsDir(), accountHash, options, true))
		{
			int[] global = {0};
			for (V1Source from : source.files())
			{
				if (extra != null)
				{
					extra.of(from);
				}
				try (InputStream in = digest(from.open()))
				{
					V1Reader.read(in, (itemId, name, by, offers) ->
					{
						report.items++;
						offers.forEach(o -> from.rename(o, itemId));
						convertItem(itemId, offers, from, global, scan, report, builder, extra, now);
					});
					sha2 = hex(((DigestInputStream) in).getMessageDigest().digest());
				}
			}
			if (!sha1.equals(sha2) || file.size() != report.fileBytes)
			{
				throw new IOException("the v1 file changed during the conversion; try again");
			}
			for (String id : extra == null ? Collections.<String>emptyList() : extra.dropped())
			{
				TradeRecord t = extra.tradeThen(id);
				FillRecord f = extra.fillThen(id);
				builder.add(t, Math.min(t.getUpdatedAt(), now), null);
				extra.fact(t, Math.min(t.getUpdatedAt(), now));
				if (f != null)
				{
					builder.add(f, Math.min(f.getAtMax(), now), null);
					extra.fact(f, Math.min(f.getAtMax(), now));
				}
			}
			report.sha256 = sha1;
			report.offersRead = global[0];

			AccountRecord acct = AccountRecord.builder().id(accountHash).game(game)
				.name(new AccountRecord.NameSince(displayName, report.firstAt == Long.MAX_VALUE ? now : report.firstAt))
				.modifiedAt(now).build();
			builder.add(acct, now, null);
			if (extra != null)
			{
				extra.emit(builder, report, acct);
			}

			AccountState state = AccountState.fresh(accountHash, now);
			state.setAccount(acct);
			JsonObject migration = state.section("migration");
			migration.addProperty("state", AccountState.MIGRATION_CONVERTED);
			migration.addProperty("convertedAt", now);
			migration.addProperty("from", "v1");
			migration.add("report", report.toJson());
			JsonObject link = state.section("v1");
			link.addProperty("file", v1FileName);
			// of a compressed copy: they fit no file, so one that 1.x started since is looked at
			link.addProperty("size", report.fileBytes);
			link.addProperty("mtime", mtime);
			link.addProperty("sha256", sha1);
			link.addProperty("linkedAt", now);
			link.addProperty("syncedAt", now);
			if (stamp != null)
			{
				// a 1.x copy loaded before the upgrade carries this stamp: it holds what the conversion read
				link.addProperty(V1Sync.STAMP0, stamp);
			}

			V1LastOffers.keep(link, last, scan::has);

			if (extra != null)
			{
				extra.state(state);
			}
			JournalBuilder.Result res = builder.finish(state, Months.of(now).minusMonths(1));
			report.months = res.months;
			report.sealedMonths = res.sealedMonths;
			report.bytesOnDisk = res.plainBytes + res.sealedBytes;
			report.uncompressedBytes = res.uncompressedBytes;
			if (res.invalidLines > 0)
			{
				report.skip("unreadable-after-write");
			}
		}
		report.millis = System.currentTimeMillis() - started;
		log.info("converted v1 file {} into account {}: {}", v1FileName, accountHash, report);
		return report;
	}

	private static void convertItem(int itemId, List<V1Offer> offers, V1Source source, int[] global, Scan scan, ConversionReport report,
		JournalBuilder builder, Extra extra, long now) throws IOException
	{
		List<V1Offer> kept = new ArrayList<>(offers.size());
		List<String> ids = new ArrayList<>(offers.size());
		BitSet stuck = new BitSet();
		for (V1Offer o : offers)
		{
			int g = global[0]++;
			if (!scan.isBest(g))
			{
				report.duplicateSnapshots++;
				continue;
			}
			String reason = problem(o);
			if (reason != null)
			{
				report.skip(reason);
				continue;
			}
			int item = o.itemId != 0 ? o.itemId : itemId;
			if (o.itemId != 0 && o.itemId != itemId)
			{
				report.itemMismatches++;
			}
			o.itemId = item;
			if (scan.stuck.get(g))
			{
				stuck.set(kept.size());
			}
			if (o.uuid == null || !Refs.isValidId(o.uuid))
			{
				report.generatedIds++;
			}
			ids.add(V1Mapping.tradeId(o, item));
			kept.add(o);
		}
		String[] dupOf = findGeImportDuplicates(kept, ids);
		for (int i = 0; i < kept.size(); i++)
		{
			V1Offer o = kept.get(i);
			String id = ids.get(i);
			boolean isStuck = stuck.get(i);
			TradeRecord t = V1Mapping.trade(o, id, o.itemId, isStuck, dupOf[i]);
			FillRecord f = V1Mapping.fill(o, id, o.itemId, 0);
			if (extra != null && extra.tradeThen(id) != null)
			{
				t = extra.tradeThen(id);
				f = extra.fillThen(id);
			}
			else if (extra != null && extra.exact(id, o.filled, o.price, o.spentIsEstimate() ? null : (Long) o.spent()) != null)
			{
				t = extra.exact(id, o.filled, o.price, o.spentIsEstimate() ? null : (Long) o.spent());
				f = extra.fillThen(id);
			}
			// (what an earlier conversion read was there then: only what came of it since can be late)
			boolean late = extra == null || extra.tradeThen(id) == null;
			long tradeAt = Math.min(t.getUpdatedAt(), now);
			tradeAt = late ? source.arrival(id, tradeAt) : tradeAt;
			// arrival never after the conversion: one offer dated in the future (a wrong PC clock once) would open a
			// future month above every live append (review M1). The record keeps its own times.
			if (t.getUpdatedAt() > now)
			{
				report.futureDated++;
			}
			builder.add(t, tradeAt, null);
			if (extra != null)
			{
				extra.fact(t, tradeAt);
			}
			report.tradesWritten++;
			if (isStuck)
			{
				report.stuckClosed++;
			}
			if (dupOf[i] != null)
			{
				report.geImportDuplicates++;
			}
			if (o.spentIsEstimate())
			{
				report.estimates++;
			}
			if (f != null)
			{
				long fillAt = Math.min(f.getAtMax(), now);
				fillAt = late ? source.arrival(id, fillAt) : fillAt;
				builder.add(f, fillAt, null);
				if (extra != null)
				{
					extra.fact(f, fillAt);
				}
				report.fillsWritten++;
				if (f.isBuy())
				{
					report.buyQty += f.getQty();
					report.buySpent += f.getSpent();
				}
				else
				{
					report.sellQty += f.getQty();
					report.sellSpent += f.getSpent();
				}
			}
			for (StoredRecord s : extra == null ? Collections.<StoredRecord>emptyList() : extra.since(id))
			{
				builder.add(s.getRecord(), s.getArrivedAt(), null);
				extra.fact(s.getRecord(), s.getArrivedAt());
			}
			report.firstAt = Math.min(report.firstAt, t.getCreatedAt());
			report.lastAt = Math.max(report.lastAt, t.getUpdatedAt());
		}
	}

	/**
	 * The same for an import: which of the {@code wanted} trades of a file (its offers by id) repeat another one of it, and which one.
	 * An import that judged them otherwise than an upgrade would count them twice until the next rebuild.
	 */
	static Map<String, String> duplicatesOf(Map<String, V1Offer> offers, Predicate<String> wanted)
	{
		Set<Integer> items = new HashSet<>();
		offers.forEach((id, o) ->
		{
			if (o.isGeHistoryImport() && o.isComplete() && wanted.test(id))
			{
				items.add(o.itemId);
			}
		});
		if (items.isEmpty())
		{
			return Collections.emptyMap();
		}
		Map<Integer, List<String>> ofItem = new HashMap<>();
		offers.forEach((id, o) ->
		{
			if (items.contains(o.itemId))
			{
				ofItem.computeIfAbsent(o.itemId, k -> new ArrayList<>()).add(id);
			}
		});
		Map<String, String> out = new HashMap<>();
		for (List<String> ids : ofItem.values())
		{
			String[] dup = findGeImportDuplicates(ids.stream().map(offers::get).collect(Collectors.toList()), ids);
			for (int i = 0; i < dup.length; i++)
			{
				if (dup[i] != null)
				{
					out.put(ids.get(i), dup[i]);
				}
			}
		}
		return out;
	}

	/** Active orders whose slot held a later one ({@link Scan#findStuck}), by trade id. */
	static Set<String> stuck(Map<String, V1Offer> offers)
	{
		long[] placed = new long[8];
		Arrays.fill(placed, Long.MIN_VALUE);
		offers.values().stream().filter(o -> o.slot >= 0 && o.slot < 8).forEach(o -> placed[o.slot] = Math.max(placed[o.slot], o.createdAt()));
		Set<String> out = new HashSet<>();
		offers.forEach((id, o) ->
		{
			if (o.isActive() && o.slot >= 0 && o.slot < 8 && placed[o.slot] > o.time)
			{
				out.add(id);
			}
		});
		return out;
	}

	/** Why an offer can't be converted, or null. */
	static String problem(V1Offer o)
	{
		if (o.time == null)
		{
			return "no-time";
		}
		if (V1Mapping.state(o.state) == null)
		{
			return "state-" + o.state;
		}
		if (o.time < 0 || (o.tradeStartedAt != null && o.tradeStartedAt < 0) || o.filled < 0 || o.price < 0 || o.total < 0 || (o.exactPrice != null && o.exactPrice < 0))
		{
			return "negative";
		}
		if (o.filled == 0 && o.total == 0)
		{
			return "empty";
		}
		return null;
	}

	/**
	 * GE-history imports (slot -1, tick -1) that repeat an order the plugin tracked live, or another import of the
	 * same trade. Each tracked order absorbs at most one import; the nearest earlier one wins.
	 */
	static String[] findGeImportDuplicates(List<V1Offer> kept, List<String> ids)
	{
		String[] dup = new String[kept.size()];
		boolean[] claimed = new boolean[kept.size()];
		Integer[] order = new Integer[kept.size()];
		for (int i = 0; i < order.length; i++)
		{
			order[i] = i;
		}
		Arrays.sort(order, (a, b) -> Long.compare(kept.get(a).time, kept.get(b).time));
		for (int xi : order)
		{
			V1Offer x = kept.get(xi);
			if (!x.isGeHistoryImport() || !x.isComplete())
			{
				continue;
			}
			int best = -1;
			for (int yi = 0; yi < kept.size(); yi++)
			{
				V1Offer y = kept.get(yi);
				if (yi == xi || claimed[yi] || dup[yi] != null || !y.isComplete() || !sameTrade(x, y))
				{
					continue;
				}
				boolean tracked = !y.isGeHistoryImport();
				long gap = x.time - y.time;
				boolean match = tracked ? gap >= -60_000 && gap <= GE_IMPORT_WINDOW_MS
					: gap >= 0 && gap <= GE_REIMPORT_WINDOW_MS && yi != xi;
				if (match && (best < 0 || Math.abs(x.time - kept.get(best).time) > Math.abs(gap)))
				{
					best = yi;
				}
			}
			if (best >= 0)
			{
				claimed[best] = true;
				dup[xi] = ids.get(best);
			}
		}
		return dup;
	}

	private static boolean sameTrade(V1Offer a, V1Offer b)
	{
		return a.buy == b.buy && a.filled == b.filled && a.spent() == b.spent();
	}

	private static InputStream digest(InputStream in)
	{
		try
		{
			return new DigestInputStream(in, MessageDigest.getInstance("SHA-256"));
		}
		catch (NoSuchAlgorithmException e)
		{
			throw new IllegalStateException(e);
		}
	}

	static String hex(byte[] b)
	{
		StringBuilder sb = new StringBuilder(b.length * 2);
		for (byte x : b)
		{
			sb.append(Character.forDigit((x >> 4) & 0xf, 16)).append(Character.forDigit(x & 0xf, 16));
		}
		return sb.toString();
	}

	public static String sha256(Filepath file) throws IOException
	{
		try (InputStream in = file.openInputStream())
		{
			return sha256(in);
		}
	}

	/** SHA-256 of a stream, read to its end (not closed). */
	public static String sha256(InputStream stream) throws IOException
	{
		InputStream in = digest(stream);
		byte[] buf = new byte[1 << 16];
		while (in.read(buf) > 0)
		{
			// digesting
		}
		return hex(((DigestInputStream) in).getMessageDigest().digest());
	}

	/** Pass-1 facts per offer (file order), in primitive arrays. */
	static final class Scan
	{
		private final LongIntMap bestById = new LongIntMap(1 << 16);
		private long[] filled = new long[1 << 12];
		private long[] time = new long[1 << 12];
		private long[] created = new long[1 << 12];
		private byte[] slot = new byte[1 << 12];
		private final BitSet complete = new BitSet();
		private final BitSet active = new BitSet();
		private final BitSet best = new BitSet();
		final BitSet stuck = new BitSet();
		private int n;

		void add(V1Offer o, int itemId)
		{
			if (n == filled.length)
			{
				filled = Arrays.copyOf(filled, n * 2);
				time = Arrays.copyOf(time, n * 2);
				created = Arrays.copyOf(created, n * 2);
				slot = Arrays.copyOf(slot, n * 2);
			}
			int g = n++;
			filled[g] = o.filled;
			time[g] = o.time == null ? Long.MIN_VALUE : o.time;
			created[g] = o.time == null ? Long.MIN_VALUE : o.createdAt();
			slot[g] = (byte) (o.slot >= 0 && o.slot < 8 ? o.slot : -1);
			complete.set(g, o.isComplete());
			active.set(g, o.isActive());
			long key = LongIntMap.hash(V1Mapping.tradeId(o, o.itemId != 0 ? o.itemId : itemId));
			int prev = bestById.get(key, -1);
			if (prev < 0 || better(g, prev))
			{
				bestById.put(key, g);
				best.set(g);
				if (prev >= 0)
				{
					best.clear(prev);
				}
			}
		}

		/** The more advanced snapshot of one order: more filled, then complete, then later. */
		private boolean better(int a, int b)
		{
			if (filled[a] != filled[b])
			{
				return filled[a] > filled[b];
			}
			if (complete.get(a) != complete.get(b))
			{
				return complete.get(a);
			}
			return time[a] > time[b];
		}

		boolean has(String tradeId)
		{
			return bestById.get(LongIntMap.hash(tradeId), -1) >= 0;
		}

		boolean isBest(int g)
		{
			return best.get(g);
		}

		/**
		 * An active order is stuck when another order was placed in its slot after its last update: the slot
		 * held something else, so the order ended unobserved.
		 */
		void findStuck()
		{
			long[] maxCreated = new long[8];
			Arrays.fill(maxCreated, Long.MIN_VALUE);
			for (int g = 0; g < n; g++)
			{
				if (best.get(g) && slot[g] >= 0)
				{
					maxCreated[slot[g]] = Math.max(maxCreated[slot[g]], created[g]);
				}
			}
			for (int g = active.nextSetBit(0); g >= 0; g = active.nextSetBit(g + 1))
			{
				if (best.get(g) && slot[g] >= 0 && maxCreated[slot[g]] > time[g])
				{
					stuck.set(g);
				}
			}
		}
	}
}
