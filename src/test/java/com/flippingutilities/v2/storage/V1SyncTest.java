package com.flippingutilities.v2.storage;

import java.nio.charset.StandardCharsets;
import com.google.gson.JsonParser;
import com.google.gson.JsonObject;
import com.flippingutilities.db.TradePersister;
import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.FlippingItem;
import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.v2.migration.V1Baseline;
import com.flippingutilities.v2.migration.Migrator;
import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.storage.v1.ConversionReport;
import com.flippingutilities.v2.storage.v1.V1Converter;
import com.flippingutilities.v2.storage.v1.V1Sync;
import java.io.BufferedReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import net.runelite.api.GrandExchangeOfferState;
import net.runelite.client.util.Filepath;
import net.runelite.http.api.RuneLiteAPI;
import org.junit.Test;

import static com.flippingutilities.v2.storage.TestRecords.*;
import static org.junit.Assert.*;

/**
 * v1 dual-write and re-import: byte-identical when nothing changed, 2.0 changes reach the v1 file, and a rollback round
 * trip (2.0 → 1.x → 2.0) loses nothing.
 */
public class V1SyncTest
{
	/** Deletes the temp folders each test creates. */
	@org.junit.Rule
	public final TempDirs tempDirs = new TempDirs();

	private static final String NAME = "Some Name";
	private static final String HASH = "777";

	/** What is noted about the file follows orders that take another id, whether it is a list or says when, too. */
	@Test
	public void theNotesFollowAnotherId()
	{
		com.google.gson.JsonParser p = new com.google.gson.JsonParser();
		Map<String, String> ids = java.util.Collections.singletonMap("mine", "sites");
		assertEquals(p.parse("[\"sites\",\"x\"]"), V1Sync.renamed(p.parse("[\"mine\",\"x\"]"), ids));
		assertEquals(p.parse("{\"sites\":5,\"x\":6}"), V1Sync.renamed(p.parse("{\"mine\":5,\"x\":6}"), ids));
		assertEquals(null, V1Sync.renamed(null, ids));
	}

	/** A 1.x-style file (no exact averages, no notes): 12 complete buy/sell pairs plus one active buy in slot 2. */
	private static AccountData v1Account()
	{
		AccountData d = new AccountData();
		Map<Integer, FlippingItem> items = new HashMap<>();
		for (int i = 0; i < 12; i++)
		{
			int itemId = 100 + (i % 3);
			FlippingItem item = items.computeIfAbsent(itemId, id ->
			{
				FlippingItem it = new FlippingItem(id, "Item " + id, 100, NAME);
				d.getTrades().add(it);
				return it;
			});
			long t = T0 + i * DAY;
			item.getHistory().getCompressedOfferEvents().add(offer("b" + i, itemId, true, 10, 10, 101, t, 1,
				GrandExchangeOfferState.BOUGHT));
			item.getHistory().getCompressedOfferEvents().add(offer("s" + i, itemId, false, 10, 10, 120, t + 3600_000, 1,
				GrandExchangeOfferState.SOLD));
		}
		OfferEvent active = offer("act", 100, true, 4, 20, 99, T0 + 12 * DAY, 2, GrandExchangeOfferState.BUYING);
		items.get(100).getHistory().getCompressedOfferEvents().add(active);
		d.getLastOffers().put(2, active);
		d.setLastStoredAt(Instant.ofEpochMilli(T0 + 12 * DAY));
		return d;
	}

	private static OfferEvent offer(String uuid, int itemId, boolean buy, int filled, int total, long price, long t,
		int slot, GrandExchangeOfferState state)
	{
		return new OfferEvent(uuid, buy, itemId, filled, price, Instant.ofEpochMilli(t), slot, state, 100, 5, total,
			null, false, NAME, null, price, 0, null);
	}

	private static Filepath rootWithV1(AccountData d) throws Exception
	{
		Filepath root = tempRoot("v1sync");
		new TradePersister(RuneLiteAPI.GSON, root).writeToFile(NAME, d);
		return root;
	}

	private static AccountData readV1(Filepath root) throws Exception
	{
		try (BufferedReader r = Files.newBufferedReader(path(root).resolve(NAME + ".json")))
		{
			return RuneLiteAPI.GSON.fromJson(r, AccountData.class);
		}
	}

