package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.model.FillRecord;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import net.runelite.client.util.Filepath;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 1.x saved a file under the account's new name, and the one under its old name is still there. A login brought it in, once. It is that
 * account's from then on: nobody is asked whose it is, and no other account gets it.
 */
public class ImportedFileTest extends ClaimFixture
{
	private static final String B = "9832";
	private static final String FILE = NEW + ".json";

	private V1ClientSim x;
	/** What the account has with it. */
	private Map<String, Long> all;

	private Client imported() throws Exception
	{
		old = seed(9041, 12, A);
		Client w = client();
		awaitUpgraded(w, old);
		int before = filled(w.rt, A).size();
		x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.startEmpty(NEW);
		x.place(1333, true, 4, 9_000, 4, now.addAndGet(60_000));
		x.logout();
		looksAgain(w);
		assertEquals("nobody knows whose it is yet", Collections.singletonList(FILE), offered(w));
		login(w, A, NEW);
		all = filled(w.rt, A);
		assertEquals(before + 1, all.size());
		assertIts("imported", w);
		return w;
	}

	private void login(Client w, String hash, String name) throws Exception
	{
		w.rt.onLogin(hash, name, now.addAndGet(60_000));
		await("open", () -> w.rt.upgraded(hash));
		looksAgain(w);
		w.rt.onLogout(hash);
		settle();
	}

	/** It is offered to nobody, and its trades are in once. */
	private void assertIts(String when, Client w) throws Exception
	{
		looksAgain(w);
		assertEquals(when, Collections.emptyList(), offered(w));
		assertEquals(when, all, filled(w.rt, A));
	}

	/** 1.x under that name records another trade. */
	private void oneMore(int qty)
	{
		x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.login(NEW);
		V1ClientSim.Order o = x.place(1333, true, qty, 9_000, qty, now.addAndGet(60_000));
		x.logout();
		all.put(o.uuids.iterator().next(), (long) qty);
	}

	@Test
	public void itIsNotOfferedAgain() throws Exception
	{
		Client w = imported();
		Client other = client();
		assertFalse(other.rt.isWriter());
		looksAgain(other);
		assertEquals("in a client that doesn't write", Collections.emptyList(), offered(other));
		close(other);
		oneMore(5);
		assertIts("saved again: what is new comes in without a login", w);
		close(w);
		w = client();
		assertIts("at the next start", w);
		close(w);
		oneMore(6);
		w = client();
		assertIts("saved again while 2.0 was closed", w);
		login(w, A, NEW);
		assertIts("at the next login", w);
	}

	@Test
	public void noOtherAccountGetsIt() throws Exception
	{
		Client w = imported();
		String no = "There is no history of " + NEW + " here that waits for its account";
		assertEquals(no, refused(w.rt.claim(FILE, B)));
		assertEquals(no, refused(w.rt.claim(FILE, A)));
		oneMore(5);
		assertEquals("saved since", no, refused(w.rt.claim(FILE, B)));
		login(w, B, NEW);
		assertEquals("one that has the name now", Collections.emptyMap(), filled(w.rt, B));
		assertIts("since", w);
	}

	/** Somebody else has the name now, and 1.x started a file for that one. */
	@Test
	public void aNewHolderOfTheNameHasAFileOfItsOwn() throws Exception
	{
		Client w = imported();
		Files.delete(root.resolve(FILE));
		x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.startEmpty(NEW);
		V1ClientSim.Order o = x.place(1333, true, 7, 9_000, 7, now.addAndGet(60_000));
		x.logout();
		looksAgain(w);
		assertEquals(Collections.singletonList(FILE), offered(w));
		login(w, B, NEW);
		assertEquals(Collections.singletonMap(o.uuids.iterator().next(), 7L), filled(w.rt, B));
		assertIts("since", w);
	}

