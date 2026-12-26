package com.flippingutilities.v2.storage;

import com.flippingutilities.db.TradePersister;
import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.FlippingItem;
import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.storage.v1.ConversionReport;
import com.flippingutilities.v2.storage.v1.V1Converter;
import com.flippingutilities.v2.storage.v1.V1Sync;
import java.io.BufferedReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import net.runelite.api.GrandExchangeOfferState;
import net.runelite.client.util.Filepath;
import net.runelite.http.api.RuneLiteAPI;
import org.junit.Test;

import static com.flippingutilities.v2.storage.TestRecords.*;
import static org.junit.Assert.*;

/**
 * Regression tests for the 2.0 → 1.x → 2.0 round trip findings of the v2.0 data-safety review: M1 (one future-dated
 * v1 offer stopped dual-write and the next round trip deleted live trades), M2 (an empty or older v1 file deleted
 * history), M3 (held deletions were forgotten). A re-import never deletes: what 1.x removed waits for the user.
 */
public class V1RoundTripRegressionTest
{
	/** Deletes the temp folders each test creates. */
	@org.junit.Rule
	public final TempDirs tempDirs = new TempDirs();

	private static final String NAME = "Some Name";
	private static final String HASH = "777";

	private static OfferEvent offer(String uuid, int itemId, boolean buy, int filled, long price, long t, int slot,
		GrandExchangeOfferState state)
	{
		return new OfferEvent(uuid, buy, itemId, filled, price, Instant.ofEpochMilli(t), slot, state, 100, 5, filled,
			null, false, NAME, null, price, 0, null);
	}

	/** {@code pairs} buy/sell pairs; optionally one extra sell dated {@code futureAt}. */
	private static AccountData account(int pairs, Long futureAt)
	{
		AccountData d = new AccountData();
		FlippingItem item = new FlippingItem(100, "Item", 100, NAME);
		d.getTrades().add(item);
		for (int i = 0; i < pairs; i++)
		{
			long t = T0 + i * DAY;
			item.getHistory().getCompressedOfferEvents().add(offer("b" + i, 100, true, 10, 101, t, 1,
				GrandExchangeOfferState.BOUGHT));
			item.getHistory().getCompressedOfferEvents().add(offer("s" + i, 100, false, 10, 120, t + 3600_000, 1,
				GrandExchangeOfferState.SOLD));
		}
		if (futureAt != null)
		{
			item.getHistory().getCompressedOfferEvents().add(offer("future", 100, false, 1, 120, futureAt, 4,
				GrandExchangeOfferState.SOLD));
		}
		d.setLastStoredAt(Instant.ofEpochMilli(T0));
		return d;
	}

	private static final class Fx implements AutoCloseable
	{
		final AtomicLong clock = new AtomicLong(T0 + 20 * DAY);
		final Filepath root;
		final Path file;
		final ProfileStore profile;
		final AccountStore store;
		final V1Sync sync;

		Fx(AccountData d) throws Exception
		{
			root = tempRoot("roundtrip");
			new TradePersister(RuneLiteAPI.GSON, root).writeToFile(NAME, d);
			file = path(root).resolve(NAME + ".json");
			try (ProfileStore p = new ProfileStore(root, options(clock)))
			{
				V1Converter.convert(p, NAME + ".json", HASH, NAME, "osrs", null);
			}
			profile = new ProfileStore(root, options(clock));
			store = profile.account(HASH);
			assertTrue(store.tryAcquireLease());
			sync = new V1Sync(store, root, RuneLiteAPI.GSON);
		}

		AccountData read() throws Exception
		{
			try (BufferedReader r = Files.newBufferedReader(file))
			{
				return RuneLiteAPI.GSON.fromJson(r, AccountData.class);
			}
		}

		void writeAs1x(AccountData d, long mtime) throws Exception
		{
			new TradePersister(RuneLiteAPI.GSON, root).writeToFile(NAME, d);
			Files.setLastModifiedTime(file, FileTime.fromMillis(mtime));
		}

		Map<String, TradeRecord> latest() throws Exception
		{
			Map<String, TradeRecord> m = new HashMap<>();
			store.loadAll(e ->
			{
				if (e.getRecord() instanceof TradeRecord)
				{
					m.put(((TradeRecord) e.getRecord()).getId(), (TradeRecord) e.getRecord());
				}
			});
			return m;
		}

		long deleted() throws Exception
		{
			return latest().values().stream().filter(TradeRecord::isDeleted).count();
		}

