package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.model.Quality;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** An account renamed since 1.x saved its file under the old name, and what it takes to give it that file. */
abstract class ClaimFixture extends MultiClientFixture
{
	static final String A = "9831";
	static final String NEW = "New Name";
	String old;
	Map<String, Long> fromFile;

	/** The files {@link #file} made, by seed. */
	private final Map<Long, byte[]> made = new HashMap<>();

	/** A 1.x file as the release saves it: it doesn't say whose it is. Made anew it is the same file, with the same ids. */
	Path file(long seed) throws Exception
	{
		old = seed(seed, 25, A);
		Path f = root.resolve(old + ".json");
		if (made.containsKey(seed))
		{
			Files.write(f, made.get(seed));
			v1MayChange(f);
			return f;
		}
		JsonObject o = new JsonParser().parse(new String(Files.readAllBytes(f), StandardCharsets.UTF_8)).getAsJsonObject();
		o.remove("accountId");
		Files.write(f, o.toString().getBytes(StandardCharsets.UTF_8));
		// it gives each offer an id, also those of files from before it did
		V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.login(old);
		x.logout();
		v1MayChange(f);
		made.put(seed, Files.readAllBytes(f));
		return f;
	}

	ClaimFixture()
	{
		aloneIsQuick = true;
	}

	/** What a login under the old name gives. */
	void expected() throws Exception
	{
		Client w = client();
		w.rt.onLogin(A, old, now.get());
		awaitUpgraded(w, old);
		fromFile = filled(w.rt, A);
		assertTrue(fromFile.size() > 20);
		w.rt.onLogout(A);
		close(w);
		com.google.common.io.MoreFiles.deleteRecursively(root.resolve("accounts"), com.google.common.io.RecursiveDeleteOption.ALLOW_INSECURE);
	}

	Client waiting() throws Exception
	{
		Client w = client();
		await("read", () -> w.rt.claimable().stream().anyMatch(x -> x.getOrders() != null));
		return w;
	}

	void trade2(Client w, String id, String name) throws Exception
	{
		w.rt.onLogin(A, name, now.addAndGet(60_000));
		await("open", () -> w.rt.upgraded(A));
		w.rt.observe(A, trade(id, true, 5, 50_000, now.get()), now.get(), now.get(), Quality.LIVE).join();
		w.rt.onLogout(A);
		settle();
	}

	static Map<String, Long> plus(Map<String, Long> a, String... ids)
	{
		Map<String, Long> out = new HashMap<>(a);
		Arrays.asList(ids).forEach(id -> out.put(id, 5L));
		return out;
	}

	static Map<String, Long> plus(Map<String, Long> a, Map<String, Long> b)
	{
		Map<String, Long> all = new HashMap<>(a);
		all.putAll(b);
		return all;
	}

	static String refused(CompletableFuture<?> f)
	{
		try
		{
			f.join();
		}
		catch (CompletionException e)
		{
			assertTrue(String.valueOf(e.getCause()), e.getCause() instanceof IllegalStateException);
			return e.getCause().getMessage();
		}
		fail("not refused");
		return null;
	}

	List<String> offered(Client w)
	{
		return w.rt.claimable().stream().map(Claims.Claimable::getFile).collect(Collectors.toList());
	}

	void assertStays(String what, Client w, Map<String, Long> want) throws Exception
	{
		settle();
		assertEquals(what, want, filled(w.rt, A));
		assertEquals(what, 0, w.rt.pendingDeletions(A).join().getTrades().size());
		assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
		settle();
		assertEquals(what + ", rebuilt", want, filled(w.rt, A));
	}

	/** After the rename 1.x started a file of its own, nearly empty. */
	void ownFile() throws Exception
	{
		ownFile(false);
	}

	/** @param firstTaken an order of the old file is open in the first slot */
	void ownFile(boolean firstTaken) throws Exception
	{
		V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.startEmpty(NEW);
		if (firstTaken)
		{
			x.found(0, 1333, true, 100, 9_000, 40);
		}
		x.place(1333, true, 4, 9_000, 4, now.addAndGet(60_000));
		x.logout();
	}

	/** What is in {@code accounts}, of this account. */
	List<String> folders() throws Exception
	{
		try (Stream<Path> s = Files.list(root.resolve("accounts")))
		{
			return s.map(p -> p.getFileName().toString()).filter(n -> n.startsWith(A) && !n.endsWith(".lock")).sorted().collect(Collectors.toList());
		}
	}

	/** What a way back needs of the file: its bytes from before the claim, by the name the claim has. */
	void assertOriginalKept(byte[] was) throws Exception
	{
		Path account = root.resolve("accounts").resolve(A);
		String name = new JsonParser().parse(new String(Files.readAllBytes(account.resolve("account.json")), StandardCharsets.UTF_8))
			.getAsJsonObject().getAsJsonObject("migration").getAsJsonObject("claim").get("original").getAsString();
		assertEquals(java.util.Collections.singletonList(name), copies().stream().filter(c -> c.startsWith("claimed-")).collect(Collectors.toList()));
		try (java.io.InputStream in = new java.util.zip.GZIPInputStream(Files.newInputStream(root.resolve("accounts").resolve(".1x").resolve(name))))
		{
			org.junit.Assert.assertArrayEquals(was, in.readAllBytes());
		}
	}

	List<String> copies() throws Exception
	{
		Path dir = root.resolve("accounts").resolve(".1x");
		if (!Files.isDirectory(dir))
		{
			return java.util.Collections.emptyList();
		}
		try (Stream<Path> s = Files.list(dir))
		{
			return s.map(p -> p.getFileName().toString()).filter(n -> !n.endsWith(".tmp")).sorted().collect(Collectors.toList());
		}
	}

	void looksAgain(Client w) throws Exception
	{
		now.addAndGet(120_000);
		w.rt.tickNow().join();
		w.rt.checkV1Soon();
		settle();
	}

	/** Everything there was goes: the next account of the same name starts anew. */
	void again() throws Exception
	{
		tearDownClients();
		v1Seen.clear();
		clients.clear();
		setUpClients();
		now.addAndGet(60_000);
	}
}
