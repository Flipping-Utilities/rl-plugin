package com.flippingutilities.controller;

import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.FlippingItem;
import com.flippingutilities.utilities.Safely;
import com.flippingutilities.v2.runtime.V2Runtime;
import com.flippingutilities.v2.storage.StarStore;
import com.flippingutilities.v2.storage.StarStore.Star;
import com.flippingutilities.v2.ui.v1.V1SidebarSource;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import net.runelite.client.util.Filepath;

/**
 * The {@link StarStore} of the loaded history folder: takes over each account's 1.x stars once, picks up what other
 * clients star, and keeps the loaded 1.x copies in step, which the Classic sidebar shows and edits. File work runs on
 * the plugin's IO thread.
 */
final class StarsWiring
{
	/** Another client's stars show here within this time (a look at the file's time). */
	private static final long POLL_S = 10;

	private final FlippingPlugin plugin;
	private final Supplier<V2Runtime> runtime;
	private volatile StarStore store;
	private ScheduledFuture<?> poll;

	StarsWiring(FlippingPlugin plugin, Supplier<V2Runtime> runtime)
	{
		this.plugin = plugin;
		this.runtime = runtime;
	}

	/** Null before the first history folder is loaded. Any thread. */
	StarStore store()
	{
		return store;
	}

	/** An account's key in the store: its hash, also for a 1.x file that doesn't say it (known by its name until the login). */
	String keyOf(String accountId)
	{
		V2Runtime r = runtime.get();
		String hash = r == null ? null : r.upgradedHashOf(accountId);
		return hash == null ? accountId : hash;
	}

	private String keyOf(String name, AccountData a)
	{
		return keyOf(a.getAccountId() == null ? name : a.getAccountId());
	}

	/** A history folder was loaded (client thread). */
	void start(Filepath gameRoot)
	{
		stop();
		StarStore s = new StarStore(gameRoot);
		store = s;
		Map<String, Map<Integer, Star>> from1x = new LinkedHashMap<>();
		plugin.getDataHandler().accountsForSync().forEach((name, a) ->
		{
			if (a.getAccountId() != null)
			{
				from1x.computeIfAbsent(a.getAccountId(), k -> new LinkedHashMap<>()).putAll(V1SidebarSource.stars1x(a.getTrades()));
			}
		});
		onIo("reading the stars", () ->
		{
			s.refresh();
			for (Map.Entry<String, Map<Integer, Star>> e : from1x.entrySet())
			{
				s.fill(e.getKey(), null, e.getValue());
			}
			showIn1x();
		});
		PluginIo io = plugin.io();
		if (io != null && !io.isClosed())
		{
			poll = io.scheduler().scheduleWithFixedDelay(() -> Safely.run("reading the stars", () -> unchecked(() ->
			{
				long before = s.version();
				s.refresh();
				if (s.version() != before)
				{
					showIn1x();
				}
			})), POLL_S, POLL_S, TimeUnit.SECONDS);
		}
	}

	void stop()
	{
		if (poll != null)
		{
			poll.cancel(false);
			poll = null;
		}
	}

	/** Client thread. A brand-new account, or a 1.x file that didn't say which account it is, is taken over now. */
	void onLogin(String accountId, String displayName)
	{
		StarStore s = store;
		if (s == null || accountId == null || s.of(accountId) != null)
		{
			return;
		}
		AccountData a = plugin.getDataHandler().viewAccountData(displayName);
		Map<Integer, Star> from1x = a == null ? Collections.emptyMap() : V1SidebarSource.stars1x(a.getTrades());
		onIo("taking over the 1.x stars", () -> s.fill(accountId, displayName, from1x));
	}

	/** Puts the stored stars on the loaded 1.x copies. Any thread. */
	void showIn1x()
	{
		StarStore s = store;
		if (s == null)
		{
			return;
		}
		plugin.getClientThread().invokeLater(() -> plugin.getDataHandler().accountsForSync().forEach((name, a) ->
		{
			Map<Integer, Star> own = s.of(keyOf(name, a));
			if (own == null)
			{
				return;
			}
			for (FlippingItem i : a.getTrades())
			{
				Star star = own.get(i.getItemId());
				i.setFavorite(star != null);
				if (star != null)
				{
					i.setFavoriteCode(star.getCode());
				}
			}
		}));
	}

	/** A star or quick-search code was changed on these accounts in the Classic sidebar (EDT); {@code item} has it. */
	void classicEdit(Collection<String> accountNames, FlippingItem item)
	{
		StarStore s = store;
		if (s == null)
		{
			return;
		}
		Map<String, Map<Integer, Star>> from1x = new LinkedHashMap<>();
		for (String name : accountNames)
		{
			AccountData a = plugin.getDataHandler().viewAccountData(name);
			if (a != null)
			{
				from1x.put(keyOf(name, a), V1SidebarSource.stars1x(a.getTrades()));
			}
		}
		Star star = item.isFavorite() ? new Star(item.getItemName(), item.getFavoriteCode()) : null;
		onIo("saving a star", () -> s.set(from1x.keySet(), item.getItemId(), id -> star, from1x::get));
	}

	private interface FileWork
	{
		void run() throws IOException;
	}

	private static void unchecked(FileWork work)
	{
		try
		{
			work.run();
		}
		catch (IOException e)
		{
			throw new UncheckedIOException(e);
		}
	}

	/** A failure is logged; the stars stay as they were. */
	private void onIo(String what, FileWork work)
	{
		PluginIo io = plugin.io();
		if (io != null)
		{
			io.submit(what, () -> unchecked(work));
		}
	}
}
