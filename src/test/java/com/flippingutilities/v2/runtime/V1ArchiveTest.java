package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.storage.export.RollingBackups;
import com.flippingutilities.v2.storage.v1.V1Archive;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import net.runelite.client.util.Filepath;
import org.junit.Test;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * {@link V1Archive}: when the v1 file is kept compressed instead, that everything that reads it works from the copy, that it
 * comes back byte for byte, and that neither a 1.x client nor a stop between two steps costs a trade.
 */
public class V1ArchiveTest extends MultiClientFixture
{
	static final String A = "9601";
	static final long DAY = 24 * 3600_000L;
	static final long LATER = V1Archive.AFTER_MS + 30 * DAY;

	Path archive()
	{
		return root.resolve("accounts").resolve(".1x");
	}

	Path copy()
	{
		return archive().resolve(A + ".json.gz");
	}

	/** Every compressed copy, the one that stands in first. */
	List<Path> copies() throws Exception
	{
		if (!Files.isDirectory(archive()))
		{
			return Collections.emptyList();
		}
		try (Stream<Path> s = Files.list(archive()))
		{
			return s.sorted(java.util.Comparator.comparing(p -> !p.equals(copy()))).collect(Collectors.toList());
		}
	}

	static byte[] unpack(Path gz) throws Exception
	{
		try (InputStream in = RollingBackups.open(Filepath.Unchecked.getRooted(gz)))
		{
			return in.readAllBytes();
		}
	}

	/** An upgraded, confirmed account with a trade of its own in 2.0. */
	Client upgraded(String name) throws Exception
	{
		Client w = client();
		awaitUpgraded(w, name);
		w.rt.onLogin(A, name, now.get());
		record(w, "in-2", true, 5);
		w.rt.onLogout(A);
		w.rt.confirm(A).join();
		settle();
		return w;
	}

	void record(Client c, String id, boolean buy, long qty)
	{
		now.addAndGet(10_000);
		c.rt.observe(A, trade(id, buy, qty, qty * 10_000, now.get()), now.get(), now.get(), Quality.LIVE);
		c.rt.read(() -> null).join();
	}

	/** The account's file is compressed now. Returns what it held. */
	byte[] compress(Client w, String name) throws Exception
	{
		Path file = root.resolve(name + ".json");
		byte[] was = Files.readAllBytes(file);
		now.addAndGet(LATER);
		w.rt.cleanUpNow().join();
		assertFalse("compressed", Files.exists(file));
		assertArrayEquals(was, unpack(copy()));
		return was;
	}

	void import1x(Client w)
	{
		w.rt.checkV1Soon();
		w.rt.syncNow().join();
		settle();
	}

	private void touchNow(Path file)
	{
		try
		{
			touch(file);
		}
		catch (Exception e)
		{
			throw new AssertionError(e);
		}
	}

	/** A file written now, on the test's clock. */
	void touch(Path file) throws Exception
	{
		Files.setLastModifiedTime(file, FileTime.fromMillis(now.get()));
		v1MayChange(file);
	}

	MigrationStatus status(Client w, String name)
	{
		return w.rt.statuses().get(name + ".json");
	}

	// ------------------------------------------------------------------ when

	@Test
	public void onlyNinetyDaysAfterAConfirmedUpgrade() throws Exception
	{
		String name = seed(801, 20, A);
		Path file = root.resolve(name + ".json");
		byte[] was = Files.readAllBytes(file);
		Client w = client();
		awaitUpgraded(w, name);
		now.addAndGet(LATER);
		w.rt.cleanUpNow().join();
		assertTrue("not confirmed", Files.exists(file));
		w.rt.confirm(A).join();
		now.addAndGet(LATER);
		String before = view(w.rt);
		w.rt.cleanUpNow().join();
		assertFalse(Files.exists(file));
		assertEquals(1, copies().size());
		assertArrayEquals(was, unpack(copy()));
		assertEquals("the numbers don't move", before, view(w.rt));

		// a restart: nothing looks for the file, nothing is upgraded again
		close(w);
		Client again = client();
		settle();
		assertEquals(before, view(again.rt));
		assertEquals(1, again.rt.statuses().size());
		again.rt.cleanUpNow().join();
		assertArrayEquals(was, unpack(copy()));
	}

	@Test
	public void notBeforeNinetyDays() throws Exception
	{
		String name = seed(802, 10, A);
		Client w = upgraded(name);
		now.addAndGet(80 * DAY);
		w.rt.cleanUpNow().join();
		assertTrue(Files.exists(root.resolve(name + ".json")));
		assertEquals(0, copies().size());
	}

	@Test
	public void notWhile1xStillSavesIt() throws Exception
	{
		String name = seed(803, 10, A);
		Path file = root.resolve(name + ".json");
		Client w = upgraded(name);
		now.addAndGet(LATER);
		// saved a month ago: imported, but somebody uses 1.x
		V1ClientSim hub = new V1ClientSim("hub", V1ClientSim.Flavour.RELEASED, root, GSON);
		hub.login(name);
		hub.place(1333, true, 3, 9_000, 3, now.get());
		hub.logout();
		Files.setLastModifiedTime(file, FileTime.fromMillis(now.get() - 30 * DAY));
		v1MayChange(file);
		import1x(w);
		w.rt.cleanUpNow().join();
		assertTrue(Files.exists(file));
		now.addAndGet(61 * DAY);
		w.rt.cleanUpNow().join();
		assertFalse(Files.exists(file));
	}

	@Test
	public void notWithA1xSaveThatWasntImported() throws Exception
	{
		String name = seed(804, 10, A);
		Path file = root.resolve(name + ".json");
		Client w = upgraded(name);
		now.addAndGet(LATER);
		V1ClientSim hub = new V1ClientSim("hub", V1ClientSim.Flavour.RELEASED, root, GSON);
		hub.login(name);
		V1ClientSim.Order o = hub.place(1333, true, 3, 9_000, 3, now.get());
		hub.logout();
		Files.setLastModifiedTime(file, FileTime.fromMillis(now.get() - LATER)); // old, but not what 2.0 read
		v1MayChange(file);
		w.rt.cleanUpNow().join();
		assertTrue(Files.exists(file));
		import1x(w);
		assertEquals(3, OtherVersionsTest.units(filled(w.rt, A), o));
		w.rt.cleanUpNow().join();
		assertFalse("imported: it can go", Files.exists(file));
	}

