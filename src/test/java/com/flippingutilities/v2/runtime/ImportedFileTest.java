package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.migration.MigrationMode;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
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