	/** Writes the file the way 1.x does and moves its mtime (1.x ran on it). */
	private static void writeAs1x(Filepath root, AccountData d, long mtime) throws Exception
	{
		new TradePersister(RuneLiteAPI.GSON, root).writeToFile(NAME, d);
		Files.setLastModifiedTime(path(root).resolve(NAME + ".json"), FileTime.fromMillis(mtime));
	}

	private static OfferEvent find(AccountData d, String uuid)
	{
		for (FlippingItem item : d.getTrades())
		{
			for (OfferEvent o : item.getHistory().getCompressedOfferEvents())
			{
				if (uuid.equals(o.getUuid()))
				{
					return o;
				}
			}
		}
		return null;
	}

	private static Map<String, TradeRecord> latestTrades(AccountStore s) throws Exception
	{
		Map<String, TradeRecord> m = new HashMap<>();
		s.loadAll(e ->
		{
			if (e.getRecord() instanceof TradeRecord)
			{
				m.put(((TradeRecord) e.getRecord()).getId(), (TradeRecord) e.getRecord());
			}
		});
		return m;
	}

	private static Map<String, long[]> fillSums(AccountStore s) throws Exception
	{
		Map<String, long[]> m = new HashMap<>();
		s.loadAll(e ->
		{
			if (e.getRecord() instanceof FillRecord)
			{
				FillRecord f = (FillRecord) e.getRecord();
				long[] sum = m.computeIfAbsent(f.getTradeId(), k -> new long[2]);
				sum[0] += f.getQty();
				sum[1] += f.getSpent();
			}
		});
		return m;
	}

	private static void assertFillsTile(AccountStore s) throws Exception
	{
		Map<String, long[]> sums = fillSums(s);
		for (TradeRecord t : latestTrades(s).values())
		{
			long[] sum = sums.getOrDefault(t.getId(), new long[2]);
			assertEquals(t.getId(), t.getFilledQty(), sum[0]);
			assertEquals(t.getId(), t.getSpent(), sum[1]);
		}
	}

	private static final class Fixture implements AutoCloseable
	{
		final AtomicLong clock = new AtomicLong(T0 + 20 * DAY);
		final Filepath root;
		final ProfileStore profile;
		final AccountStore store;
		final V1Sync sync;
		final Path file;

		Fixture(AccountData d) throws Exception
		{
			root = rootWithV1(d);
			file = path(root).resolve(NAME + ".json");
			StoreOptions opts = options(clock);
			try (ProfileStore p = new ProfileStore(root, opts))
			{
				ConversionReport r = V1Converter.convert(p, NAME + ".json", HASH, NAME, "osrs", null);
				assertEquals(25, r.tradesWritten);
			}
			profile = new ProfileStore(root, opts);
			store = profile.account(HASH);
			assertTrue(store.tryAcquireLease());
			sync = new V1Sync(store, root, RuneLiteAPI.GSON);
		}

		String sha() throws Exception
		{
			return V1Converter.sha256(root.joinSegment(NAME + ".json"));
		}

		@Override
		public void close()
		{
			profile.close();
		}
	}

	@Test
	public void untouchedAccountLeavesTheV1FileByteIdentical() throws Exception
	{
		try (Fixture f = new Fixture(v1Account()))
		{
			String sha = f.sha();
			long mtime = Files.getLastModifiedTime(f.file).toMillis();
			assertTrue(f.sync.isLinked());
			assertNull(f.sync.checkForExternalChanges());
			assertFalse(f.sync.writeNow(false));
			assertFalse(f.sync.writeNow(false));
			assertEquals(sha, f.sha());
			assertEquals(mtime, Files.getLastModifiedTime(f.file).toMillis());
		}
	}