	@Test
	public void notWithDeletionsTheUserHasntDecidedOn() throws Exception
	{
		String name = seed(805, 12, A);
		Path file = root.resolve(name + ".json");
		Client w = upgraded(name);
		assertEquals(1, w.rt.writeV1Copy(A).join().getWritten());
		v1MayChange(file);
		HeldDeletionsTest.removeFromV1(file, Collections.singleton("in-2"));
		import1x(w);
		assertEquals(1, w.rt.pendingDeletions(A).join().getTrades().size());
		now.addAndGet(LATER);
		w.rt.cleanUpNow().join();
		assertTrue(Files.exists(file));
		w.rt.resolvePendingDeletions(A, Collections.emptySet()).join();
		w.rt.cleanUpNow().join();
		assertFalse(Files.exists(file));
	}

	@Test
	public void notWhileAnotherClientPlaysTheAccount() throws Exception
	{
		String name = seed(806, 10, A);
		Path file = root.resolve(name + ".json");
		Client w = upgraded(name);
		Client f = client();
		now.addAndGet(LATER);
		settle();
		f.rt.onLogin(A, name, now.get());
		f.rt.read(() -> null).join();
		settle();
		w.rt.cleanUpNow().join();
		assertTrue(Files.exists(file));
		f.rt.onLogout(A);
		f.rt.read(() -> null).join();
		settle();
		w.rt.cleanUpNow().join();
		assertFalse(Files.exists(file));
	}

	@Test
	public void aFileThatChangesWhileItIsCompressedStays() throws Exception
	{
		String name = seed(807, 10, A);
		Path file = root.resolve(name + ".json");
		Client w = upgraded(name);
		now.addAndGet(LATER);
		w.rt.cleanupForTest().stepHook = s ->
		{
			if (s.startsWith("compressed"))
			{
				V1ClientSim hub = new V1ClientSim("hub", V1ClientSim.Flavour.RELEASED, root, GSON);
				hub.login(name);
				hub.place(1333, true, 7, 9_000, 7, now.get());
				hub.logout();
			}
		};
		w.rt.cleanUpNow().join();
		assertTrue(Files.exists(file));
		assertFalse(Files.exists(copy()));
	}

	/** Stopped before the copy takes its place, or between that and the file's deletion: both stay, the next run finishes. */
	@Test
	public void aStopBetweenTwoStepsLosesNothing() throws Exception
	{
		int seed = 810;
		for (String stop : new String[]{"compressed", "in place"})
		{
			String name = seed(seed++, 15, A);
			Path file = root.resolve(name + ".json");
			byte[] was = Files.readAllBytes(file);
			Client w = upgraded(name);
			String before = view(w.rt);
			now.addAndGet(LATER);
			w.rt.cleanupForTest().stepHook = s ->
			{
				if (s.startsWith(stop))
				{
					throw new IllegalStateException("crash after " + s);
				}
			};
			w.rt.cleanUpNow().join();
			assertArrayEquals(was, Files.readAllBytes(file));
			crash(w);

			now.addAndGet(60_000);
			Client next = client();
			settle();
			assertEquals(stop, before, view(next.rt));
			next.rt.cleanUpNow().join();
			assertFalse(Files.exists(file));
			assertEquals("no second copy of the same file", 1, copies().size());
			assertArrayEquals(was, unpack(copy()));
			close(next);
			com.google.common.io.MoreFiles.deleteRecursively(root.resolve("accounts"),
				com.google.common.io.RecursiveDeleteOption.ALLOW_INSECURE);
			now.addAndGet(60_000);
		}
	}

	// ------------------------------------------------------------------ what reads it

	@Test
	public void aReviewAndARebuildReadTheCopy() throws Exception
	{
		String name = seed(820, 60, A);
		Client w = upgraded(name);
		assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
		String fromFile = RebuildCarriesFactsTest.withoutTxIds(view(w.rt));
		byte[] was = compress(w, name);

		assertTrue(w.rt.review(A).join());
		await("the review's numbers", () -> status(w, name).getState() == MigrationStatus.State.REVIEW);
		assertNotNull(status(w, name).getPreview());
		w.rt.cancelReview(A).join();

		assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
		assertEquals(fromFile, RebuildCarriesFactsTest.withoutTxIds(view(w.rt)));
		assertEquals(Long.valueOf(5), filled(w.rt, A).get("in-2"));
		assertFalse("nothing is written next to a 1.x client", Files.exists(root.resolve(name + ".json")));
		assertArrayEquals(was, unpack(copy()));
		w.rt.cleanUpNow().join();
		assertEquals(1, copies().size());
	}

	@Test
	public void aReviewKeepsTheFileUntilItCloses() throws Exception
	{
		String name = seed(821, 20, A);
		Path file = root.resolve(name + ".json");
		Client w = upgraded(name);
		assertTrue(w.rt.review(A).join());
		await("the review's numbers", () -> status(w, name).getState() == MigrationStatus.State.REVIEW);
		now.addAndGet(LATER);
		w.rt.cleanUpNow().join();
		assertTrue(Files.exists(file));
		w.rt.cancelReview(A).join();
		w.rt.cleanUpNow().join();
		assertFalse(Files.exists(file));
	}

	/** A rebuild that fails puts the history back and says so; the next one works. */
	@Test
	public void aRebuildFromTheCopyThatFailsCanBeTriedAgain() throws Exception
	{
		String name = seed(822, 20, A);
		Client w = upgraded(name);
		compress(w, name);
		String before = view(w.rt);
		w.rt.beforeRebuildDoneForTest = h ->
		{
			throw new IllegalStateException("disk full");
		};
		try
		{
			w.rt.rebuild(A, MigrationMode.RECALC, null, null).join();
			throw new AssertionError("should fail");
		}
		catch (java.util.concurrent.CompletionException expected)
		{
			// put back
		}
		w.rt.beforeRebuildDoneForTest = null;
		assertEquals(before, view(w.rt));
		assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
		assertEquals(Long.valueOf(5), filled(w.rt, A).get("in-2"));
	}

	// ------------------------------------------------------------------ putting it back

	@Test
	public void restoringItBringsTheSameBytesBackForAnotherNinetyDays() throws Exception
	{
		String name = seed(830, 25, A);
		Path file = root.resolve(name + ".json");
		Client w = upgraded(name);
		byte[] was = compress(w, name);
		String before = view(w.rt);

		w.rt.putV1Back(A).join();
		touch(file);
		assertArrayEquals(was, Files.readAllBytes(file));
		assertFalse("the file counts again", Files.exists(copy()));
		assertEquals("the copy isn't thrown away", 1, copies().size());
		import1x(w);
		assertEquals(before, view(w.rt));
		assertFalse(OtherVersionsTest.held(w.rt));

		now.addAndGet(60 * DAY);
		w.rt.cleanUpNow().join();
		assertTrue(Files.exists(file));
		now.addAndGet(31 * DAY);
		w.rt.cleanUpNow().join();
		assertFalse(Files.exists(file));
		assertEquals("the same copy again", 1, copies().size());
		assertArrayEquals(was, unpack(copy()));
	}

