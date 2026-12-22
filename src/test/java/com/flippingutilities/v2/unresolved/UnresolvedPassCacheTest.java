package com.flippingutilities.v2.unresolved;

import com.flippingutilities.v2.ledger.InMemoryLedgerStore;
import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.GroupRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.ui.model.AccountScope;
import java.io.IOException;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import org.junit.Test;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.A;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.B;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.D;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.H;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.T;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * The pass cache ({@link PassCache}): a start after one with the same ledger takes phase 1's results from the cache and
 * shows exactly what a fresh scan shows; each thing the detectors read makes the items it concerns (or everything)
 * scanned again; a broken file or a follower never changes what is shown. And the lean backlog rows: their full form
 * comes back from the item for the detail page.
 */
public class UnresolvedPassCacheTest
{
	static final int TORVA_DMG = 26378, BANDOS = 26394, TORVA = 26384, WHIP = 4151, SCYTHE = 22325, AGS = 11802, BREW3 = 6687, BREW4 = 6685, TBOW = 20997;

	/** A backlog of every kind (pre-2.0 trades) plus one 2.0-era missing buy, 40 days later. */
	static UnresolvedKit profile()
	{
		UnresolvedKit k = new UnresolvedKit();
		// recipe: a Torva repair from parts bought the week before
		k.trade(A, TORVA_DMG, true, 1, 300_000_000L, T, true);
		k.trade(A, BANDOS, true, 2, 10_000_000L, T + H, true);
		k.trade(A, TORVA, false, 1, 380_000_000L, T + D, true);
		// missing buy: two sales, one buy
		k.trade(A, WHIP, true, 1, 1_600_000L, T, true);
		k.trade(A, WHIP, false, 1, 1_700_000L, T + H, true);
		k.trade(A, WHIP, false, 1, 1_800_000L, T + 2 * H, true);
		// long held
		k.trade(A, SCYTHE, true, 1, 1_100_000_000L, T, true);
		// cross-account: Alt sells an AGS Main bought two days before and still holds
		k.trade(A, AGS, true, 1, 20_000_000L, T + 2 * D, true);
		k.trade(B, AGS, false, 1, 22_000_000L, T + 4 * D, true);
		// a 2.0-era missing buy (never cached: live rows are checked during the scan)
		k.trade(B, BREW3, true, 1, 5_000L, T + 30 * D, false);
		k.trade(B, BREW3, false, 2, 6_000L, T + 31 * D, false);
		k.clock.set(T + 40 * D);
		return k;
	}

	static UnresolvedService service(UnresolvedKit k, PassCache.Store cache)
	{
		return service(k, cache, o -> { });
	}

	static UnresolvedService service(UnresolvedKit k, PassCache.Store cache, Consumer<UnresolvedService.Options.OptionsBuilder> tweak)
	{
		UnresolvedService.Options.OptionsBuilder b = k.options().passCache(cache);
		tweak.accept(b);
		UnresolvedService s = new UnresolvedService(k.engine, b.build());
		s.fullPass();
		return s;
	}

	/** What the view shows of a suggestion: every number, text and answer a list, group or bulk reads. */
	static String describe(Suggestion s)
	{
		StringBuilder b = new StringBuilder(s.getKey()).append('|').append(s.getKind()).append('|').append(s.getItemName()).append('|')
			.append(s.getQty()).append('|').append(s.getUncovered()).append('|').append(s.getAtMs()).append('|').append(s.getStake())
			.append('|').append(s.getValueNow()).append('|').append(s.getGuessText()).append('|').append(s.getGuessResult()).append('|')
			.append(s.getGroup()).append('|').append(s.getGuessChoice()).append('|').append(s.getConfidence()).append('|')
			.append(s.isUnchecked()).append('|').append(s.isLive()).append('|').append(s.getAnchors()).append('|').append(s.getCheckId())
			.append('|').append(s.getClaims());
		for (Choice c : s.getChoices())
		{
			b.append('|').append(c.getId()).append(':').append(c.getProfitDelta()).append(':').append(c.getInput()).append(':')
				.append(c.isDeferred() || !c.getRecords().isEmpty());
		}
		return b.toString();
	}

