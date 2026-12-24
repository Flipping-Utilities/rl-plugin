package com.flippingutilities.v2.runtime;

import com.flippingutilities.SlowTests;
import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.storage.DirFaults;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import org.junit.Test;
import org.junit.experimental.categories.Category;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Whatever step of giving a 1.x file back fails, and wherever the client dies: the account has the file's trades or it doesn't, and the
 * file is there for another one exactly then. Each followed by a trade, a restart, a rebuild and the right account's claim.
 */
@Category(SlowTests.class)
public class UnclaimStepsTest extends ClaimFixture
{
	private static final String B = "9832";
	private static final String[] ACCOUNTS = {"new", "traded in 2.0, logged in", "own file"};
	/** Otherwise each step is tried with one kind of account, in turn. */
	private static final boolean ALL = "all".equals(System.getProperty("fu.claimSteps"));
	private final StringBuilder bad = new StringBuilder();
	private int runs;

	private Map<String, Long> own;
	private Map<String, Long> all;
	private byte[] was;

	private Client ready(String how) throws Exception
	{
		Path f = file(9009);
		was = Files.readAllBytes(f);
		if (fromFile == null)
		{
			expected();
		}
		if (how.equals("own file"))
		{
			ownFile();
		}
		Client w = waiting();
		if (!how.equals("new"))
		{
			trade2(w, "before", NEW);
		}
		own = how.equals("new") ? new HashMap<>() : filled(w.rt, A);
		w.rt.claim(old + ".json", A, NEW).join();
		trade2(w, "since", NEW);
		own = plus(own, "since");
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

	private static void check(List<String> found, String when, String wrong)
	{
		if (wrong != null)
		{
			found.add(when + ": " + wrong);
		}
	}

	private static String differs(Map<String, Long> want, Map<String, Long> got)
	{
		return got.equals(want) ? null : got.size() + " trades for " + want.size();
	}

	/** It has the file's trades and nobody is offered the file, or neither. */
	private void looks(List<String> found, String when, Client w, boolean claimed) throws Exception
	{
		check(found, when, differs(claimed ? all : own, filled(w.rt, A)));
		check(found, when, (w.rt.claimedFile(A).join() != null) == claimed ? null : "claimed: " + !claimed);
		if (claimed)
		{
			check(found, when, offered(w).isEmpty() ? null : "offered though it is taken");
			return;
		}
		long end = System.currentTimeMillis() + 20_000;
		while (offered(w).isEmpty() && System.currentTimeMillis() < end)
		{
			Thread.sleep(20);
		}
		check(found, when, offered(w).equals(Arrays.asList(old + ".json")) ? null : "offered: " + offered(w));
		check(found, when, Files.exists(root.resolve(old + ".json")) && Arrays.equals(was, Files.readAllBytes(root.resolve(old + ".json"))) ? null
			: "the file isn't as it was");
		check(found, when, copies().stream().anyMatch(c -> c.startsWith(A)) ? "a copy of the file is left: " + copies() : null);
	}

	private void trades(Client w, String id) throws Exception
	{
		now.addAndGet(60_000);
		w.rt.onLogin(A, NEW, now.get());
		w.rt.observe(A, trade(id, true, 5, 50_000, now.get()), now.get(), now.get(), Quality.LIVE).join();
		w.rt.onLogout(A);
		settle();
		own.put(id, 5L);
		all.put(id, 5L);
	}

	/** From here on nothing fails any more. */
	private void goesOn(List<String> found, Client w, boolean claimed, String how) throws Exception
	{
		trades(w, "s1");
		looks(found, "played", w, claimed);
		w.rt.cleanUpNow().join();
		close(w);
		now.addAndGet(60_000);
		Client next = client();
		next.rt.read(() -> null).join();
		settle();
		looks(found, "started again", next, claimed);
		if (claimed || how.equals("own file")) // (one without a 1.x file has nothing to be rebuilt from)
		{
			check(found, "rebuilt", said(next.rt.rebuild(A, MigrationMode.RECALC, null, null)));
			settle();
			looks(found, "rebuilt", next, claimed);
		}
		if (claimed)
		{
			check(found, "given back later", said(next.rt.unclaim(A)));
			settle();
			looks(found, "given back later", next, false);
		}
		trades(next, "s2");
		check(found, "the right one", said(next.rt.claim(old + ".json", B, "Another")));
		settle();
		check(found, "the right one", differs(fromFile, filled(next.rt, B)));
		check(found, "at the end", differs(own, filled(next.rt, A)));
		close(next);
		Client last = client();
		last.rt.read(() -> null).join();
		settle();
		check(found, "the right one, started again", differs(fromFile, filled(last.rt, B)));
		check(found, "at the end, started again", differs(own, filled(last.rt, A)));
		check(found, "at the end", offered(last).isEmpty() ? null : "offered though it is taken");
	}

	private void note(String what, List<String> found) throws Exception
	{
		runs++;
		if (!found.isEmpty())
		{
			bad.append(what).append(": ").append(found).append(' ').append(folders()).append(copies()).append('\n');
		}
	}

	@Test
	public void eachStepFails() throws Exception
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
						said = said(w.rt.unclaim(A));
					}
					if (s.failed == null)
					{
						assertEquals(how, null, said);
						assertTrue(how + " " + n, n > 5);
						again();
						break;
					}
					List<String> found = new ArrayList<>();
					boolean claimed = said != null;
					check(found, "message", said != null && said.startsWith("not for a player") ? said : null);
					settle();
					now.addAndGet(60_000);
					w.rt.tickNow().join();
					settle();
					looks(found, "a minute later", w, claimed);
					goesOn(found, w, claimed, how);
					note(how + ", step " + n + " (" + s.failed + ") " + (forGood ? "for good" : "once") + ", said " + said, found);
					again();
				}
			}
		}
		System.out.println("STEPS of giving back that failed: " + runs);
		assertEquals("", bad.toString());
	}

	@Test
	public void aCrashBeforeEachStep() throws Exception
	{
		for (int kind = 0; kind < ACCOUNTS.length; kind++)
		{
			String how = ACCOUNTS[kind];
			Client w = ready(how);
			Steps s = Steps.copies(this::copyProfile);
			try (DirFaults d = s.on())
			{
				w.rt.unclaim(A).join();
			}
			settle();
			assertEquals(how, own, filled(w.rt, A));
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
				assertTrue(how + ": once it is done it stays done", !claimed || !any);
				any |= !claimed;
				List<String> found = new ArrayList<>();
				looks(found, "started", next, claimed);
				goesOn(found, next, claimed, how);
				note(how + ", died before step " + i + " (" + s.names.get(i) + ")", found);
			}
			assertTrue(how, any);
			again();
		}
		System.out.println("STEPS of giving back at which it died: " + runs);
		assertEquals("", bad.toString());
	}
}