	/** Stopped after the file was written again, before the copy was retired. */
	@Test
	public void aRestoreInterruptedHalfwayLosesNothing() throws Exception
	{
		String name = seed(831, 15, A);
		Path file = root.resolve(name + ".json");
		Client w = upgraded(name);
		byte[] was = compress(w, name);
		String before = view(w.rt);
		crash(w);
		Files.write(file, was);
		touch(file);

		now.addAndGet(60_000);
		Client next = client();
		import1x(next);
		assertEquals(before, view(next.rt));
		assertFalse(OtherVersionsTest.held(next.rt));
		next.rt.putV1Back(A).join();
		touch(file);
		assertArrayEquals(was, Files.readAllBytes(file));
		assertFalse(Files.exists(copy()));
	}

	@Test
	public void writing2Point0sTradesPutsItBackFirst() throws Exception
	{
		String name = seed(832, 25, A);
		Path file = root.resolve(name + ".json");
		Client w = upgraded(name);
		Set<String> old = v1Offers(file);
		int offers = old.size();
		String text = new String(Files.readAllBytes(file), java.nio.charset.StandardCharsets.UTF_8);
		old.removeIf(id -> !text.contains(id)); // an offer without an id gets a random one at each load
		compress(w, name);
		record(w, "later", false, 2);
		V2Runtime.V1CopyResult r = w.rt.writeV1Copy(A).join();
		assertEquals(r.getSkipped().toString(), 1, r.getWritten());
		touch(file);
		Set<String> now1x = v1Offers(file);
		assertTrue(now1x.containsAll(old));
		assertTrue(now1x.contains("in-2") && now1x.contains("later"));
		assertEquals(offers + 2, now1x.size());

		// and 1.x goes on with it
		V1ClientSim hub = new V1ClientSim("hub", V1ClientSim.Flavour.RELEASED, root, GSON);
		hub.login(name);
		now.addAndGet(10_000);
		V1ClientSim.Order o = hub.place(1333, true, 8, 9_000, 8, now.get());
		hub.logout();
		import1x(w);
		assertEquals(8, OtherVersionsTest.units(filled(w.rt, A), o));
		assertEquals(Long.valueOf(5), filled(w.rt, A).get("in-2"));
		assertFalse(OtherVersionsTest.held(w.rt));
	}

	// ------------------------------------------------------------------ a 1.x client that finds no file

	/** A 1.x client on the profile starts an empty history under the same name and records into it. */
	V1ClientSim.Order start1x(String name, int qty) throws Exception
	{
		V1ClientSim hub = new V1ClientSim("hub", V1ClientSim.Flavour.RELEASED, root, GSON);
		hub.startEmpty(name);
		now.addAndGet(10_000);
		V1ClientSim.Order o = hub.place(1333, true, qty, 9_000, qty, now.get());
		hub.logout();
		return o;
	}

	@Test
	public void aFile1xStartsSinceIsImportedAndDeletesNothing() throws Exception
	{
		String name = seed(840, 30, A);
		Path file = root.resolve(name + ".json");
		Client w = upgraded(name);
		byte[] was = compress(w, name);
		Map<String, Long> before = filled(w.rt, A);

		V1ClientSim.Order o = start1x(name, 4);
		import1x(w);
		Map<String, Long> after = filled(w.rt, A);
		assertEquals(4, OtherVersionsTest.units(after, o));
		assertEquals("everything else as it was", before.size() + 1, after.size());
		assertFalse("the older trades aren't deletions", OtherVersionsTest.held(w.rt));

		// it is never compressed over the copy
		now.addAndGet(LATER);
		w.rt.cleanUpNow().join();
		assertTrue(Files.exists(file));
		assertEquals(1, copies().size());
		assertArrayEquals(was, unpack(copy()));

		// a rebuild reads the older history from the copy, and keeps what 1.x recorded since
		assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
		import1x(w);
		assertEquals(after, filled(w.rt, A));
		assertFalse(OtherVersionsTest.held(w.rt));

		// a restart sees the same
		String view = view(w.rt);
		close(w);
		Client again = client();
		import1x(again);
		assertEquals(view, view(again.rt));
		assertFalse(OtherVersionsTest.held(again.rt));
	}

	@Test
	public void restoringItKeepsWhat1xStartedSince() throws Exception
	{
		String name = seed(841, 30, A);
		Path file = root.resolve(name + ".json");
		Client w = upgraded(name);
		byte[] was = compress(w, name);
		V1ClientSim.Order o = start1x(name, 4);
		byte[] started = Files.readAllBytes(file);
		// not imported yet: the restore does that first
		w.rt.putV1Back(A).join();
		touch(file);
		assertArrayEquals(was, Files.readAllBytes(file));
		assertEquals(4, OtherVersionsTest.units(filled(w.rt, A), o));
		assertEquals(2, copies().size());
		List<byte[]> kept = new ArrayList<>();
		for (Path p : copies())
		{
			kept.add(unpack(p));
		}
		assertTrue(kept.stream().anyMatch(b -> java.util.Arrays.equals(b, started)));
		import1x(w);
		assertFalse("1.x's newer trades aren't in the older file: no deletions", OtherVersionsTest.held(w.rt));
		assertEquals(4, OtherVersionsTest.units(filled(w.rt, A), o));

		// and the escape hatch writes every trade it lacks
		assertEquals(1, w.rt.writeV1Copy(A).join().getWritten());
		touch(file);
		Set<String> now1x = v1Offers(file);
		assertTrue(now1x.contains("in-2"));
		assertTrue(o.uuids.stream().anyMatch(now1x::contains));
		assertEquals(filled(w.rt, A).size(), filled(w.rt, A).keySet().stream().filter(now1x::contains).count());
	}

	// ------------------------------------------------------------------ rename, delete