	static List<String> describe(UnresolvedService s)
	{
		List<String> out = new ArrayList<>();
		s.view().getSuggestions().forEach(x -> out.add(describe(x)));
		return out;
	}

	/** The cached service shows what a service without a cache shows on the same ledger. */
	static void assertSameAsFresh(UnresolvedKit k, UnresolvedService cached, Consumer<UnresolvedService.Options.OptionsBuilder> tweak)
	{
		UnresolvedService fresh = service(k, null, tweak);
		assertEquals(describe(fresh), describe(cached));
		assertEquals(0, cached.scanErrors.get());
	}

	static int items(UnresolvedService s)
	{
		return s.getPassStats().getItems();
	}

	@Test
	public void aSecondStartTakesEveryPreTwoResultFromTheCacheAndShowsTheSame()
	{
		UnresolvedKit k = profile();
		PassCache.Store cache = PassCache.memory(k.store);
		UnresolvedService first = service(k, cache);
		assertEquals(0, first.getPassStats().getCached());
		assertEquals("no cache file for an account", first.getPassStats().getCacheMiss());
		assertTrue(first.view().getSuggestions().stream().anyMatch(s -> s.getDetector().equals(Det.RECIPE)));
		assertTrue(first.view().getSuggestions().stream().anyMatch(s -> s.getDetector().equals(Det.MISSING_BUY) && s.isLive()));
		assertTrue(first.view().getSuggestions().stream().anyMatch(s -> s.getDetector().equals(Det.CROSS_ACCOUNT)));
		assertTrue(first.view().getSuggestions().stream().anyMatch(s -> s.getDetector().equals(Det.STALE)));

		UnresolvedService second = service(k, cache);
		assertNull(second.getPassStats().getCacheMiss());
		assertEquals(describe(first), describe(second));
		// every account+item but the 2.0-era one (Alt's brews) came from the cache
		assertEquals(1, second.lastScanned.cardinality());
		assertTrue(second.lastScanned.get(BREW3));
		assertEquals(items(second) - 1, second.getPassStats().getCached());
		assertSameAsFresh(k, second, o -> { });
	}

	@Test
	public void aNewLineOnAnItemRescansThatItemOnly()
	{
		UnresolvedKit k = profile();
		PassCache.Store cache = PassCache.memory(k.store);
		service(k, cache);
		k.trade(A, WHIP, false, 1, 1_900_000L, T + 41 * D, true);
		k.clock.set(T + 42 * D);
		UnresolvedService again = service(k, cache);
		assertTrue(again.lastScanned.get(WHIP));
		assertFalse(again.lastScanned.get(TORVA));
		assertFalse(again.lastScanned.get(SCYTHE));
		assertSameAsFresh(k, again, o -> { });
	}

	@Test
	public void theEngineCheckOfALiveSureGuessIsKeptWhileItsItemsAreUnchanged()
	{
		UnresolvedKit k = profile();
		// Main sells brew(4)s decanted from brew(3)s bought the hour before (2.0 era: the sure guess is checked in the scan)
		k.trade(A, BREW3, true, 8, 6_000L, T + 31 * D - H, false);
		k.trade(A, BREW4, false, 3, 9_000L, T + 31 * D, false);
		PassCache.Store cache = PassCache.memory(k.store);
		UnresolvedService first = service(k, cache);
		long checks = first.verifiedSure.get() + first.demotedSure.get();
		assertTrue("the live sure guess is checked in the scan", checks > 0);

		UnresolvedService second = service(k, cache);
		assertTrue(second.lastScanned.get(BREW4));
		assertEquals("its check comes from the cache", 0, second.verifiedSure.get() + second.demotedSure.get());
		assertEquals(describe(first), describe(second));
		assertSameAsFresh(k, second, o -> { });

		// a new buy of the input: checked again
		k.trade(A, BREW3, true, 1, 6_000L, T + 32 * D, false);
		UnresolvedService third = service(k, cache);
		assertTrue(third.verifiedSure.get() + third.demotedSure.get() > 0);
		assertSameAsFresh(k, third, o -> { });
	}