	@Test
	public void aRebuildAndARestoreKeepIt() throws Exception
	{
		old = seed(9041, 12, A);
		Client w = client();
		awaitUpgraded(w, old);
		Path before = root.resolve("before.bak"), since = root.resolve("since.bak");
		w.rt.backupTo(A, Filepath.Unchecked.getRooted(before)).join();
		close(w);
		Files.delete(root.resolve(old + ".json"));
		com.google.common.io.MoreFiles.deleteRecursively(root.resolve("accounts"), com.google.common.io.RecursiveDeleteOption.ALLOW_INSECURE);
		w = imported();
		w.rt.backupTo(A, Filepath.Unchecked.getRooted(since)).join();
		assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
		assertIts("rebuilt", w);
		oneMore(5);
		assertIts("rebuilt, and saved again", w);
		w.rt.restoreFrom(A, Filepath.Unchecked.getRooted(since)).join();
		assertIts("a backup with it, from before it was saved again", w);
		w.rt.restoreFrom(A, Filepath.Unchecked.getRooted(before)).join();
		assertIts("a backup from before it", w);
		close(w);
		w = client();
		assertIts("and a restart", w);
		login(w, A, NEW);
		assertIts("and a login", w);
	}

	/** The backup is from before the import. Whose a file of that name is now is told by the file, not by its name. */
	@Test
	public void aRestoreTakesNobodyElsesFile() throws Exception
	{
		for (String how : new String[]{"theirs comes later", "theirs is there", "its own comes back"})
		{
			old = seed(9041, 12, A);
			Client w = client();
			awaitUpgraded(w, old);
			Map<String, Long> first = filled(w.rt, A);
			Path before = root.resolve("before.bak");
			w.rt.backupTo(A, Filepath.Unchecked.getRooted(before)).join();
			trade(true, 4);
			login(w, A, NEW);
			assertEquals(how, first.size() + 1, filled(w.rt, A).size());
			byte[] saved = Files.readAllBytes(root.resolve(FILE));
			Files.delete(root.resolve(FILE));
			String theirs = how.equals("theirs is there") ? trade(true, 7) : null;
			w.rt.restoreFrom(A, Filepath.Unchecked.getRooted(before)).join();
			looksAgain(w);
			assertEquals(how, first, filled(w.rt, A));
			close(w);
			w = client();
			if (how.startsWith("its own"))
			{
				Files.write(root.resolve(FILE), saved);
				v1MayChange(root.resolve(FILE));
				looksAgain(w);
				assertEquals(how, Collections.emptyList(), offered(w));
				assertEquals(how, first.size() + 1, filled(w.rt, A).size());
			}
			else
			{
				theirs = theirs == null ? trade(true, 7) : theirs;
				looksAgain(w);
				assertEquals(how, Collections.singletonList(FILE), offered(w));
				login(w, B, NEW);
				String more = trade(false, 5);
				looksAgain(w);
				Map<String, Long> of = new HashMap<>();
				of.put(theirs, 7L);
				of.put(more, 5L);
				assertEquals(how, of, filled(w.rt, B));
				assertEquals(how, first, filled(w.rt, A));
			}
			again();
		}
	}

	/** 1.x clients that write whose a file is: it goes to that account, whoever had one of this name. */
	@Test
	public void theFileSaysItIsAnothers() throws Exception
	{
		for (boolean known : new boolean[]{false, true})
		{
			Client w = imported();
			if (known)
			{
				String b = seed(9042, 12, B);
				looksAgain(w);
				awaitUpgraded(w, b);
			}
			Files.delete(root.resolve(FILE));
			String theirs = trade(true, 7);
			JsonObject o = new JsonParser().parse(new String(Files.readAllBytes(root.resolve(FILE)), StandardCharsets.UTF_8)).getAsJsonObject();
			o.addProperty("accountId", B);
			Files.write(root.resolve(FILE), o.toString().getBytes(StandardCharsets.UTF_8));
			v1MayChange(root.resolve(FILE));
			looksAgain(w);
			await("it is theirs", () -> w.rt.upgraded(B));
			assertIts("known " + known, w);
			assertEquals("known " + known, 7L, (long) filled(w.rt, B).getOrDefault(theirs, 0L));
			again();
		}
	}