	@Test
	public void aRenamedAccountKeepsItsCopy() throws Exception
	{
		String name = seed(850, 15, A);
		Client w = upgraded(name);
		byte[] was = compress(w, name);
		String before = view(w.rt);
		w.rt.onLogin(A, "Brand New Name", now.get());
		await("the link follows", () -> w.rt.statuses().containsKey("Brand New Name.json"));
		w.rt.onLogout(A);
		settle();
		assertEquals(before, view(w.rt));
		assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
		w.rt.putV1Back(A).join();
		Path file = root.resolve("Brand New Name.json");
		touch(file);
		assertArrayEquals(was, Files.readAllBytes(file));
		assertFalse(Files.exists(root.resolve(name + ".json")));
	}

	@Test
	public void theCopyGoesWithADeletedAccount() throws Exception
	{
		String name = seed(851, 15, A);
		Client w = upgraded(name);
		byte[] was = compress(w, name);
		w.rt.deleteAccount(A, false).join();
		assertEquals(Collections.emptyList(), copies());
		List<Path> kept;
		try (Stream<Path> s = Files.walk(root.resolve("accounts").resolve(V2Runtime.DELETED_DIR)))
		{
			kept = s.filter(p -> p.getFileName().toString().startsWith("1x-")).collect(Collectors.toList());
		}
		assertEquals("kept, not erased", 1, kept.size());
		assertArrayEquals(was, unpack(kept.get(0)));

		// and back with it
		String key = w.rt.deletedAccounts().get(0).getKey();
		w.rt.bringBack(key).join();
		assertEquals(1, copies().size());
		assertArrayEquals(was, unpack(copies().get(0)));
		w.rt.deleteAccount(A, false).join();

		// the account is new when it logs in again
		w.rt.onLogin(A, name, now.get());
		await("opened", () -> w.rt.upgraded(A));
		w.rt.onLogout(A);
		now.addAndGet(LATER);
		w.rt.cleanUpNow().join();
		assertEquals(Collections.emptyList(), copies());
	}

	// ------------------------------------------------------------------ a 1.x client that saves over a restored file

	private V1ClientSim openWithShortHistory(String name) throws Exception
	{
		V1ClientSim hub = new V1ClientSim("hub", V1ClientSim.Flavour.RELEASED, root, GSON);
		hub.startEmpty(name);
		now.addAndGet(10_000);
		hub.place(1333, true, 4, 9_000, 4, now.get());
		hub.save();
		return hub;
	}

	/** It never loaded the restored file: what it saves lacks nearly everything, and nobody deleted that. */
	@Test
	public void aClientLeftOpenSavesItsShortCopyOverTheRestoredFile() throws Exception
	{
		for (boolean savedBefore : new boolean[]{true, false})
		{
			String name = seed(savedBefore ? 860 : 861, 40, A);
			Path file = root.resolve(name + ".json");
			Client w = upgraded(name);
			byte[] was = compress(w, name);
			V1ClientSim hub;
			if (savedBefore)
			{
				hub = openWithShortHistory(name);
				import1x(w);
			}
			else
			{
				hub = new V1ClientSim("hub", V1ClientSim.Flavour.RELEASED, root, GSON);
				hub.startEmpty(name);
			}
			w.rt.putV1Back(A).join();
			touch(file);
			assertArrayEquals(was, Files.readAllBytes(file));
			Map<String, Long> before = filled(w.rt, A);

			now.addAndGet(10_000);
			V1ClientSim.Order o = hub.place(1333, true, 3, 9_100, 3, now.get());
			hub.save();
			assertTrue("the short copy", Files.size(file) < was.length / 2);
			import1x(w);
			Map<String, Long> after = filled(w.rt, A);
			assertEquals(3, OtherVersionsTest.units(after, o));
			assertEquals("nothing else moved", before.size() + 1, after.size());
			assertFalse("nobody deleted the others", OtherVersionsTest.held(w.rt));
			assertTrue("the copy stands in again: Restore is offered", Files.exists(copy()));
			assertArrayEquals(was, unpack(copy()));
			assertEquals("and the user hears of it", V2Runtime.Notice.Kind.ONE_X_FILE_SHRANK, w.rt.notices().get(0).getKind());

			// a review and a rebuild see the whole history
			assertTrue(w.rt.review(A).join());
			await("the review's numbers", () -> status(w, name).getState() == MigrationStatus.State.REVIEW);
			assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
			import1x(w);
			assertEquals(after, filled(w.rt, A));
			assertFalse(OtherVersionsTest.held(w.rt));

			// the short file never takes the copy's place
			now.addAndGet(LATER);
			w.rt.cleanUpNow().join();
			assertTrue(Files.exists(file));
			assertArrayEquals(was, unpack(copy()));

			// closed, and restored again
			hub.logout();
			import1x(w);
			w.rt.putV1Back(A).join();
			touch(file);
			assertArrayEquals(was, Files.readAllBytes(file));
			assertTrue(w.rt.notices().stream().noneMatch(n -> n.getKind() == V2Runtime.Notice.Kind.ONE_X_FILE_SHRANK));
			assertEquals(after, filled(w.rt, A));
			close(w);
			com.google.common.io.MoreFiles.deleteRecursively(root.resolve("accounts"),
				com.google.common.io.RecursiveDeleteOption.ALLOW_INSECURE);
			Files.delete(file);
			now.addAndGet(60_000);
		}
	}

	/** Saved over between the review and Apply, not imported yet: the rebuild reads the fuller one too. */
	@Test
	public void aRebuildRightAfterAShortSaveReadsTheCopy() throws Exception
	{
		String name = seed(862, 40, A);
		Path file = root.resolve(name + ".json");
		Client w = upgraded(name);
		compress(w, name);
		V1ClientSim hub = openWithShortHistory(name);
		w.rt.putV1Back(A).join();
		touch(file);
		Map<String, Long> before = filled(w.rt, A);
		now.addAndGet(10_000);
		V1ClientSim.Order o = hub.place(1333, true, 3, 9_100, 3, now.get());
		hub.save();
		assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
		import1x(w);
		Map<String, Long> after = filled(w.rt, A);
		assertEquals(3, OtherVersionsTest.units(after, o));
		assertEquals(before.size() + 1, after.size());
	}