	@Test
	public void aBrokenOrderRemovalPreviewIsKeptWhileItsItemsAreUnchanged()
	{
		UnresolvedKit k = profile();
		// a double import: two identical buys, one sale of one unit
		k.trade(A, TBOW, true, 1, 1_500_000_000L, T, true);
		k.trade(A, TBOW, true, 1, 1_500_000_000L, T, true);
		k.trade(A, TBOW, false, 1, 1_600_000_000L, T + D, true);
		PassCache.Store cache = PassCache.memory(k.store);
		UnresolvedService first = service(k, cache);
		assertTrue(first.view().getSuggestions().stream().anyMatch(s -> Det.BROKEN.equals(s.getDetector())));
		assertEquals(1, first.getPassStats().getRemovals());

		UnresolvedService second = service(k, cache);
		assertTrue("its item is scanned again (cheap)", second.lastScanned.get(TBOW));
		assertEquals("the preview comes from the cache", 0, second.getPassStats().getRemovals());
		assertEquals(describe(first), describe(second));
		assertSameAsFresh(k, second, o -> { });

		// another sale of it: the item's signature changed, so the removal is previewed again
		k.trade(A, TBOW, false, 1, 1_700_000_000L, T + 2 * D, true);
		UnresolvedService third = service(k, cache);
		assertEquals(1, third.getPassStats().getRemovals());
		assertSameAsFresh(k, third, o -> { });
	}

	@Test
	public void aLateLineInAnEarlierMonthRescansItsItem()
	{
		UnresolvedKit k = profile();
		PassCache.Store cache = PassCache.memory(k.store);
		service(k, cache);
		// a January trade arriving in February (e.g. late data): appended to January's journal, which already has lines
		k.trade(A, WHIP, false, 1, 1_900_000L, T + 5 * D, true);
		UnresolvedService again = service(k, cache);
		assertTrue(again.lastScanned.get(WHIP));
		assertFalse(again.lastScanned.get(SCYTHE));
		assertSameAsFresh(k, again, o -> { });
	}

	@Test
	public void aNewLineOnARecipeInputRescansItsProducts()
	{
		UnresolvedKit k = profile();
		PassCache.Store cache = PassCache.memory(k.store);
		service(k, cache);
		k.trade(A, BANDOS, true, 1, 10_000_000L, T + 41 * D, true);
		k.clock.set(T + 42 * D);
		UnresolvedService again = service(k, cache);
		assertTrue(again.lastScanned.get(BANDOS));
		assertTrue("the product of a changed input", again.lastScanned.get(TORVA));
		assertFalse(again.lastScanned.get(WHIP));
		assertSameAsFresh(k, again, o -> { });
	}

	@Test
	public void anAnswerOnAnItemRescansIt()
	{
		UnresolvedKit k = profile();
		PassCache.Store cache = PassCache.memory(k.store);
		UnresolvedService first = service(k, cache);
		Suggestion whip = first.view().getSuggestions().stream().filter(s -> s.getItemId() == WHIP).findFirst().get();
		first.dismiss(whip.getKey());
		UnresolvedService again = service(k, cache);
		assertTrue(again.lastScanned.get(WHIP));
		assertFalse(again.lastScanned.get(TORVA));
		assertNull(again.view().get(whip.getKey()));
		assertSameAsFresh(k, again, o -> { });
	}