	/** An older 1.x wrote the whole recipe, which no version writes any more: the flips keep knowing theirs by its key. */
	@Test
	public void theRecipeFlipsOfAnOldFileKeepTheirRecipe() throws Exception
	{
		try (Fixture f = new Fixture(v1Account()))
		{
			JsonObject file = new JsonParser().parse(new String(Files.readAllBytes(f.file), StandardCharsets.UTF_8)).getAsJsonObject();
			file.add("recipeFlipGroups", new JsonParser().parse("[{\"recipe\":{\"inputs\":[{\"id\":200,\"quantity\":3}],"
				+ "\"outputs\":[{\"id\":100,\"quantity\":1}],\"name\":\"Make\"},\"recipeFlips\":[]}]"));
			Files.write(f.file, file.toString().getBytes(StandardCharsets.UTF_8));
			f.sync.checkForExternalChanges();
			long now = f.clock.get();
			f.store.append(Arrays.asList(trade("new1", 200, false, 3, 3 * 1001, now), fill("new1", 0, 200, false, 3, 3 * 1001, now)));
			assertTrue(f.sync.writeNow(false));
			assertEquals("200:3|100:1", readV1(f.root).getRecipeFlipGroups().get(0).getRecipeKey());
		}
	}

	/**
	 * Before February 2026 a part of a recipe flip held its whole offer and not the offer's id. The offer isn't written any more:
	 * the part gets the id, and the flips keep their profit, in 1.x and in a history rebuilt from the file.
	 */
	@Test
	public void theRecipeFlipsOfAnOldFileKeepTheirOffers() throws Exception
	{
		AccountData account = v1Account();
		try (Fixture f = new Fixture(account))
		{
			JsonObject file = new JsonParser().parse(new String(Files.readAllBytes(f.file), StandardCharsets.UTF_8)).getAsJsonObject();
			file.remove("accountId");
			JsonObject flip = new JsonObject();
			flip.addProperty("coinCost", 0);
			flip.add("timeOfCreation", RuneLiteAPI.GSON.toJsonTree(Instant.ofEpochMilli(T0 + 13 * DAY)));
			flip.add("inputs", oldPart(find(account, "b1"), 5));
			flip.add("outputs", oldPart(find(account, "s0"), 5));
			com.google.gson.JsonArray flips = new com.google.gson.JsonArray();
			flips.add(flip);
			JsonObject group = new JsonParser().parse("{\"recipe\":{\"inputs\":[{\"id\":101,\"quantity\":1}],"
				+ "\"outputs\":[{\"id\":100,\"quantity\":1}],\"name\":\"Make\"}}").getAsJsonObject();
			group.add("recipeFlips", flips);
			com.google.gson.JsonArray groups = new com.google.gson.JsonArray();
			groups.add(group);
			file.add("recipeFlipGroups", groups);
			Files.write(f.file, file.toString().getBytes(StandardCharsets.UTF_8));
			Filepath path = f.root.joinSegment(NAME + ".json");
			V1Baseline.Result before = V1Baseline.compute(V1Baseline.load(path, RuneLiteAPI.GSON));
			assertTrue("the flip has a profit", before.getRecipeProfit() > 0);

			f.sync.checkForExternalChanges();
			long now = f.clock.get();
			f.store.append(Arrays.asList(trade("new1", 300, true, 3, 3 * 1001, now), fill("new1", 0, 300, true, 3, 3 * 1001, now)));
			assertTrue(f.sync.writeNow(false));

			assertFalse("the whole offer isn't written", new String(Files.readAllBytes(f.file), StandardCharsets.UTF_8).contains("\"offer\":"));
			V1Baseline.Result after = V1Baseline.compute(V1Baseline.load(path, RuneLiteAPI.GSON));
			assertEquals(before.getRecipeProfit(), after.getRecipeProfit());
			assertEquals(before.getAllTime(), after.getAllTime());
			assertEquals("whose file it is", HASH, readV1(f.root).getAccountId());

			Filepath other = tempRoot("v1sync-again");
			Files.copy(f.file, path(other).resolve(NAME + ".json"));
			try (ProfileStore p = new ProfileStore(other, options(f.clock)))
			{
				Migrator.Outcome o = Migrator.migrate(p, NAME + ".json", HASH, NAME, "osrs", MigrationMode.RECALC,
					java.util.Collections.emptyMap(), now, RuneLiteAPI.GSON, null, false);
				assertEquals("a rebuild has the recipe", 1, o.build.recipeDecisions);
			}
		}
	}