	/** A 1.x client that did load the restored file goes on with it as before, and a trade it deletes is asked about. */
	@Test
	public void aClientThatLoadedTheRestoredFileGoesOnWithIt() throws Exception
	{
		String name = seed(863, 40, A);
		Path file = root.resolve(name + ".json");
		Client w = upgraded(name);
		compress(w, name);
		w.rt.putV1Back(A).join();
		touch(file);
		V1ClientSim hub = new V1ClientSim("hub", V1ClientSim.Flavour.RELEASED, root, GSON);
		hub.login(name);
		now.addAndGet(10_000);
		V1ClientSim.Order o = hub.place(1333, true, 3, 9_100, 3, now.get());
		hub.logout();
		import1x(w);
		assertEquals(3, OtherVersionsTest.units(filled(w.rt, A), o));
		assertFalse("the file has everything: it counts", Files.exists(copy()));
		assertFalse(OtherVersionsTest.held(w.rt));

		String gone = v1Offers(file).stream().filter(id -> filled(w.rt, A).containsKey(id) && !o.uuids.contains(id)).findFirst().get();
		HeldDeletionsTest.removeFromV1(file, Collections.singleton(gone));
		import1x(w);
		assertEquals("asked about", 1, w.rt.pendingDeletions(A).join().getTrades().size());
		w.rt.resolvePendingDeletions(A, Collections.singleton(gone)).join();
		assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
		import1x(w);
		com.flippingutilities.v2.model.TradeRecord t = w.rt.recentTrades(A, 0).join().stream().filter(x -> x.getId().equals(gone))
			.findFirst().orElse(null);
		assertTrue("deleted for good", t == null || t.isDeleted());
	}

	// ------------------------------------------------------------------ another account takes the name

	private static final String B = "9602";

	private void loginAs(Client w, String hash, String name) throws Exception
	{
		now.addAndGet(60_000);
		w.rt.onLogin(hash, name, now.get());
		w.rt.read(() -> null).join();
		await(name + " settled", () -> name.equals(w.rt.statusOf(hash).getDisplayName()));
		w.rt.onLogout(hash);
		settle();
	}

	/** Every 1.x file at the game root may be the test's now. */
	private void allowFiles() throws Exception
	{
		try (Stream<Path> s = Files.list(root))
		{
			for (Path f : s.filter(x -> x.toString().endsWith(".json")).collect(Collectors.toList()))
			{
				v1MayChange(f);
			}
		}
	}

	/** The login settles whose the name is: the compressed account that had it gives it up, its copy has its id anyway. */
	@Test
	public void theAccountThatLogsInUnderANameHasIt() throws Exception
	{
		String a = seed(870, 20, A);
		String b = seed(871, 20, B);
		Path fileA = root.resolve(a + ".json");
		Client w = upgraded(a);
		awaitUpgraded(w, b);
		byte[] wasA = compress(w, a);
		byte[] wasB = Files.readAllBytes(root.resolve(b + ".json"));
		Map<String, Long> ofA = filled(w.rt, A);
		Map<String, Long> ofB = filled(w.rt, B);
		Path backupOfA = root.resolve("a-backup.jsonl");
		w.rt.backupTo(A, Filepath.Unchecked.getRooted(backupOfA)).join();

		loginAs(w, B, a);
		assertArrayEquals("B's file has the name", wasB, Files.readAllBytes(fileA));
		v1MayChange(fileA);
		V1ClientSim hub = new V1ClientSim("hub", V1ClientSim.Flavour.RELEASED, root, GSON);
		hub.login(a);
		now.addAndGet(10_000);
		V1ClientSim.Order o = hub.place(1333, true, 4, 9_000, 4, now.get());
		hub.save();
		import1x(w);
		assertEquals("B's trades are B's", 4, OtherVersionsTest.units(filled(w.rt, B), o));
		assertEquals(ofB.size() + 1, filled(w.rt, B).size());
		assertEquals(ofA, filled(w.rt, A));

		// a rebuild of either, and a backup of A from before, change nothing about it
		assertTrue(w.rt.rebuild(B, MigrationMode.RECALC, null, null).join());
		assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
		w.rt.restoreFrom(A, Filepath.Unchecked.getRooted(backupOfA)).join();
		now.addAndGet(10_000);
		V1ClientSim.Order o2 = hub.place(1333, true, 5, 9_000, 5, now.get());
		hub.logout();
		import1x(w);
		assertEquals(5, OtherVersionsTest.units(filled(w.rt, B), o2));
		assertEquals(ofA, filled(w.rt, A));
		assertFalse(OtherVersionsTest.held(w.rt));

		// (the clean-up after the rebuild can still run: put back at the real time, the file is older than 90 days by the test's clock)
		w.rt.cleanUpNow().join();

		// A's file can be put back all the same; it takes A's new name when A logs in
		byte[] ofBNow = Files.readAllBytes(fileA);
		w.rt.putV1Back(A).join();
		allowFiles();
		assertArrayEquals("not over B's", ofBNow, Files.readAllBytes(fileA));
		loginAs(w, A, "Another Name");
		allowFiles();
		assertArrayEquals(wasA, Files.readAllBytes(root.resolve("Another Name.json")));
		assertEquals(ofA, filled(w.rt, A));
		assertEquals("no other file is left", 2, w.rt.statuses().size());
	}

	@Test
	public void twoAccountsThatSwappedNames() throws Exception
	{
		String a = seed(875, 20, A);
		String b = seed(876, 20, B);
		Client w = upgraded(a);
		awaitUpgraded(w, b);
		w.rt.confirm(B).join();
		Path fileA = root.resolve(a + ".json");
		Path fileB = root.resolve(b + ".json");
		byte[] wasA = Files.readAllBytes(fileA);
		byte[] wasB = Files.readAllBytes(fileB);
		now.addAndGet(LATER);
		w.rt.cleanUpNow().join();
		assertFalse(Files.exists(fileA) || Files.exists(fileB));
		loginAs(w, A, b);
		loginAs(w, B, a);
		w.rt.putV1Back(A).join();
		w.rt.putV1Back(B).join();
		allowFiles();
		assertArrayEquals(wasA, Files.readAllBytes(fileB));
		assertArrayEquals(wasB, Files.readAllBytes(fileA));
	}

	/** 1.x saved the new holder's trades before it ever logged in here under that name. */
	@Test
	public void aFile1xStartedForTheNewHolderIsImportedAtItsLogin() throws Exception
	{
		String a = seed(877, 20, A);
		String b = seed(878, 20, B);
		Client w = upgraded(a);
		awaitUpgraded(w, b);
		w.rt.confirm(B).join();
		now.addAndGet(LATER);
		w.rt.cleanUpNow().join();
		Map<String, Long> ofA = filled(w.rt, A);
		Map<String, Long> ofB = filled(w.rt, B);
		loginAs(w, B, a);
		V1ClientSim hub = openWithShortHistory(a);
		hub.logout();
		import1x(w);
		assertEquals(ofA, filled(w.rt, A));
		assertEquals("B's, without anybody asking", ofB.size() + 1, filled(w.rt, B).size());
	}