	@Test
	public void theCatalogTheDetectorVersionTheTimeZoneAndGroupsRescanEverything()
	{
		List<Consumer<UnresolvedService.Options.OptionsBuilder>> settings = new ArrayList<>();
		settings.add(o -> o.recipes(new RecipeIndex(() -> null)));
		settings.add(o -> o.detectorVersion(Det.VERSION + 1));
		settings.add(o -> o.zone(ZoneId.of("Europe/Paris")));
		for (Consumer<UnresolvedService.Options.OptionsBuilder> tweak : settings)
		{
			UnresolvedKit k = profile();
			PassCache.Store cache = PassCache.memory(k.store);
			service(k, cache);
			UnresolvedService again = service(k, cache, tweak);
			assertEquals(0, again.getPassStats().getCached());
			assertEquals("cache made under other settings", again.getPassStats().getCacheMiss());
			assertSameAsFresh(k, again, tweak);
		}
		// account groups (profile records): which lots an item's sales share
		UnresolvedKit k = profile();
		PassCache.Store cache = PassCache.memory(k.store);
		service(k, cache);
		k.engine.append(A, Collections.singletonList(GroupRecord.builder().id("g1").name("g").member(A).member(B).modifiedAt(T + 40 * D)
			.build())).join();
		UnresolvedService again = service(k, cache);
		assertEquals(0, again.getPassStats().getCached());
		assertSameAsFresh(k, again, o -> { });
	}

	@Test
	public void namesAndPricesTheScanReadRescanTheItemsThatReadThem()
	{
		UnresolvedKit k = profile();
		PassCache.Store cache = PassCache.memory(k.store);
		service(k, cache);
		// an item name
		Consumer<UnresolvedService.Options.OptionsBuilder> renamed = o -> o.itemNames(i -> i == WHIP ? "Whip" : UnresolvedKit.NAMES.getOrDefault(i, "Item " + i));
		UnresolvedService again = service(k, cache, renamed);
		assertTrue(again.lastScanned.get(WHIP));
		assertFalse(again.lastScanned.get(TORVA));
		assertSameAsFresh(k, again, renamed);
		service(k, cache); // the cache as the usual names make it
		// an account name: Alt's AGS sale says "bought on Main"
		Consumer<UnresolvedService.Options.OptionsBuilder> other = o -> o.accountNames(a -> a.equals(A) ? "Primary" : "Alt");
		again = service(k, cache, other);
		assertTrue(again.lastScanned.get(AGS));
		assertFalse(again.lastScanned.get(WHIP));
		assertSameAsFresh(k, again, other);
		// a price the scan doesn't read: the whip rows' worth now is read live, never kept
		service(k, cache);
		k.prices.put(WHIP, 2_000_000L);
		again = service(k, cache);
		assertFalse(again.lastScanned.get(WHIP));
		assertSameAsFresh(k, again, o -> { });
		Suggestion whip = again.suggestions(AccountScope.ALL, null).stream().filter(s -> s.getItemId() == WHIP).findFirst().get();
		assertNull("phase 1 keeps no price", whip.getValueNow());
		long tax = com.flippingutilities.v2.model.Tax.taxFor(WHIP, 2_000_000L, k.clock.get());
		assertEquals(Long.valueOf(whip.getQty() * (2_000_000L - tax)), again.worthNow(whip));
		k.prices.put(WHIP, 2_100_000L);
		tax = com.flippingutilities.v2.model.Tax.taxFor(WHIP, 2_100_000L, k.clock.get());
		assertEquals(Long.valueOf(whip.getQty() * (2_100_000L - tax)), again.worthNow(whip));
		k.prices.remove(WHIP);
		assertNull(again.worthNow(whip));
	}