	/** {@code {"<item>": {"<offer id>": {"offer": {...}, "amountConsumed": n}}}}, as 1.x wrote it then. */
	private static JsonObject oldPart(OfferEvent offer, int amount)
	{
		JsonObject part = new JsonObject();
		part.add("offer", RuneLiteAPI.GSON.toJsonTree(offer));
		part.addProperty("amountConsumed", amount);
		JsonObject byOffer = new JsonObject();
		byOffer.add(offer.getUuid(), part);
		JsonObject byItem = new JsonObject();
		byItem.add(String.valueOf(offer.getItemId()), byOffer);
		return byItem;
	}

	@Test
	public void changesMadeIn20ReachTheV1FileOnce() throws Exception
	{
		try (Fixture f = new Fixture(v1Account()))
		{
			long now = f.clock.get();
			// the active buy completes, a new sell on another item, a note and a deletion
			TradeRecord act = latestTrades(f.store).get("act");
			f.store.append(Arrays.asList(
				act.toBuilder().filledQty(20).spent(4 * 99 + 16 * 98).state(TradeState.COMPLETE).updatedAt(now).build(),
				FillRecord.builder().tradeId("act").seq(1).itemId(100).buy(true).qty(16).spent(16 * 98).atMin(now - 1000)
					.atMax(now).quality(com.flippingutilities.v2.model.Quality.LIVE).build(),
				trade("new1", 200, false, 3, 3 * 1001 + 2, now),
				fill("new1", 0, 200, false, 3, 3 * 1001 + 2, now),
				latestTrades(f.store).get("s3").toBuilder().note("kept").modifiedAt(now).build(),
				latestTrades(f.store).get("b4").toBuilder().deleted(true).modifiedAt(now).build()));
			assertTrue(f.sync.writeNow(false));

			AccountData d = readV1(f.root);
			OfferEvent a = find(d, "act");
			assertEquals(20, a.getCurrentQuantityInTrade());
			assertEquals(GrandExchangeOfferState.BOUGHT, a.getState());
			assertEquals(4 * 99 + 16 * 98, a.getExactSpent());
			OfferEvent n = find(d, "new1");
			assertNotNull(n);
			assertEquals(3 * 1001 + 2, n.getExactSpent());
			assertEquals(1001, n.getPreTaxPrice()); // 1.x-readable floored average next to the exact one
			assertEquals("kept", find(d, "s3").getNote());
			assertNull("deleted in 2.0", find(d, "b4"));
			assertNotNull(find(d, "b5"));
			assertEquals("act", d.getLastOffers().get(2).getUuid());

			String sha = f.sha();
			assertFalse("nothing new", f.sync.writeNow(false));
			assertEquals(sha, f.sha());
			assertEquals(0, f.store.health().corruptionEvents());
		}
	}

	/**
	 * 1.x pairs sales with purchases in the file's order, which isn't always that of the times: an offer 2.0 writes again (after a rebuild,
	 * all it knows) stays in its place.
	 */
	@Test
	public void anOfferKeepsItsPlaceInTheFile() throws Exception
	{
		AccountData d = v1Account();
		List<OfferEvent> offers = d.getTrades().get(1).getHistory().getCompressedOfferEvents();
		OfferEvent first = offers.remove(0);
		first.setPrice(80);
		offers.add(2, first);
		try (Fixture f = new Fixture(d))
		{
			long profit = V1Baseline.compute(readV1(f.root)).getAllTime();
			List<TradeRecord> noted = new ArrayList<>();
			for (OfferEvent o : offers)
			{
				noted.add(latestTrades(f.store).get(o.getUuid()).toBuilder().note("mine").modifiedAt(f.clock.get()).build());
			}
			f.store.append(noted);
			assertTrue(f.sync.writeNow(false));
			AccountData after = readV1(f.root);
			assertEquals(offers.stream().map(OfferEvent::getUuid).collect(java.util.stream.Collectors.toList()), after.getTrades().stream()
				.filter(i -> i.getItemId() == first.getItemId()).flatMap(i -> i.getHistory().getCompressedOfferEvents().stream())
				.map(OfferEvent::getUuid).collect(java.util.stream.Collectors.toList()));
			assertEquals(profit, V1Baseline.compute(after).getAllTime());
			assertEquals("mine", find(after, first.getUuid()).getNote());
		}
	}