		@Override
		public void close()
		{
			profile.close();
		}
	}

	private static boolean has(AccountData d, String uuid)
	{
		for (FlippingItem i : d.getTrades())
		{
			for (OfferEvent o : i.getHistory().getCompressedOfferEvents())
			{
				if (uuid.equals(o.getUuid()))
				{
					return true;
				}
			}
		}
		return false;
	}

	/** M1: a v1 offer dated a year ahead (a wrong PC clock once) neither stops dual-write nor deletes live trades. */
	@Test
	public void aFutureDatedOfferKeepsDualWriteAndTheRoundTripLosesNothing() throws Exception
	{
		try (Fx f = new Fx(account(5, T0 + 400 * DAY)))
		{
			long now = f.clock.get();
			f.store.append(Arrays.asList(trade("live", 200, true, 3, 300, now), fill("live", 0, 200, true, 3, 300, now)));
			assertTrue(f.sync.writeNow(false));
			AccountData v1 = f.read();
			assertTrue("the live trade is dual-written", has(v1, "live"));

			// the user goes to 1.x, which records one trade and saves the file
			v1.getTrades().get(0).getHistory().getCompressedOfferEvents().add(offer("x1", 100, true, 2, 99,
				now + DAY, 2, GrandExchangeOfferState.BOUGHT));
			f.writeAs1x(v1, now + DAY);
			f.clock.addAndGet(2 * DAY);
			ConversionReport r = f.sync.checkForExternalChanges();
			assertNotNull(r);
			assertEquals(1, r.newTrades);
			assertFalse("the live trade survives", f.latest().get("live").isDeleted());
			assertTrue(f.latest().containsKey("x1"));
			assertEquals(0, f.deleted());
		}
	}

	/** M2: an empty v1 file (1.x saved an empty account) deletes nothing; the removals wait for the user. */
	@Test
	public void anEmptyFileDeletesNothing() throws Exception
	{
		try (Fx f = new Fx(account(5, null)))
		{
			f.writeAs1x(new AccountData(), f.clock.get() + 1000);
			ConversionReport r = f.sync.checkForExternalChanges();
			assertNotNull(r);
			assertEquals(0, r.deletions);
			assertEquals(10, r.deletionsHeld);
			assertEquals(0, f.deleted());
			assertEquals(10, f.sync.pendingDeletions().size());
		}
	}

	/**
	 * M2: an older copy of the file (restored from a backup, or a 1.x client that loaded it before 2.0's write) deletes
	 * nothing either. Its stamp says which file it was loaded from, so what 2.0 wrote after that is written back, not
	 * held (multi-client.md, "Other plugin versions").
	 */
	@Test
	public void anOlderFileDeletesNothing() throws Exception
	{
		try (Fx f = new Fx(account(3, null)))
		{
			AccountData old = f.read();
			long now = f.clock.get();
			f.store.append(Arrays.asList(trade("v2a", 200, true, 3, 300, now), fill("v2a", 0, 200, true, 3, 300, now)));
			assertTrue(f.sync.writeNow(false));
			f.writeAs1x(old, now + 1000); // the copy from before 2.0's trade
			ConversionReport r = f.sync.checkForExternalChanges();
			assertFalse(f.latest().get("v2a").isDeleted());
			assertEquals("only missing from an older copy", Collections.emptyList(), f.sync.pendingDeletions());
			assertEquals(1, r.writtenBack);
			assertTrue(f.sync.writeBackCount() > 0);
			assertTrue(f.sync.writeNow(false));
			assertTrue("written back", f.read().getTrades().stream()
				.anyMatch(i -> i.getHistory().getCompressedOfferEvents().stream().anyMatch(o -> "v2a".equals(o.getUuid()))));
			assertFalse(f.sync.writeBackCount() > 0);
		}
	}

	/** M2: an older copy whose origin is unknown (its stamp isn't one 2.0 wrote) holds what it lacks for the user. */
	@Test
	public void anOlderFileOfUnknownOriginHoldsWhatItLacks() throws Exception
	{
		try (Fx f = new Fx(account(3, null)))
		{
			AccountData old = f.read();
			old.setLastModifiedAt(java.time.Instant.ofEpochMilli(12345));
			long now = f.clock.get();
			f.store.append(Arrays.asList(trade("v2a", 200, true, 3, 300, now), fill("v2a", 0, 200, true, 3, 300, now)));
			assertTrue(f.sync.writeNow(false));
			f.writeAs1x(old, now + 1000);
			f.sync.checkForExternalChanges();
			assertFalse(f.latest().get("v2a").isDeleted());
			assertEquals(Arrays.asList("v2a"), f.sync.pendingDeletions());
		}
	}

