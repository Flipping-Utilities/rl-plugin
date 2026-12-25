package com.flippingutilities.v2.runtime;

import com.flippingutilities.SlowTests;
import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.storage.DirFaults;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import net.runelite.client.util.Filepath;
import org.junit.Test;
import org.junit.experimental.categories.Category;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Whatever step of a claim, a rebuild or a restore fails, and wherever the client dies: the account has its history from before or the
 * whole new one, at once or a minute later, never an empty one or a part, and it goes on recording. (With sync: {@link MultiPcSyncTest}.)
 */
@Category(SlowTests.class)
public class ClaimStepsTest extends ClaimFixture
{
	private static final String[] ACCOUNTS = {"new", "traded in 2.0", "traded in 2.0, logged in", "own file", "own file, logged in"};
	/** Otherwise each step is tried with one kind of account, in turn: {@code -Dfu.claimSteps=all} takes hours on Windows. */
	private static final boolean ALL = "all".equals(System.getProperty("fu.claimSteps"));
	private final StringBuilder bad = new StringBuilder();
	private int runs;

	private Map<String, Long> own;
	private Map<String, Long> all;

	private Client ready(String how) throws Exception
	{
		file(9009);
		if (fromFile == null)
		{
			expected();
		}
		if (how.startsWith("own file"))
		{
			ownFile();
		}
		Client w = waiting();
		if (!how.equals("new"))
		{
			trade2(w, "before", NEW);
		}
		own = how.equals("new") ? new HashMap<>() : filled(w.rt, A);
		all = plus(fromFile, own);
		if (how.endsWith("logged in"))
		{
			w.rt.onLogin(A, NEW, now.addAndGet(60_000));
			settle();
		}
		return w;
	}

	/** Null when it is done; what a player reads otherwise. */
	private static String said(CompletableFuture<?> f)
	{
		return f.handle((v, x) ->
		{
			Throwable c = x instanceof CompletionException && x.getCause() != null ? x.getCause() : x;
			return c == null ? null : c instanceof IllegalStateException ? c.getMessage() : "not for a player: " + c;
		}).join();
	}

	/** What is wrong with what the account has, null: nothing. */
	private String wrong(Client w, boolean claimed)
	{
		Map<String, Long> want = claimed ? all : own;
		if (!w.rt.upgraded(A))
		{
			return want.isEmpty() ? null : "not open";
		}
		Map<String, Long> got = filled(w.rt, A);
		return got.equals(want) ? null : got.size() + " trades for " + want.size() + (claimed ? " with the file" : " without it");
	}

	private void check(List<String> found, String when, String wrong)
	{
		if (wrong != null)
		{
			found.add(when + ": " + wrong);
		}
	}

	private void trades(Client w, String id, boolean loggedIn) throws Exception
	{
		now.addAndGet(60_000);
		if (!loggedIn)
		{
			w.rt.onLogin(A, NEW, now.get());
		}
		w.rt.observe(A, trade(id, true, 5, 50_000, now.get()), now.get(), now.get(), Quality.LIVE).join();
		w.rt.onLogout(A);
		settle();
		own.put(id, 5L);
		all.put(id, 5L);
	}

	private void isOffered(List<String> found, String when, Client w, boolean claimed) throws Exception
	{
		if (claimed)
		{
			check(found, when, offered(w).isEmpty() ? null : "offered though it is taken");
			return;
		}
		long end = System.currentTimeMillis() + 20_000;
		while (!offered(w).contains(old + ".json") && System.currentTimeMillis() < end)
		{
			Thread.sleep(20);
		}
		check(found, when, offered(w).contains(old + ".json") ? null : "not offered");
		check(found, when, copies().stream().anyMatch(c -> c.startsWith(A)) ? "a copy of the file is left: " + copies() : null);
	}

	/** From here on nothing fails any more: a trade, a restart, a rebuild, and the claim if it isn't made. */
	private void goesOn(List<String> found, Client w, boolean claimed, boolean loggedIn, boolean restartFirst) throws Exception
	{
		trades(w, "s1", loggedIn);
		check(found, "played", wrong(w, claimed));
		isOffered(found, "played", w, claimed);
		if (!claimed && !restartFirst)
		{
			check(found, "claimed again", said(w.rt.claim(old + ".json", A, NEW)));
			claimed = true;
			settle();
			check(found, "claimed again", wrong(w, true));
		}
		for (int i = 0; i < 2; i++)
		{
			w.rt.cleanUpNow().join();
			close(w);
			now.addAndGet(60_000);
			w = client();
			w.rt.read(() -> null).join();
			settle();
			check(found, "started again", wrong(w, claimed));
			isOffered(found, "started again", w, claimed);
			if (claimed || own.size() > 1) // (an account without a 1.x file has nothing to be rebuilt from)
			{
				said(w.rt.rebuild(A, MigrationMode.RECALC, null, null));
				settle();
				check(found, "rebuilt", wrong(w, claimed));
			}
			if (!claimed)
			{
				check(found, "claimed later", said(w.rt.claim(old + ".json", A, NEW)));
				claimed = true;
				settle();
				check(found, "claimed later", wrong(w, true));
			}
			trades(w, "s2-" + i, false);
		}
		check(found, "at the end", wrong(w, true));
	}