	@Test
	public void rollbackRoundTripLosesNothing() throws Exception
	{
		try (Fixture f = new Fixture(v1Account()))
		{
			long now = f.clock.get();
			f.store.append(Arrays.asList(trade("v2a", 300, true, 5, 500, now), fill("v2a", 0, 300, true, 5, 500, now)));
			assertTrue(f.sync.writeNow(false));

			// the user rolls back to 1.x, which keeps trading on the file
			AccountData d = readV1(f.root);
			OfferEvent act = find(d, "act");
			act.setCurrentQuantityInTrade(12);
			act.setPrice(98);
			act.setExactPreTaxPrice(null); // released 1.x doesn't write it
			act.setTime(Instant.ofEpochMilli(now + DAY));
			OfferEvent added = offer("x1", 101, false, 7, 7, 130, now + DAY, 3, GrandExchangeOfferState.SOLD);
			d.getTrades().get(0).getHistory().getCompressedOfferEvents().add(added);
			for (FlippingItem item : d.getTrades())
			{
				item.getHistory().getCompressedOfferEvents().removeIf(o -> "s7".equals(o.getUuid()));
				// released 1.x has no notes or exclusions: they vanish from what it writes
				item.getHistory().getCompressedOfferEvents().forEach(o -> o.setNote(null));
			}
			writeAs1x(f.root, d, now + DAY);

			// back on 2.0
			f.clock.addAndGet(2 * DAY);
			ConversionReport r = f.sync.checkForExternalChanges();
			assertNotNull(r);
			assertEquals("the hash taken by the check is the one recorded (hashed once)", f.sha(),
				f.store.state().v1().get("sha256").getAsString());
			assertEquals(1, r.newTrades);
			assertEquals(1, r.filledMore);
			// a trade 1.x removed is never deleted by the re-import: it waits for the user (review M2/M3)
			assertEquals(0, r.deletions);
			assertEquals(1, r.deletionsHeld);
			assertEquals(Collections.singletonList("s7"), f.sync.pendingDeletions());
			assertFalse(latestTrades(f.store).get("s7").isDeleted());
			assertEquals(1, f.sync.applyPendingDeletions());
			assertTrue(f.sync.pendingDeletions().isEmpty());

			Map<String, TradeRecord> trades = latestTrades(f.store);
			assertEquals(12, trades.get("act").getFilledQty());
			assertEquals(TradeState.ACTIVE, trades.get("act").getState());
			assertEquals(7, trades.get("x1").getFilledQty());
			assertTrue(trades.get("s7").isDeleted());
			assertFalse("2.0's own trade survives the 1.x run", trades.get("v2a").isDeleted());
			assertEquals(500, trades.get("v2a").getSpent());
			assertFillsTile(f.store);

			// what came from the file isn't written back: the file stays as 1.x left it
			String sha = f.sha();
			assertFalse(f.sync.writeNow(false));
			assertEquals(sha, f.sha());
			assertNull(f.sync.checkForExternalChanges());
		}
	}

	/** Two PCs recorded an order, so one record is a copy. What 1.x saw of it on the way, read late, is of the other one. */
	@Test
	public void whatTheFileHasOfAnOrderWithACopyIsOfTheFirst() throws Exception
	{
		try (Fixture f = new Fixture(v1Account()))
		{
			long now = f.clock.get(), hour = 3600_000;
			TradeRecord first = trade("first", 200, true, 8, 400, now).toBuilder().slot(5).totalQty(10).offerPrice(50L).state(TradeState.ACTIVE)
				.updatedAt(now + 3 * hour).build();
			f.store.append(Arrays.asList(first, fill("first", 0, 200, true, 3, 150, now), fill("first", 1, 200, true, 5, 250, now + 3 * hour),
				first.toBuilder().id("second").filledQty(4).spent(200).createdAt(now + hour).updatedAt(now + hour).deleted(true).sameAs("first")
					.modifiedAt(now + hour).build(), fill("second", 0, 200, true, 4, 200, now + hour)));
			AccountData d = readV1(f.root);
			FlippingItem item = new FlippingItem(200, "Item 200", 100, NAME);
			item.getHistory().getCompressedOfferEvents().add(offer("x1", 200, true, 6, 10, 50, now + 2 * hour, 5, GrandExchangeOfferState.BUYING));
			d.getTrades().add(item);
			writeAs1x(f.root, d, now + 2 * hour);
			f.clock.addAndGet(2 * DAY);
			ConversionReport r = f.sync.checkForExternalChanges();
			assertEquals(1, r.continued);
			assertEquals(0, r.newTrades);
			assertEquals(8, latestTrades(f.store).get("first").getFilledQty());
			assertEquals(4, latestTrades(f.store).get("second").getFilledQty());
		}
	}