	/** The file had nothing but an open order when it was imported. The released 1.x gives the order another id at each save. */
	@Test
	public void theOneOrderItHadGoesOn() throws Exception
	{
		for (String then : new String[]{"goes on", "is finished", "is cancelled", "is finished, and another", "is finished, no start"})
		{
			old = seed(9041, 12, A);
			Client w = client();
			awaitUpgraded(w, old);
			x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
			x.startEmpty(NEW);
			V1ClientSim.Order o = then.endsWith("no start") ? x.found(0, ITEM, true, 10, 9_000, 1) : x.place(ITEM, true, 10, 9_000, 1, now.addAndGet(60_000));
			x.snapshot(o, 3, now.addAndGet(60_000));
			x.logout();
			login(w, A, NEW);
			assertEquals(then, 4, units(w, A));
			x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
			x.login(NEW);
			V1ClientSim.Order on = new V1ClientSim.Order(NEW, 0, ITEM, true, 10, 9_000, o.started);
			on.filled = 4;
			x.snapshot(on, then.startsWith("is finished") ? 6 : 2, then.equals("is cancelled"), now.addAndGet(60_000));
			if (then.endsWith("another"))
			{
				x.place(ITEM, true, 5, 9_000, 5, now.addAndGet(60_000));
			}
			x.logout();
			looksAgain(w);
			assertEquals(then, Collections.emptyList(), offered(w));
			assertEquals(then, "There is no history of " + NEW + " here that waits for its account", refused(w.rt.claim(FILE, B)));
			assertEquals(then, then.endsWith("another") ? 15 : then.startsWith("is finished") ? 10 : 6, units(w, A));
			again();
		}
	}

	private static final int ITEM = 7_001;

	private long units(Client w, String hash)
	{
		Map<String, Long> out = new HashMap<>();
		w.rt.read(() ->
		{
			w.rt.profile().account(hash).loadItem(ITEM, e ->
			{
				if (e.getRecord() instanceof FillRecord)
				{
					out.put(((FillRecord) e.getRecord()).ref(), ((FillRecord) e.getRecord()).getQty());
				}
			});
			return null;
		}).join();
		return out.values().stream().mapToLong(q -> q).sum();
	}

	/** 1.x under that name records a trade, in a file it starts or in the one there is. Its id. */
	private String trade(boolean anew, int qty)
	{
		x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		if (anew)
		{
			x.startEmpty(NEW);
		}
		else
		{
			x.login(NEW);
		}
		V1ClientSim.Order o = x.place(ITEM, true, qty, 9_000, qty, now.addAndGet(60_000));
		x.logout();
		return o.uuids.iterator().next();
	}

	/** Nothing is made of it once the account is deleted; it comes back with the account. */
	@Test
	public void theAccountIsDeleted() throws Exception
	{
		Client w = imported();
		String key = w.rt.deleteAccount(A, false).join();
		looksAgain(w);
		assertEquals(Collections.emptyList(), offered(w));
		close(w);
		w = client();
		looksAgain(w);
		assertEquals("at the next start", Collections.emptyList(), offered(w));
		w.rt.bringBack(key).join();
		assertIts("back", w);
		oneMore(5);
		assertIts("back, and saved again", w);
	}

	/** Two accounts had the name, one after the other, and both are deleted. The file there now is the second one's. */
	@Test
	public void bothHoldersAreDeleted() throws Exception
	{
		Client w = imported();
		Files.delete(root.resolve(FILE));
		String theirs = trade(true, 7);
		looksAgain(w);
		login(w, B, NEW);
		assertEquals(Collections.singletonMap(theirs, 7L), filled(w.rt, B));
		String second = w.rt.deleteAccount(B, false).join();
		String first = w.rt.deleteAccount(A, false).join();
		w.rt.bringBack(first).join();
		assertIts("the first one is back: the file isn't its own, and its account is deleted", w);
		login(w, A, NEW);
		assertIts("it logs in under that name again", w);
		w.rt.bringBack(second).join();
		assertIts("both are back", w);
		assertEquals(Collections.singletonMap(theirs, 7L), filled(w.rt, B));
	}

	/** The first holder has the name again, and the second one's account is deleted: the file is still that one's. */
	@Test
	public void theFirstHolderHasTheNameAgain() throws Exception
	{
		Client w = imported();
		Files.delete(root.resolve(FILE));
		String theirs = trade(true, 7);
		looksAgain(w);
		login(w, B, NEW);
		String second = w.rt.deleteAccount(B, false).join();
		login(w, A, NEW);
		assertIts("logged in", w);
		w.rt.bringBack(second).join();
		assertIts("both are here", w);
		assertEquals(Collections.singletonMap(theirs, 7L), filled(w.rt, B));
	}