	private void note(String what, List<String> found) throws Exception
	{
		runs++;
		if (!found.isEmpty())
		{
			bad.append(what).append(": ").append(found).append(' ').append(folders()).append(copies()).append('\n');
		}
	}

	/** One step fails, once or until the claim is over. */
	@Test
	public void eachStepOfAClaimFails() throws Exception
	{
		for (int kind = 0; kind < ACCOUNTS.length; kind++)
		{
			String how = ACCOUNTS[kind];
			for (boolean forGood : new boolean[]{false, true})
			{
				for (int n = 0; ; n++)
				{
					if (!ALL && (n + kind) % ACCOUNTS.length != 0)
					{
						continue;
					}
					Client w = ready(how);
					Steps s = Steps.fail(n, forGood);
					String said;
					try (DirFaults d = s.on())
					{
						said = said(w.rt.claim(old + ".json", A, NEW));
					}
					if (s.failed == null)
					{
						assertEquals(how, null, said);
						assertTrue(how + " " + n, n > 5);
						again();
						break;
					}
					List<String> found = new ArrayList<>();
					boolean claimed = said == null;
					check(found, "message", said != null && said.startsWith("not for a player") ? said : null);
					settle();
					String at = wrong(w, claimed);
					check(found, "at once", "not open".equals(at) && (claimed || V2Runtime.AWAY.equals(said)) ? null : at);
					w.rt.tickNow().join();
					settle();
					check(found, "a minute later", wrong(w, claimed));
					check(found, "a minute later", copies().stream().filter(c -> c.startsWith("claimed-")).count() == (claimed ? 1 : 0) ? null
						: "the file's bytes: " + copies());
					goesOn(found, w, claimed, how.endsWith("logged in"), n % 2 == 0);
					note(how + ", step " + n + " (" + s.failed + ") " + (forGood ? "for good" : "once") + ", said " + said, found);
					again();
				}
			}
		}
		System.out.println("STEPS of a claim that failed: " + runs);
		assertEquals("", bad.toString());
	}

	/** The client dies before each step. */
	@Test
	public void aCrashBeforeEachStepOfAClaim() throws Exception
	{
		for (int kind = 0; kind < ACCOUNTS.length; kind++)
		{
			String how = ACCOUNTS[kind];
			Client w = ready(how);
			Steps s = Steps.copies(this::copyProfile);
			try (DirFaults d = s.on())
			{
				w.rt.claim(old + ".json", A, NEW).join();
			}
			settle();
			assertEquals(how, null, wrong(w, true));
			s.left.add(copyProfile());
			s.names.add("(done)");
			Map<String, Long> own0 = own, all0 = all;
			boolean any = false;
			Map<Path, String> seen = new HashMap<>(v1Seen);
			for (int i = 0; i < s.left.size(); i++)
			{
				if (!ALL && (i + kind) % ACCOUNTS.length != 0 && i < s.left.size() - 1)
				{
					continue;
				}
				again();
				v1Seen.putAll(seen); // (the copies have the same files)
				root = s.left.get(i);
				own = new HashMap<>(own0);
				all = new HashMap<>(all0);
				Client next = client();
				next.rt.read(() -> null).join();
				settle();
				boolean claimed = next.rt.claimedFile(A).join() != null;
				assertTrue(how + ": once it is done it stays done", claimed || !any);
				any |= claimed;
				List<String> found = new ArrayList<>();
				check(found, "started", wrong(next, claimed));
				goesOn(found, next, claimed, false, i % 2 == 0);
				note(how + ", died before step " + i + " (" + s.names.get(i) + ")", found);
			}
			assertTrue(how, any);
			again();
		}
		System.out.println("STEPS of a claim at which it died: " + runs);
		assertEquals("", bad.toString());
	}

	/** The claimed file, or what the new folder gets of the old one, can't be read just then. */
	@Test
	public void aFileIsHeldDuringAClaim() throws Exception
	{
		for (String how : ACCOUNTS)
		{
			for (String what : new String[]{"the claimed file, from the start", "the claimed file, once the folder is aside", "session.json"})
			{
				if (how.equals("new") && !what.contains("from the start"))
				{
					continue;
				}
				Client w = ready(how);
				Path f = root.resolve(old + ".json");
				RandomAccessFile[] lock = {null};
				String said;
				if (what.contains("from the start"))
				{
					lock[0] = held(f);
				}
				try (DirFaults d = DirFaults.refuse((from, to) ->
				{
					if (lock[0] == null && to.contains(".before-claim-"))
					{
						lock[0] = held(what.equals("session.json") ? root.resolve("accounts").resolve(A).resolve("session.json") : f);
					}
					return false;
				}))
				{
					// (an open file keeps its folder where it is on Windows: then that is what fails)
					said = said(w.rt.claim(old + ".json", A, NEW));
				}
				lock[0].close();
				List<String> found = new ArrayList<>();
				check(found, "message", said != null && said.startsWith("not for a player") ? said : null);
				settle();
				w.rt.tickNow().join();
				settle();
				check(found, "a minute later", wrong(w, said == null));
				goesOn(found, w, said == null, how.endsWith("logged in"), true);
				note(how + ", " + what + " is held, said " + said, found);
				again();
			}
		}
		assertEquals("", bad.toString());
	}