	@Test
	public void notesSetIn20SurviveAnOlder1xRewrite() throws Exception
	{
		try (Fixture f = new Fixture(v1Account()))
		{
			long now = f.clock.get();
			f.store.append(Arrays.asList(latestTrades(f.store).get("s1").toBuilder().note("mine").excluded(true)
				.modifiedAt(now).build()));
			assertTrue(f.sync.writeNow(false));
			AccountData d = readV1(f.root);
			find(d, "s1").setNote(null);
			find(d, "s1").setExcluded(false); // absent in the file, like a released 1.x writes it
			writeAs1x(f.root, d, now + DAY);
			f.sync.checkForExternalChanges();
			TradeRecord s1 = latestTrades(f.store).get("s1");
			assertEquals("mine", s1.getNote());
			assertTrue(s1.isExcluded());
		}
	}

	/** "Add selected offers" in 1.x's GE history tab, after the upgrade: a trade it has already doesn't count again, a missed one counts. */
	@Test
	public void theGeHistoryAddedIn1xDoesntCountTwice() throws Exception
	{
		try (Fixture f = new Fixture(v1Account()))
		{
			AccountData d = readV1(f.root);
			FlippingItem item = d.getTrades().stream().filter(i -> i.getItemId() == 100).findFirst().get();
			// b9 (10 at 101) again, and one 1.x never saw
			item.getHistory().getCompressedOfferEvents().add(fromGeHistory("again", 101, T0 + 9 * DAY + 3600_000));
			item.getHistory().getCompressedOfferEvents().add(fromGeHistory("missed", 87, T0 + 9 * DAY + 3600_000));
			writeAs1x(f.root, d, f.clock.get() + DAY);
			f.sync.checkForExternalChanges();
			Map<String, TradeRecord> now = latestTrades(f.store);
			assertTrue(now.get("again").isExcluded());
			assertTrue(now.get("again").getExtra(), now.get("again").getExtra().contains("\"v1dup\":\"b9\""));
			assertFalse(now.get("missed").isExcluded());
			assertFalse(now.get("b9").isExcluded());
		}
	}

	private static OfferEvent fromGeHistory(String uuid, long price, long t)
	{
		return new OfferEvent(uuid, true, 100, 10, price, Instant.ofEpochMilli(t), -1, GrandExchangeOfferState.BOUGHT, -1, 5, 10, null, false,
			NAME, null, price, 0, null);
	}

	@Test
	public void deletedIn20StaysDeletedWhenTheFileStillHasIt() throws Exception
	{
		try (Fixture f = new Fixture(v1Account()))
		{
			AccountData before = readV1(f.root);
			f.store.append(Arrays.asList(latestTrades(f.store).get("b2").toBuilder().deleted(true)
				.modifiedAt(f.clock.get()).build()));
			// 1.x rewrites its older copy (still holding b2) before 2.0 flushed
			writeAs1x(f.root, before, f.clock.get() + 5000);
			f.sync.writeNow(false);
			assertTrue(latestTrades(f.store).get("b2").isDeleted());
			assertNull(find(readV1(f.root), "b2"));
		}
	}

	@Test
	public void massDeletionIsHeld() throws Exception
	{
		try (Fixture f = new Fixture(v1Account()))
		{
			AccountData d = readV1(f.root);
			d.getTrades().forEach(item -> item.getHistory().getCompressedOfferEvents().removeIf(o -> o.getUuid()
				.startsWith("b")));
			writeAs1x(f.root, d, f.clock.get() + 1000);
			ConversionReport r = f.sync.checkForExternalChanges();
			assertEquals(12, r.deletionsHeld);
			assertEquals(0, r.deletions);
			assertTrue(latestTrades(f.store).values().stream().noneMatch(TradeRecord::isDeleted));
		}
	}