	/** The same at the first login under the name, which says whose the file is. Half of it is written then, or another program holds it. */
	@Test
	public void theFileCantBeReadAtTheFirstLogin() throws Exception
	{
		for (boolean half : new boolean[]{true, false})
		{
			old = seed(9041, 12, A);
			Client w = client();
			awaitUpgraded(w, old);
			all = filled(w.rt, A);
			String id = trade(true, 4);
			looksAgain(w);
			Path f = root.resolve(FILE);
			byte[] saved = Files.readAllBytes(f);
			try (FileChannel held = FileChannel.open(f, StandardOpenOption.READ, StandardOpenOption.WRITE))
			{
				if (half)
				{
					held.truncate(saved.length / 2);
				}
				else
				{
					held.lock();
				}
				w.rt.onLogin(A, NEW, now.addAndGet(60_000));
				settle();
			}
			if (half)
			{
				Files.write(f, saved);
			}
			v1MayChange(f);
			w.rt.onLogout(A);
			settle();
			all.put(id, 4L);
			assertIts(half ? "written" : "let go", w);
			again();
		}
	}

	/** Another program holds it when the client starts, and still when the player logs in. */
	@Test
	public void theFileIsHeldAtTheStart() throws Exception
	{
		old = seed(9041, 12, A);
		Client w = client();
		awaitUpgraded(w, old);
		all = filled(w.rt, A);
		close(w);
		all.put(trade(true, 4), 4L);
		Path f = root.resolve(FILE);
		try (FileChannel held = FileChannel.open(f, StandardOpenOption.READ, StandardOpenOption.WRITE))
		{
			held.lock();
			w = client();
			awaitUpgraded(w, old);
			looksAgain(w);
			w.rt.onLogin(A, NEW, now.addAndGet(60_000));
			settle();
		}
		assertIts("let go", w);
	}

	/** Damaged when the client starts, and still when the player logs in. 1.x saves it whole again while 2.0 runs. */
	@Test
	public void theFileIsDamagedAtTheStart() throws Exception
	{
		old = seed(9042, 12, A);
		Client w = client();
		awaitUpgraded(w, old);
		all = filled(w.rt, A);
		Map<String, Long> own = new HashMap<>(all);
		close(w);
		all.put(trade(true, 4), 4L);
		Path f = root.resolve(FILE);
		byte[] saved = Files.readAllBytes(f);
		Files.write(f, Arrays.copyOf(saved, saved.length / 2));
		v1MayChange(f);
		w = client();
		awaitUpgraded(w, old);
		looksAgain(w);
		login(w, A, NEW);
		looksAgain(w);
		assertEquals(own, filled(w.rt, A));
		Files.write(f, saved);
		v1MayChange(f);
		assertIts("saved again", w);
	}

	/** The login that says whose the damaged file is comes while the client starts and still reads it, or after that. */
	@Test
	public void theLoginComesWhileTheDamagedFileIsRead() throws Exception
	{
		for (boolean during : new boolean[]{true, false})
		{
			for (boolean known : new boolean[]{true, false})
			{
				String when = "a login " + (during ? "while it is read" : "after that") + (known ? "" : ", of an account 2.0 has nothing of");
				old = seed(9043, 12, A);
				Client w = client();
				awaitUpgraded(w, old);
				all = filled(w.rt, A);
				close(w);
				String id = trade(true, 4);
				Path f = root.resolve(FILE);
				byte[] saved = Files.readAllBytes(f);
				Files.write(f, Arrays.copyOf(saved, saved.length / 2));
				v1MayChange(f);
				java.util.concurrent.CompletableFuture<Void> loggedIn = new java.util.concurrent.CompletableFuture<>();
				V2Runtime[] rt = {null};
				Runnable login = () ->
				{
					rt[0].onLogin(known ? A : B, NEW, now.addAndGet(60_000));
					rt[0].read(() -> null).join();
					loggedIn.complete(null);
				};
				whileItIsRead = during ? login : null;
				w = clientWith(r -> rt[0] = r);
				await("read", () -> rt[0].statuses().get(FILE) != null && rt[0].statuses().get(FILE).getState() == MigrationStatus.State.FAILED);
				if (!during)
				{
					login.run();
				}
				loggedIn.get(60, java.util.concurrent.TimeUnit.SECONDS);
				if (!known)
				{
					await(when + ": it records", () -> rt[0].read(() -> rt[0].accountRuntime(B) != null).join());
					again();
					continue;
				}
				settle();
				w.rt.onLogout(A);
				settle();
				Files.write(f, saved);
				v1MayChange(f);
				all.put(id, 4L);
				assertIts(when + ": saved again", w);
				again();
			}
		}
	}

