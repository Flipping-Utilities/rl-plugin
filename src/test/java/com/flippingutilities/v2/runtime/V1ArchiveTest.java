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

		// the account is new when it logs in again
		w.rt.onLogin(A, name, now.get());
		await("opened", () -> w.rt.upgraded(A));
		w.rt.onLogout(A);
		now.addAndGet(LATER);
		w.rt.cleanUpNow().join();
		assertEquals(Collections.emptyList(), copies());
	}
}