	/** An account 2.0 started takes the name: "Write my 2.0 trades" makes its own file. */
	@Test
	public void aNewAccountUnderTheNameWritesItsOwnFile() throws Exception
	{
		String a = seed(872, 20, A);
		Path file = root.resolve(a + ".json");
		Client w = upgraded(a);
		byte[] was = compress(w, a);
		Map<String, Long> ofA = filled(w.rt, A);
		w.rt.onLogin("9603", a, now.get());
		await("opened", () -> w.rt.upgraded("9603"));
		now.addAndGet(10_000);
		w.rt.observe("9603", trade("new-1", true, 5, 50_000, now.get()), now.get(), now.get(), Quality.LIVE);
		w.rt.onLogout("9603");
		settle();
		assertEquals(1, w.rt.writeV1Copy("9603").join().getWritten());
		v1MayChange(file);
		assertEquals(Collections.singleton("new-1"), v1Offers(file));
		import1x(w);
		assertEquals(ofA, filled(w.rt, A));
		assertArrayEquals(was, unpack(copy()));
	}

	/** A file that records whose it is (an earlier beta's) is never taken for another account's. */
	@Test
	public void aFileOfAnotherAccountIsNeverImported() throws Exception
	{
		String a = seed(873, 20, A);
		Client w = upgraded(a);
		compress(w, a);
		Map<String, Long> before = filled(w.rt, A);
		String b = seed(874, 20, "9604");
		Files.move(root.resolve(b + ".json"), root.resolve(a + ".json"));
		touch(root.resolve(a + ".json"));
		byte[] theirs = Files.readAllBytes(root.resolve(a + ".json"));
		import1x(w);
		assertEquals(before, filled(w.rt, A));
		now.addAndGet(LATER);
		w.rt.cleanUpNow().join();
		assertArrayEquals(theirs, Files.readAllBytes(root.resolve(a + ".json")));
	}

	// ------------------------------------------------------------------ 1.x saves in the middle

	@Test
	public void aSaveBetweenTheCheckAndTheDeletionStays() throws Exception
	{
		String name = seed(880, 20, A);
		Path file = root.resolve(name + ".json");
		Client w = upgraded(name);
		Map<String, Long> before = filled(w.rt, A);
		now.addAndGet(LATER);
		V1ClientSim hub = new V1ClientSim("hub", V1ClientSim.Flavour.RELEASED, root, GSON);
		hub.login(name);
		V1ClientSim.Order[] o = {null};
		w.rt.cleanupForTest().stepHook = s ->
		{
			if (s.startsWith("in place"))
			{
				o[0] = hub.place(1333, true, 7, 9_000, 7, now.get());
				hub.logout();
			}
		};
		w.rt.cleanUpNow().join();
		assertNotNull(o[0]);
		assertTrue("1.x's save is there", Files.exists(file));
		assertFalse("and the copy doesn't stand in for it", Files.exists(copy()));
		w.rt.cleanupForTest().stepHook = null;
		import1x(w);
		assertEquals(7, OtherVersionsTest.units(filled(w.rt, A), o[0]));
		assertEquals(before.size() + 1, filled(w.rt, A).size());
		assertFalse(OtherVersionsTest.held(w.rt));
	}

	/** Stopped after the file was taken aside: it comes back, or goes when it is what was compressed. */
	@Test
	public void aStopWithTheFileAsideLosesNothing() throws Exception
	{
		int seed = 881;
		for (boolean saved : new boolean[]{false, true})
		{
			String name = seed(seed++, 20, A);
			Path file = root.resolve(name + ".json");
			byte[] was = Files.readAllBytes(file);
			Client w = upgraded(name);
			Map<String, Long> before = filled(w.rt, A);
			now.addAndGet(LATER);
			V1ClientSim hub = new V1ClientSim("hub", V1ClientSim.Flavour.RELEASED, root, GSON);
			hub.login(name);
			V1ClientSim.Order[] o = {null};
			w.rt.cleanupForTest().stepHook = s ->
			{
				if (saved && s.startsWith("in place"))
				{
					o[0] = hub.place(1333, true, 7, 9_000, 7, now.get());
					hub.logout();
					touchNow(file);
				}
				if (s.startsWith("aside"))
				{
					throw new IllegalStateException("crash after " + s);
				}
			};
			w.rt.cleanUpNow().join();
			assertFalse("taken aside", Files.exists(file));
			crash(w);
			now.addAndGet(60_000);
			Client next = client();
			settle();
			next.rt.cleanUpNow().join();
			assertEquals(saved, Files.exists(file));
			// a cleanup once it is imported leaves it there: 1.x saved it a moment ago (its file time was the PC's here, months before
			// this test's clock, so it went again when the import came between the two cleanups of a start)
			import1x(next);
			next.rt.cleanUpNow().join();
			assertEquals(saved, Files.exists(file));
			if (saved)
			{
				import1x(next);
				assertEquals(7, OtherVersionsTest.units(filled(next.rt, A), o[0]));
			}
			else
			{
				assertArrayEquals(was, unpack(copy()));
				assertEquals(before, filled(next.rt, A));
			}
			assertTrue("nothing left aside", copies().stream().allMatch(p -> p.toString().endsWith(".json.gz")));
			close(next);
			com.google.common.io.MoreFiles.deleteRecursively(root.resolve("accounts"),
				com.google.common.io.RecursiveDeleteOption.ALLOW_INSECURE);
			Files.deleteIfExists(file);
			now.addAndGet(60_000);
		}
	}

	/** The user copies the very same file back, with its old date: it stays as long as one 2.0 puts back. */
	@Test
	public void theSameFilePutBackByHandStays() throws Exception
	{
		String name = seed(885, 20, A);
		Path file = root.resolve(name + ".json");
		Client w = upgraded(name);
		byte[] was = compress(w, name);
		Map<String, Long> before = filled(w.rt, A);
		Files.write(file, was);
		Files.setLastModifiedTime(file, FileTime.fromMillis(now.get() - 400 * DAY));
		v1MayChange(file);
		import1x(w); // (the clean-up only takes what was looked at)
		for (int i = 0; i < 3; i++)
		{
			w.rt.cleanUpNow().join();
			assertTrue("clean-up " + i, Files.exists(file));
			if (i == 0)
			{
				touch(file); // (written just now, on this test's clock)
			}
			import1x(w);
			assertTrue("clean-up " + i, Files.exists(file));
			now.addAndGet(20 * DAY);
		}
		assertArrayEquals(was, Files.readAllBytes(file));
		assertEquals(before, filled(w.rt, A));
		now.addAndGet(LATER);
		w.rt.cleanUpNow().join();
		assertFalse("then it goes like any other", Files.exists(file));
		assertArrayEquals(was, unpack(copy()));
	}