	private static RandomAccessFile held(Path f)
	{
		try
		{
			RandomAccessFile r = new RandomAccessFile(f.toFile(), "rw");
			r.getChannel().lock();
			return r;
		}
		catch (Exception e)
		{
			throw new IllegalStateException("couldn't hold " + f, e);
		}
	}

	/** An ordinary account: each step of a rebuild or a restore fails, the last one throws, or session.json is held. */
	@Test
	public void eachStepOfARebuildOrARestoreFails() throws Exception
	{
		String x = "9841";
		for (String op : new String[]{"rebuild", "restore"})
		{
			for (boolean forGood : new boolean[]{false, true})
			{
				for (int n = -2; ; n++)
				{
					if (!ALL && n >= 0 && (n % 2 == 0) == forGood)
					{
						continue;
					}
					String name = seed(301, 20, x);
					Client w = client();
					awaitUpgraded(w, name);
					w.rt.onLogin(x, name, now.addAndGet(60_000));
					w.rt.observe(x, trade("one", true, 5, 50_000, now.get()), now.get(), now.get(), Quality.LIVE).join();
					settle();
					Path b = root.resolve("b.jsonl");
					w.rt.backupTo(x, Filepath.Unchecked.getRooted(b)).join();
					Map<String, Long> then = filled(w.rt, x);
					w.rt.observe(x, trade("two", true, 5, 50_000, now.addAndGet(60_000)), now.get(), now.get(), Quality.LIVE).join();
					settle();
					Map<String, Long> mine = filled(w.rt, x);
					Steps s = Steps.fail(n, forGood);
					RandomAccessFile[] lock = {null};
					if (n == -1)
					{
						w.rt.beforeRebuildDoneForTest = h ->
						{
							throw new IllegalStateException("test");
						};
					}
					String said;
					int step = n;
					try (DirFaults d = n >= 0 ? s.on() : DirFaults.refuse((from, to) ->
					{
						if (step == -2 && to.equals(x) && lock[0] == null)
						{
							try (java.util.stream.Stream<Path> l = Files.list(root.resolve("accounts")))
							{
								lock[0] = held(l.filter(p -> p.getFileName().toString().startsWith(x + ".")
									&& !p.getFileName().toString().contains("building")).findFirst().get().resolve("session.json"));
							}
							catch (java.io.IOException e)
							{
								throw new java.io.UncheckedIOException(e);
							}
						}
						return false;
					}))
					{
						said = said(op.equals("rebuild") ? w.rt.rebuild(x, MigrationMode.RECALC, null, null)
							: w.rt.restoreFrom(x, Filepath.Unchecked.getRooted(b)));
					}
					w.rt.beforeRebuildDoneForTest = null;
					if (lock[0] != null)
					{
						lock[0].close();
					}
					if (n >= 0 && s.failed == null)
					{
						assertEquals(op, null, said);
						assertTrue(op + " " + n, n > 5);
						again();
						break;
					}
					settle();
					w.rt.tickNow().join();
					settle();
					Map<String, Long> want = new HashMap<>(op.equals("restore") && said == null ? then : mine);
					List<String> found = new ArrayList<>();
					check(found, "a minute later", same(w, x, want));
					w.rt.observe(x, trade("three", true, 5, 50_000, now.addAndGet(60_000)), now.get(), now.get(), Quality.LIVE).join();
					w.rt.onLogout(x);
					settle();
					want.put("three", 5L);
					check(found, "played", same(w, x, want));
					close(w);
					now.addAndGet(60_000);
					Client next = client();
					next.rt.read(() -> null).join();
					settle();
					check(found, "started again", same(next, x, want));
					assertTrue(next.rt.rebuild(x, MigrationMode.RECALC, null, null).join());
					settle();
					check(found, "rebuilt", same(next, x, want));
					note(op + ", " + (n == -2 ? "session.json is held" : n == -1 ? "the last step throws" : "step " + n + " (" + s.failed + ")")
						+ (forGood ? " for good" : " once") + ", said " + said, found);
					again();
				}
			}
		}
		System.out.println("STEPS of a rebuild or a restore that failed: " + runs);
		assertEquals("", bad.toString());
	}

	private String same(Client w, String hash, Map<String, Long> want)
	{
		Map<String, Long> got = w.rt.upgraded(hash) ? filled(w.rt, hash) : Collections.emptyMap();
		return got.equals(want) ? null : got.size() + " trades for " + want.size();
	}
}