	/**
	 * A dismantle's guess splits its cost by the pieces' rounded prices: a move of a few percent changes nothing it
	 * read (the kept result stays), a large one rescans the item and the split follows.
	 */
	@Test
	public void aSplitByValueReadsRoundedPrices()
	{
		int staff = 12902, fang = 12932, sotd = 11791;
		UnresolvedKit k = new UnresolvedKit();
		k.trade(A, staff, true, 1, 10_000_000L, T, true);
		k.trade(A, fang, false, 1, 6_000_000L, T + D, true);
		k.clock.set(T + 40 * D);
		k.prices.put(fang, 6_000_000L);
		k.prices.put(sotd, 3_000_000L);
		PassCache.Store cache = PassCache.memory(k.store);
		UnresolvedService first = service(k, cache);
		String guess = first.suggestions(AccountScope.ALL, null).stream().filter(s -> s.getItemId() == fang).findFirst().get().getGuessText();
		k.prices.put(fang, 6_120_000L); // +2%
		UnresolvedService again = service(k, cache);
		assertFalse("a small move keeps the result", again.lastScanned.get(fang));
		assertSameAsFresh(k, again, o -> { });
		k.prices.put(fang, 12_000_000L);
		again = service(k, cache);
		assertTrue("a large move rescans", again.lastScanned.get(fang));
		assertSameAsFresh(k, again, o -> { });
		assertNotNull(guess);
	}

	@Test
	public void priceBucketsAreStableAndClose()
	{
		assertNull(PriceBuckets.bucket(null));
		assertEquals(Long.valueOf(1), PriceBuckets.bucket(1L));
		assertEquals(Long.valueOf(0), PriceBuckets.bucket(0L));
		for (long p : new long[]{2, 3, 7, 100, 999, 12_345, 6_000_000, 1_100_000_000L, Integer.MAX_VALUE})
		{
			long b = PriceBuckets.bucket(p);
			assertTrue(p + " -> " + b, Math.abs(b - p) <= Math.max(1, p * 0.045));
			assertEquals("a bucket is its own bucket", Long.valueOf(b), PriceBuckets.bucket(b));
		}
		assertEquals(PriceBuckets.bucket(6_000_000L), PriceBuckets.bucket(6_050_000L));
	}

	@Test
	public void aKeptResultWhoseLedgerSignatureChangedIsScanned() throws IOException
	{
		UnresolvedKit k = profile();
		Map<String, byte[]> files = new ConcurrentHashMap<>();
		PassCache.Store cache = PassCache.store(k.store, PassCache.memoryFiles(files), () -> true);
		service(k, cache);
		// the whip's open lots or index rows as the next start would see them differ from what was kept
		PassCache.Loaded l = PassCache.decode(files.get(A), new Suggestion.Interner());
		List<PassCache.Entry> entries = new ArrayList<>();
		for (PassCache.Entry e : l.entries.values())
		{
			entries.add(e.item != WHIP ? e : new PassCache.Entry(e.item, e.signature + 1, e.lookups, e.lookupDigest, e.legacy, e.rows));
		}
		files.put(A, PassCache.encode(l.global, l.tail, entries, l.removals, l.checks));
		UnresolvedService again = service(k, cache);
		assertTrue(again.lastScanned.get(WHIP));
		assertFalse(again.lastScanned.get(TORVA));
		assertSameAsFresh(k, again, o -> { });
	}

	@Test
	public void anUnreadableOrMissingFileScansEverythingAndShowsTheSame()
	{
		UnresolvedKit k = profile();
		Map<String, byte[]> files = new ConcurrentHashMap<>();
		PassCache.Store cache = PassCache.store(k.store, PassCache.memoryFiles(files), () -> true);
		service(k, cache);
		files.put(A, new byte[]{1, 2, 3});
		UnresolvedService again = service(k, cache);
		assertEquals(0, again.getPassStats().getCached());
		assertTrue(again.getPassStats().getCacheMiss(), again.getPassStats().getCacheMiss().startsWith("unreadable"));
		assertSameAsFresh(k, again, o -> { });
		// one account's file gone: nothing kept is used (the other accounts' tails don't bound what changed on it)
		files.remove(B);
		again = service(k, cache);
		assertEquals(0, again.getPassStats().getCached());
		assertSameAsFresh(k, again, o -> { });
		// and the next start uses what that pass wrote
		again = service(k, cache);
		assertTrue(again.getPassStats().getCached() > 0);
	}