	/** An order with nothing filled is recorded for the other PCs only: the file doesn't get it, and nobody asks whether 1.x removed it. */
	@Test
	public void anOrderWithNothingFilledIsntWritten() throws Exception
	{
		try (Fx f = new Fx(account(3, null)))
		{
			long now = f.clock.get();
			TradeRecord none = trade("v2none", 200, true, 0, 0, now).toBuilder().totalQty(10L).slot(1).build();
			f.store.append(Arrays.asList(none.toBuilder().state(com.flippingutilities.v2.model.TradeState.ACTIVE).build(), none.toBuilder().id("v2over").build(),
				trade("v2a", 201, true, 3, 300, now), fill("v2a", 0, 201, true, 3, 300, now)));
			assertTrue(f.sync.writeNow(false));
			AccountData written = f.read();
			assertTrue(written.getTrades().stream().anyMatch(i -> i.getItemId() == 201));
			assertTrue(written.getTrades().stream().noneMatch(i -> i.getItemId() == 200));
			assertTrue(written.getLastOffers().values().stream().noneMatch(o -> o.getItemId() == 200));
			f.writeAs1x(written, now + 1000);
			f.sync.checkForExternalChanges();
			assertTrue(f.sync.pendingDeletions().isEmpty());
			assertFalse(f.latest().get("v2none").isDeleted());
		}
	}

	/** A trade the copy held (2.0 wrote it before the copy was loaded) and 1.x then removed is held, not written back. */
	@Test
	public void aTradeRemovedFromACurrentCopyIsHeld() throws Exception
	{
		try (Fx f = new Fx(account(3, null)))
		{
			long now = f.clock.get();
			f.store.append(Arrays.asList(trade("v2a", 200, true, 3, 300, now), fill("v2a", 0, 200, true, 3, 300, now)));
			assertTrue(f.sync.writeNow(false));
			AccountData current = f.read();
			current.getTrades().forEach(i -> i.getHistory().getCompressedOfferEvents().removeIf(o -> "v2a".equals(o.getUuid())));
			f.writeAs1x(current, now + 1000);
			ConversionReport r = f.sync.checkForExternalChanges();
			assertEquals(Arrays.asList("v2a"), f.sync.pendingDeletions());
			assertEquals(0, r.writtenBack);
		}
	}

	/** M3: held deletions are remembered (not marked synced and forgotten); "Keep them" writes them back. */
	@Test
	public void heldDeletionsAreRememberedAndKeepWritesThemBack() throws Exception
	{
		try (Fx f = new Fx(account(15, null)))
		{
			f.writeAs1x(new AccountData(), f.clock.get() + 1000);
			ConversionReport r1 = f.sync.checkForExternalChanges();
			assertEquals(30, r1.deletionsHeld);
			assertNull("nothing new in the file", f.sync.checkForExternalChanges());
			assertEquals("still waiting for the user", 30, f.sync.pendingDeletions().size());

			assertEquals(30, f.sync.keepPendingDeletions());
			assertTrue(f.sync.pendingDeletions().isEmpty());
			assertTrue(f.sync.writeNow(false));
			AccountData v1 = f.read();
			int n = v1.getTrades().stream().mapToInt(i -> i.getHistory().getCompressedOfferEvents().size()).sum();
			assertEquals("every kept trade is back in the file", 30, n);
			assertTrue(f.sync.isCurrent());
		}
	}

	/** M3: "Delete them too" deletes exactly the held trades, once. */
	@Test
	public void applyingHeldDeletionsDeletesThem() throws Exception
	{
		try (Fx f = new Fx(account(15, null)))
		{
			AccountData d = f.read();
			d.getTrades().get(0).getHistory().getCompressedOfferEvents().removeIf(o -> o.getUuid().startsWith("s"));
			f.writeAs1x(d, f.clock.get() + 1000);
			f.sync.checkForExternalChanges();
			assertEquals(15, f.sync.pendingDeletions().size());
			assertFalse("redo refuses while deletions wait", f.sync.isCurrent());
			assertEquals(15, f.sync.applyPendingDeletions());
			assertEquals(15, f.deleted());
			assertTrue(f.sync.pendingDeletions().isEmpty());
			assertEquals(0, f.sync.applyPendingDeletions());
		}
	}
}