	/**
	 * An account logs in while its file is read. Later somebody else has the name, who has nothing here yet: that one is recorded too, and
	 * the file stays the first one's.
	 */
	@Test
	public void somebodyElseHasTheNameAfterALoginWhileItIsRead() throws Exception
	{
		old = seed(9041, 12, B);
		trade(true, 4);
		Files.delete(root.resolve(old + ".json")); // (only the file under the new name is here)
		java.util.concurrent.CompletableFuture<Void> loggedIn = new java.util.concurrent.CompletableFuture<>();
		V2Runtime[] rt = {null};
		whileItIsRead = () ->
		{
			rt[0].onLogin(A, NEW, now.addAndGet(60_000));
			rt[0].read(() -> null).join();
			loggedIn.complete(null);
		};
		clientWith(r -> rt[0] = r);
		loggedIn.get(60, java.util.concurrent.TimeUnit.SECONDS);
		await("its file is in", () -> rt[0].upgraded(A));
		assertEquals(1, filled(rt[0], A).size());
		settle();
		rt[0].onLogout(A);
		settle();
		rt[0].onLogin(B, NEW, now.addAndGet(60_000));
		await("it records", () -> rt[0].upgraded(B));
		settle();
		assertEquals("whose the file is", A, rt[0].statuses().get(FILE).getAccountHash());
		rt[0].onLogout(B);
	}

	/** The file 2.0 took in before is damaged now: it is read again when it changes, not every minute and at every login. */
	@Test
	public void aDamagedFileIsReadOnce() throws Exception
	{
		Client w = imported();
		Map<String, Long> before = new HashMap<>(all);
		oneMore(5);
		Path f = root.resolve(FILE);
		byte[] saved = Files.readAllBytes(f), damaged = saved.clone();
		Arrays.fill(damaged, saved.length / 2, saved.length, (byte) ' ');
		java.nio.file.attribute.FileTime then = Files.getLastModifiedTime(f);
		Files.write(f, damaged);
		Files.setLastModifiedTime(f, then);
		v1MayChange(f);
		looksAgain(w);
		assertEquals(before, filled(w.rt, A));
		// whole again, but it doesn't show: whoever reads it now, reads it every time
		Files.write(f, saved);
		Files.setLastModifiedTime(f, then);
		looksAgain(w);
		login(w, A, NEW);
		assertEquals("read again", before, filled(w.rt, A));
		Files.setLastModifiedTime(f, java.nio.file.attribute.FileTime.fromMillis(then.toMillis() + 5_000));
		v1MayChange(f);
		assertIts("changed", w);
	}

	/** Another program holds the file for a moment, just when the login would read it. */
	@Test
	public void theFileIsHeldAtTheLogin() throws Exception
	{
		Client w = imported();
		oneMore(5);
		try (FileChannel held = FileChannel.open(root.resolve(FILE), StandardOpenOption.READ, StandardOpenOption.WRITE))
		{
			held.lock(); // (on Windows nobody else can read it then)
			w.rt.onLogin(A, NEW, now.addAndGet(60_000));
			settle();
		}
		assertIts("a minute later", w);
		w.rt.onLogout(A);
		settle();
		assertIts("logged out", w);
	}

	/** account.json is from before the import (its backup copy was read): the file waits for a login once more, and is in once. */
	@Test
	public void theNoteIsLost() throws Exception
	{
		Client w = imported();
		close(w);
		for (String name : new String[]{"account.json", "account.json.bak"})
		{
			Path f = root.resolve("accounts").resolve(A).resolve(name);
			JsonObject o = new JsonParser().parse(new String(Files.readAllBytes(f), StandardCharsets.UTF_8)).getAsJsonObject();
			o.remove("imports");
			Files.write(f, o.toString().getBytes(StandardCharsets.UTF_8));
		}
		w = client();
		looksAgain(w);
		assertEquals(Collections.singletonList(FILE), offered(w));
		login(w, A, NEW);
		assertIts("in again", w);
		close(w);
		assertIts("and a restart", client());
	}
}