	@Test
	public void aFollowerReadsTheCacheButNeverWritesIt()
	{
		UnresolvedKit k = profile();
		Map<String, byte[]> files = new ConcurrentHashMap<>();
		UnresolvedService follower = service(k, PassCache.store(k.store, PassCache.memoryFiles(files), () -> false));
		assertTrue(files.isEmpty());
		service(k, PassCache.store(k.store, PassCache.memoryFiles(files), () -> true));
		byte[] written = files.get(A).clone();
		follower = service(k, PassCache.store(k.store, PassCache.memoryFiles(files), () -> false));
		assertTrue(follower.getPassStats().getCached() > 0);
		assertArrayEquals(written, files.get(A));
		assertSameAsFresh(k, follower, o -> { });
	}

	@Test
	public void aChoiceLineWithoutItemsInTheTailRescansEverything() throws IOException
	{
		InMemoryLedgerStore store = new InMemoryLedgerStore();
		store.append(A, Collections.singletonList(StoredRecord.of(T, new int[]{WHIP}, DecisionRecord.builder().id("d1").account(A)
			.type(DecisionType.DISMISS).op(DecisionOp.NONE).itemId(WHIP).key("missing-buy:4151:x").madeAt(T).origin(Origin.USER).build())));
		PassCache.Changes c = PassCache.changes(store, Collections.singletonList(A), Collections.emptyMap(), T);
		assertEquals(Collections.singleton(WHIP), c.items);
		assertFalse(c.everything);
		PassCache.Tail tail = c.tails.get(A);
		assertNotNull(tail);
		store.append(A, Collections.singletonList(StoredRecord.of(T + 1, new int[0], DecisionRecord.builder().id("r1").account(A)
			.type(DecisionType.RULE).op(DecisionOp.NONE).madeAt(T + 1).origin(Origin.USER).build())));
		c = PassCache.changes(store, Collections.singletonList(A), Collections.singletonMap(A, tail), T + 2);
		assertTrue(c.items.isEmpty());
		assertTrue(c.everything);
	}

	// ================================================================== lean backlog rows

	@Test
	public void backlogRowsAreLeanAndTheirDetailIsTheFullForm()
	{
		UnresolvedKit k = profile();
		k.scan();
		UnresolvedService fresh = k.service;
		// the backlog's sure guesses wait for their check (opening a detail makes it)
		assertTrue(fresh.uncheckedCount(AccountScope.ALL, false) > 0);
		for (Suggestion s : fresh.view().getSuggestions())
		{
			assertEquals(s.toString(), !s.isLive() && !Det.BROKEN.equals(s.getDetector()), s.isLean());
			if (!s.isLean())
			{
				continue;
			}
			// a lean row has no texts: asking for them is a bug, not a null to show
			assertThrows(IllegalStateException.class, s::getWhatWeSaw);
			assertThrows(IllegalStateException.class, s::getSaleLine);
			Suggestion d = fresh.checked(s.getKey());
			assertNotNull(s.getKey(), d);
			assertFalse(d.isLean());
			assertNotNull(d.getWhatWeSaw());
			assertNotNull(d.getSaleLine());
			assertEquals(s.getKey(), d.getKey());
			assertEquals(s.getGuessChoice(), d.getGuessChoice());
			assertEquals(s.getStake(), d.getStake());
			// the list's numbers are the detail's (an unchecked guess gets its check when its detail opens)
			if (!s.isUnchecked())
			{
				assertEquals(describe(s), describe(d));
			}
			for (Choice c : d.getChoices())
			{
				assertNotNull(c.getLabel());
			}
		}
	}
}
