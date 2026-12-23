package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.storage.StarStore;
import com.flippingutilities.v2.storage.StarStore.Star;
import com.flippingutilities.v2.storage.v1.V1Archive;
import com.flippingutilities.v2.storage.v1.V1Favourites;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * The accounts' starred items over the loaded history folder's {@link StarStore}: always on the watchlist, and listed by
 * the GE search under their code. Each account's 1.x favourites are taken over once, read from its 1.x file.
 * <p>
 * Reads are any thread. File work runs on {@code files}, except {@link #set}, which its caller waits for (a worker).
 */
@Slf4j
public final class Stars
{
	private final Supplier<V2Runtime> runtimes;
	private final Executor files;
	private volatile StarStore store;
	private volatile V2Runtime of;
	/** Accounts whose 1.x favourites are being read, or couldn't be this session. */
	private final Set<String> filling = ConcurrentHashMap.newKeySet();

	public Stars(Supplier<V2Runtime> runtimes, Executor files)
	{
		this.runtimes = runtimes;
		this.files = files;
	}

	/** The runtime started, stopped or changed (an account opened): accounts not taken over yet are. Any thread. */
	public void runtimeChanged()
	{
		V2Runtime r = runtimes.get();
		if (r == null)
		{
			return;
		}
		if (r != of)
		{
			synchronized (this)
			{
				if (r != of)
				{
					store = new StarStore(r.profile().gameRoot());
					filling.clear();
					of = r;
				}
			}
			refresh();
		}
		StarStore s = store;
		r.v1FilesByAccount().forEach((hash, v1File) ->
		{
			if (s.of(hash) == null && filling.add(hash))
			{
				onFiles("taking over the 1.x favourites", () -> s.fill(hash, null, from1x(r.profile().gameRoot(), hash, v1File)));
			}
		});
	}

	/** Takes in what other clients starred. Any thread (every few seconds: a look at the file's time). */
	public void refresh()
	{
		StarStore s = store;
		if (s != null)
		{
			onFiles("reading the stars", s::refresh);
		}
	}

	private static Map<Integer, Star> from1x(Filepath gameRoot, String hash, String v1File) throws IOException
	{
		return v1File == null || v1File.isEmpty() || !V1Archive.has(gameRoot, hash, v1File) ? Collections.emptyMap()
			: V1Favourites.read(V1Archive.source(gameRoot, hash, v1File));
	}

	/** Changes whenever the stars did. */
	public long version()
	{
		StarStore s = store;
		return s == null ? 0 : s.version();
	}

	/** The items starred on any of the accounts. */
	public Set<Integer> starred(Collection<String> accounts)
	{
		StarStore s = store;
		Set<Integer> out = new LinkedHashSet<>();
		for (String a : accounts)
		{
			Map<Integer, Star> own = s == null ? null : s.of(a);
			if (own != null)
			{
				out.addAll(own.keySet());
			}
		}
		return out;
	}

	/** The GE search code of an item on the first of these accounts that starred it, or null. */
	public String codeOf(Collection<String> accounts, int itemId)
	{
		StarStore s = store;
		for (String a : accounts)
		{
			Map<Integer, Star> own = s == null ? null : s.of(a);
			if (own != null && own.containsKey(itemId))
			{
				return own.get(itemId).getCode();
			}
		}
		return null;
	}

	/** Gives a starred item another code on these accounts, written before it returns; the undo puts each one's back. */
	public Runnable setCode(Collection<String> accounts, int itemId, String name, String code)
	{
		return set(accounts, itemId, before -> before == null ? null : new Star(before.getName() == null ? name : before.getName(), code));
	}

	/** The account's items starred under this GE search code. */
	public Set<Integer> withCode(String account, String code)
	{
		StarStore s = store;
		Map<Integer, Star> own = s == null || account == null || code == null ? null : s.of(account);
		Set<Integer> out = new HashSet<>();
		if (own != null)
		{
			own.forEach((item, star) ->
			{
				if (code.equals(star.getCode()))
				{
					out.add(item);
				}
			});
		}
		return out;
	}

	/**
	 * Stars or unstars an item on these accounts, written before it returns.
	 *
	 * @return puts each account's star back as it was (its code too)
	 */
	public Runnable set(Collection<String> accounts, int itemId, String name, boolean on)
	{
		return set(accounts, itemId, before -> !on ? null : before != null ? before : new Star(name, StarStore.DEFAULT_CODE));
	}

	private Runnable set(Collection<String> accounts, int itemId, java.util.function.UnaryOperator<Star> change)
	{
		StarStore s = store;
		V2Runtime r = of;
		if (s == null || r == null)
		{
			throw new IllegalStateException("2.0 isn't running");
		}
		Map<String, Star> before = new HashMap<>();
		for (String a : accounts)
		{
			Map<Integer, Star> own = s.of(a);
			before.put(a, own == null ? null : own.get(itemId));
		}
		Map<String, String> v1Files = r.v1FilesByAccount();
		write(s, accounts, itemId, r, v1Files, a -> change.apply(before.get(a)));
		return () -> write(s, accounts, itemId, r, v1Files, before::get);
	}

	private static void write(StarStore s, Collection<String> accounts, int itemId, V2Runtime r, Map<String, String> v1Files,
		java.util.function.Function<String, Star> star)
	{
		try
		{
			s.set(accounts, itemId, star, a ->
			{
				try
				{
					// an account that wasn't taken over yet: its 1.x favourites come with the first edit
					return from1x(r.profile().gameRoot(), a, v1Files.get(a));
				}
				catch (IOException e)
				{
					throw new UncheckedIOException(e);
				}
			});
		}
		catch (IOException e)
		{
			throw new UncheckedIOException(e);
		}
	}

	private interface FileWork
	{
		void run() throws IOException;
	}

	/** A failure is logged; the stars stay as they were (an account not taken over is tried again at the next start). */
	private void onFiles(String what, FileWork work)
	{
		try
		{
			files.execute(() ->
			{
				try
				{
					work.run();
				}
				catch (IOException | RuntimeException e)
				{
					log.warn("{} failed", what, e);
				}
			});
		}
		catch (java.util.concurrent.RejectedExecutionException e)
		{
			log.debug("{}: stopping", what);
		}
	}
}