	@Test
	public void aSaveWhileTheFileIsPutBackIsImported() throws Exception
	{
		String name = seed(884, 20, A);
		Path file = root.resolve(name + ".json");
		Client w = upgraded(name);
		byte[] was = compress(w, name);
		V1ClientSim hub = openWithShortHistory(name);
		import1x(w);
		V1ClientSim.Order[] o = {null};
		V1Archive.stepForTest = s ->
		{
			if (o[0] == null && s.startsWith("unpacked"))
			{
				o[0] = hub.place(1333, true, 7, 9_000, 7, now.get());
				hub.save();
			}
		};
		try
		{
			w.rt.putV1Back(A).join();
		}
		finally
		{
			V1Archive.stepForTest = null;
		}
		touch(file);
		assertNotNull(o[0]);
		assertArrayEquals(was, Files.readAllBytes(file));
		assertEquals(7, OtherVersionsTest.units(filled(w.rt, A), o[0]));
	}

	// ------------------------------------------------------------------ the smaller ones

	/** Offers without an id (from old versions) are the trades 2.0 has under an id made from them, not new ones. */
	@Test
	public void writingAfter1xStartedAFileAddsNothingTwice() throws Exception
	{
		String name = seed(885, 60, A);
		Path file = root.resolve(name + ".json");
		Client w = upgraded(name);
		int offers = offers(file);
		compress(w, name);
		V1ClientSim hub = openWithShortHistory(name);
		hub.logout();
		import1x(w);
		assertTrue(w.rt.writeV1Copy(A).join().getWritten() > 0);
		touch(file);
		assertEquals("the older ones, in-2 and the one of the started file", offers + 2, offers(file));
	}

	private static int offers(Path file) throws Exception
	{
		int n = 0;
		for (com.flippingutilities.model.FlippingItem i : com.flippingutilities.v2.migration.V1Baseline.load(
			Filepath.Unchecked.getRooted(file), GSON).getTrades())
		{
			n += i.getHistory().getCompressedOfferEvents().size();
		}
		return n;
	}

	@Test
	public void theNinetyDaysStartWhenTheUserConfirms() throws Exception
	{
		String name = seed(886, 10, A);
		Path file = root.resolve(name + ".json");
		Client w = client();
		awaitUpgraded(w, name);
		now.addAndGet(LATER);
		w.rt.confirm(A).join();
		w.rt.cleanUpNow().join();
		assertTrue("confirmed today", Files.exists(file));
		now.addAndGet(V1Archive.AFTER_MS + DAY);
		w.rt.cleanUpNow().join();
		assertFalse(Files.exists(file));
	}

	/** Merged with the history from osrs.cloud: 2.0 noted that as confirmed itself. */
	@Test
	public void anAutomaticConfirmationDoesntCount() throws Exception
	{
		String name = seed(887, 10, A);
		Path file = root.resolve(name + ".json");
		Client w = upgraded(name);
		w.rt.read(() ->
		{
			com.google.gson.JsonObject m = w.rt.profile().account(A).state().section("migration");
			m.addProperty(com.flippingutilities.v2.storage.v1.V1Sync.CONFIRMED_BY_2, true);
			w.rt.profile().account(A).saveState();
			return null;
		}).join();
		now.addAndGet(LATER);
		w.rt.cleanUpNow().join();
		assertTrue(Files.exists(file));
		assertEquals(0, copies().size());
	}

	/** Whoever made the file read-only wants it to stay. */
	@Test
	public void aReadOnlyFileStays() throws Exception
	{
		String name = seed(888, 10, A);
		Path file = root.resolve(name + ".json");
		Client w = upgraded(name);
		now.addAndGet(LATER);
		assertTrue(file.toFile().setReadOnly());
		try
		{
			w.rt.cleanUpNow().join();
			w.rt.cleanUpNow().join();
			assertTrue(Files.exists(file));
			assertEquals("not even a copy", 0, copies().size());
		}
		finally
		{
			assertTrue(file.toFile().setWritable(true));
		}
		w.rt.cleanUpNow().join();
		assertFalse(Files.exists(file));
	}

	@Test
	public void whatAStoppedCompressionLeftIsRemoved() throws Exception
	{
		String name = seed(889, 10, A);
		Client w = upgraded(name);
		compress(w, name);
		Path left = archive().resolve(A + "-1.json.gz.tmp");
		Files.write(left, new byte[]{1, 2, 3});
		Files.setLastModifiedTime(left, FileTime.fromMillis(now.get() - 60_000));
		w.rt.cleanUpNow().join();
		assertTrue("somebody may be writing it", Files.exists(left));
		now.addAndGet(2 * DAY);
		w.rt.cleanUpNow().join();
		assertFalse(Files.exists(left));
	}

	/** The restored file isn't the one 2.0 last read (1.x had started another): a client that loaded it is still recognised. */
	@Test
	public void aTradeDeletedIn1xAfterSuchARestoreIsAskedAbout() throws Exception
	{
		String name = seed(890, 40, A);
		Path file = root.resolve(name + ".json");
		Client w = upgraded(name);
		compress(w, name);
		V1ClientSim before = openWithShortHistory(name);
		before.logout();
		import1x(w);
		w.rt.putV1Back(A).join();
		touch(file);
		V1ClientSim hub = new V1ClientSim("hub", V1ClientSim.Flavour.RELEASED, root, GSON);
		hub.login(name);
		now.addAndGet(10_000);
		V1ClientSim.Order o = hub.place(1333, true, 3, 9_100, 3, now.get());
		hub.logout();
		String gone = v1Offers(file).stream().filter(id -> filled(w.rt, A).containsKey(id) && !o.uuids.contains(id)).findFirst().get();
		HeldDeletionsTest.removeFromV1(file, Collections.singleton(gone));
		import1x(w);
		assertEquals(3, OtherVersionsTest.units(filled(w.rt, A), o));
		assertFalse("not a short copy", Files.exists(copy()));
		assertEquals(Collections.singletonList(gone), w.rt.pendingDeletions(A).join().getTrades().stream()
			.map(com.flippingutilities.v2.model.TradeRecord::getId).collect(Collectors.toList()));
	}