	@Test
	public void unreadableV1FileIsNeverOverwritten() throws Exception
	{
		try (Fixture f = new Fixture(v1Account()))
		{
			byte[] whole = Files.readAllBytes(f.file);
			byte[] torn = Arrays.copyOf(whole, whole.length / 2);
			Files.write(f.file, torn);
			// matches the recorded size/mtime/sha? no: it changed, so the re-import fails loudly first
			f.store.append(Arrays.asList(trade("z", 400, true, 1, 10, f.clock.get()),
				fill("z", 0, 400, true, 1, 10, f.clock.get())));
			try
			{
				f.sync.writeNow(false);
				fail("a torn v1 file must not be imported");
			}
			catch (java.io.IOException | RuntimeException expected)
			{
				// reported to the caller
			}
			assertArrayEquals(torn, Files.readAllBytes(f.file));
			assertNotNull(latestTrades(f.store).get("z"));
		}
	}

	@Test
	public void deletedV1FileIsNotRecreated() throws Exception
	{
		try (Fixture f = new Fixture(v1Account()))
		{
			Files.delete(f.file);
			f.store.append(Arrays.asList(trade("z", 400, true, 1, 10, f.clock.get()),
				fill("z", 0, 400, true, 1, 10, f.clock.get())));
			assertFalse(f.sync.writeNow(false));
			assertFalse(Files.exists(f.file));
		}
	}

	/**
	 * WP1: the file is frozen (state confirmed, which older 2.0 builds read as "stop dual-writing"); only the escape
	 * hatch writes it, and only what 2.0 recorded since.
	 */
	@Test
	public void aFrozenFileIsWrittenOnlyOnRequest() throws Exception
	{
		try (Fixture f = new Fixture(v1Account()))
		{
			assertTrue(f.sync.freeze());
			assertFalse("frozen once", f.sync.freeze());
			assertTrue(f.store.state().isMigrationConfirmed());
			assertFalse("frozen isn't the user's confirmation", f.sync.isConfirmedByUser());
			assertTrue(f.sync.isLinked());
			String sha = f.sha();
			f.store.append(Arrays.asList(trade("z", 400, true, 1, 10, f.clock.get()),
				fill("z", 0, 400, true, 1, 10, f.clock.get())));
			assertEquals("nothing writes it by itself", sha, f.sha());
			assertTrue(f.sync.writeNow(false));
			assertNotNull(find(readV1(f.root), "z"));
			assertFalse("nothing new", f.sync.writeNow(false));
			f.sync.confirm();
			assertTrue(f.sync.isConfirmedByUser());
		}
	}

	@Test
	public void writesSurviveARestartBeforeTheFlush() throws Exception
	{
		Fixture f = new Fixture(v1Account());
		f.store.append(Arrays.asList(trade("z", 400, true, 1, 10, f.clock.get()),
			fill("z", 0, 400, true, 1, 10, f.clock.get())));
		f.close(); // "crash" before any flush
		try (ProfileStore p = new ProfileStore(f.root, options(f.clock)))
		{
			AccountStore s = p.account(HASH);
			assertTrue(s.tryAcquireLease());
			assertTrue(new V1Sync(s, f.root, RuneLiteAPI.GSON).writeNow(false));
			assertNotNull(find(readV1(f.root), "z"));
		}
	}

	/** Corpus: converting then flushing without changes keeps every real file byte-identical. */
	@Test
	public void corpusFilesStayByteIdentical() throws Exception
	{
		Corpus.assumePresent();
		for (String account : Corpus.ACCOUNTS)
		{
			Filepath root = Corpus.gameRootWith(account);
			String sha = V1Converter.sha256(root.joinSegment(account + ".json"));
			StoreOptions opts = StoreOptions.builder().fsync(false).build();
			try (ProfileStore p = new ProfileStore(root, opts))
			{
				V1Converter.convert(p, account + ".json", Corpus.hashOf(account), account, "osrs", null);
			}
			try (ProfileStore p = new ProfileStore(root, opts))
			{
				AccountStore s = p.account(Corpus.hashOf(account));
				assertTrue(s.tryAcquireLease());
				V1Sync sync = new V1Sync(s, root, RuneLiteAPI.GSON);
				assertFalse(sync.writeNow(false));
			}
			assertEquals(account, sha, V1Converter.sha256(root.joinSegment(account + ".json")));
		}
	}

	static List<LedgerRecord> list(LedgerRecord... r)
	{
		return new ArrayList<>(Arrays.asList(r));
	}
}