	/** Two 1.x clients save while the file is taken away: the one whose save is no longer under the name counts too. */
	@Test
	public void theSaveThatWasSetAsideCountsToo() throws Exception
	{
		String name = seed(891, 20, A);
		Client w = upgraded(name);
		Map<String, Long> before = filled(w.rt, A);
		now.addAndGet(LATER);
		V1ClientSim one = new V1ClientSim("one", V1ClientSim.Flavour.RELEASED, root, GSON);
		V1ClientSim two = new V1ClientSim("two", V1ClientSim.Flavour.RELEASED, root, GSON);
		one.login(name);
		two.login(name);
		V1ClientSim.Order[] o = {null, null};
		w.rt.cleanupForTest().stepHook = s ->
		{
			if (s.startsWith("in place"))
			{
				o[0] = one.place(1333, true, 7, 9_000, 7, now.addAndGet(5_000));
				one.save();
			}
			else if (s.startsWith("aside"))
			{
				o[1] = two.place(1333, false, 6, 9_500, 6, now.addAndGet(5_000));
				two.save();
			}
		};
		w.rt.cleanUpNow().join();
		w.rt.cleanupForTest().stepHook = null;
		import1x(w);
		Map<String, Long> after = filled(w.rt, A);
		assertEquals(7, OtherVersionsTest.units(after, o[0]));
		assertEquals(6, OtherVersionsTest.units(after, o[1]));
		assertEquals(before.size() + 2, after.size());
		assertFalse(Files.exists(copy()));
	}

	private static String messageOf(java.util.concurrent.CompletableFuture<?> f)
	{
		try
		{
			f.join();
			return "it worked";
		}
		catch (java.util.concurrent.CompletionException e)
		{
			return e.getCause().getMessage();
		}
	}

	/** The copy can't be read and the file lacks trades that came from it: a rebuild would drop them. */
	@Test
	public void withADamagedCopyNothingIsRebuiltFromAShorterFile() throws Exception
	{
		String name = seed(892, 40, A);
		Path file = root.resolve(name + ".json");
		Client w = upgraded(name);
		compress(w, name);
		V1ClientSim hub = openWithShortHistory(name);
		w.rt.putV1Back(A).join();
		touch(file);
		for (Path p : copies())
		{
			byte[] b = Files.readAllBytes(p);
			Files.write(p, java.util.Arrays.copyOf(b, b.length / 2));
		}
		Map<String, Long> before = filled(w.rt, A);
		hub.place(1333, true, 3, 9_100, 3, now.addAndGet(10_000));
		hub.save();
		import1x(w);
		String said = messageOf(w.rt.rebuild(A, MigrationMode.RECALC, null, null));
		assertTrue(said, said.contains("nothing changed"));
		assertEquals("only the new one came", before.size() + 1, filled(w.rt, A).size());
	}

	@Test
	public void aDamagedCopyIsCalledThat() throws Exception
	{
		String name = seed(893, 20, A);
		Client w = upgraded(name);
		compress(w, name);
		Map<String, Long> before = filled(w.rt, A);
		byte[] b = Files.readAllBytes(copy());
		b[b.length / 2] ^= 0x55;
		b[b.length / 2 + 1] ^= 0x55;
		Files.write(copy(), b);
		String said = messageOf(w.rt.putV1Back(A));
		assertTrue(said, said.contains("is damaged"));
		assertFalse(Files.exists(root.resolve(name + ".json")));
		said = messageOf(w.rt.rebuild(A, MigrationMode.RECALC, null, null));
		assertTrue(said, said.contains("is damaged"));
		assertEquals(before, filled(w.rt, A));
	}

	/** Removed in 1.x from the restored file, and kept: a rebuild from the copy still knows that the file lacks it. */
	@Test
	public void whatWasKeptIsStillWrittenBackAfterARebuildFromTheCopy() throws Exception
	{
		String name = seed(894, 40, A);
		Path file = root.resolve(name + ".json");
		Client w = upgraded(name);
		compress(w, name);
		w.rt.putV1Back(A).join();
		touch(file);
		String gone = v1Offers(file).stream().filter(filled(w.rt, A)::containsKey).sorted().findFirst().get();
		HeldDeletionsTest.removeFromV1(file, Collections.singleton(gone));
		import1x(w);
		assertEquals(1, w.rt.pendingDeletions(A).join().getTrades().size());
		w.rt.resolvePendingDeletions(A, Collections.emptySet()).join();
		assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
		settle();
		assertEquals(1, w.rt.writeV1Copy(A).join().getWritten());
		touch(file);
		assertTrue("written back", v1Offers(file).contains(gone));
		V1ClientSim hub = new V1ClientSim("hub", V1ClientSim.Flavour.RELEASED, root, GSON);
		hub.login(name);
		hub.place(1333, true, 3, 9_100, 3, now.addAndGet(10_000));
		hub.logout();
		import1x(w);
		assertFalse(OtherVersionsTest.held(w.rt));
	}

	/** An order placed in 2.0 and finished in 1.x, whose two ids are only told apart by the pair: kept as long as a copy has it. */
	@Test
	public void theIdsOfAnOrderOutliveTheFile() throws Exception
	{
		String name = seed(895, 20, A);
		Client w = upgraded(name);
		w.rt.onLogin(A, name, now.get());
		com.flippingutilities.v2.model.TradeRecord placed = trade("placed-in-2", true, 100, 100 * 9_000, now.addAndGet(60_000)).toBuilder().slot(3)
			.filledQty(40).spent(40 * 9_000).state(com.flippingutilities.v2.model.TradeState.ACTIVE).build();
		w.rt.observe(A, placed, now.get(), now.get(), Quality.LIVE).join();
		w.rt.onLogout(A);
		settle();
		V1ClientSim hub = new V1ClientSim("hub", V1ClientSim.Flavour.RELEASED, root, GSON);
		hub.login(name);
		hub.snapshot(hub.found(3, 1333, true, 100, 9_000, 40), 60, now.addAndGet(60_000));
		hub.logout();
		import1x(w);
		compress(w, name);
		V1ClientSim started = openWithShortHistory(name);
		import1x(w);
		now.addAndGet(40 * DAY);
		started.place(1333, true, 2, 9_000, 2, now.get());
		started.logout();
		import1x(w);
		Map<String, Long> before = filled(w.rt, A);
		assertEquals(Long.valueOf(100), before.get("placed-in-2"));
		assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
		import1x(w);
		assertEquals(before, filled(w.rt, A));
	}
}
