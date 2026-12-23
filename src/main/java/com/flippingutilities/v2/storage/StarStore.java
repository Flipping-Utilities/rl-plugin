package com.flippingutilities.v2.storage;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * The starred items of every account of a history folder, in {@code accounts/stars.json} (one file per folder, so
 * regular and hardcore stars are apart; not at the folder's root, where 1.x takes every {@code *.json} for an account):
 * <pre>{"v":1,"accounts":{"&lt;account id&gt;":{"4151":{"name":"Abyssal whip","code":"1"}}}}</pre>
 * An account that is in the file, even without stars, was filled from its 1.x file already and never is again: a star
 * removed in 2.0 stays removed.
 * <p>
 * Several clients share the file: each edit reads it, changes one thing and replaces it under a file lock, so no client
 * writes back an older copy. The other clients see it at their next {@link #refresh}.
 * <p>
 * Threading: {@link #of} and {@link #version} read a published copy, any thread. Everything else reads or writes the
 * file: never on the EDT or the client thread.
 */
@Slf4j
public final class StarStore
{
	public static final String FILE = "stars.json";
	static final String LOCK = "stars.lock";
	static final int VERSION = 1;
	/** The quick-search code 1.x gives a newly starred item. */
	public static final String DEFAULT_CODE = "1";

	@Value
	public static class Star
	{
		/** The item's name when it was starred, so it can be shown without the item manager; may be null. */
		String name;
		/** Typed in the GE search, lists the items starred with it. */
		String code;
	}

	private final Filepath dir;
	private volatile Map<String, Map<Integer, Star>> stars = Collections.emptyMap();
	private volatile long version;
	/** Size and time of the file as last read. */
	private String seen;

	/** @param gameRoot the history folder (regular or hardcore) */
	public StarStore(Filepath gameRoot)
	{
		this.dir = gameRoot.joinSegment(ProfileStore.ACCOUNTS_DIR);
	}

	/** An account's stars by item id (immutable), or null when it was never filled (or the file isn't read yet). */
	public Map<Integer, Star> of(String accountId)
	{
		return accountId == null ? null : stars.get(accountId);
	}

	/** Changes whenever the stars did. */
	public long version()
	{
		return version;
	}

	/** Reads the file again when it changed (the start, another client's edit). */
	public synchronized void refresh() throws IOException
	{
		if (!stamp().equals(seen))
		{
			edit(all -> false);
		}
	}

	/**
	 * The stars an account had in 1.x, the first time only.
	 *
	 * @param displayName stars set before the account's id was known are kept under its name: they come instead
	 */
	public void fill(String accountId, String displayName, Map<Integer, Star> from1x) throws IOException
	{
		if (of(accountId) != null)
		{
			return;
		}
		edit(all ->
		{
			if (all.containsKey(accountId))
			{
				return false;
			}
			Map<Integer, Star> byName = displayName == null ? null : all.remove(displayName);
			all.put(accountId, new LinkedHashMap<>(byName == null ? from1x : byName));
			return true;
		});
	}

	/**
	 * Sets (or with null removes) an item's star on some accounts.
	 *
	 * @param from1x an account's 1.x stars, for one that wasn't filled yet
	 */
	public void set(Collection<String> accountIds, int itemId, Function<String, Star> star,
		Function<String, Map<Integer, Star>> from1x) throws IOException
	{
		edit(all ->
		{
			boolean changed = false;
			for (String id : accountIds)
			{
				changed |= !all.containsKey(id);
				Map<Integer, Star> items = all.computeIfAbsent(id, k -> new LinkedHashMap<>(from1x.apply(k)));
				Star s = star.apply(id);
				changed |= !java.util.Objects.equals(s == null ? items.remove(itemId) : items.put(itemId, s), s);
			}
			return changed;
		});
	}

	private interface Change
	{
		/** @return true when it changed something */
		boolean apply(Map<String, Map<Integer, Star>> all) throws IOException;
	}

	/** Reads the file, lets {@code change} edit it and writes it back when it returns true; one client at a time. */
	private synchronized void edit(Change change) throws IOException
	{
		dir.createDirectories();
		AccountLock lock = AccountLock.acquire(dir, LOCK);
		try (AccountLock.Held ignored = lock.exclusive())
		{
			Map<String, Map<Integer, Star>> all = read();
			if (change.apply(all))
			{
				AtomicFiles.writeString(dir, FILE, toJson(all));
			}
			all.replaceAll((id, items) -> Collections.unmodifiableMap(items));
			seen = stamp();
			if (!all.equals(stars))
			{
				stars = Collections.unmodifiableMap(all);
				version++;
			}
		}
		finally
		{
			lock.close();
		}
	}

	private String stamp() throws IOException
	{
		Filepath f = dir.joinSegment(FILE);
		return f.exists() ? f.size() + ":" + f.getLastModifiedTime().toMillis() : "none";
	}

	/** The file's content (empty without one). A file that doesn't parse is kept aside. */
	@SuppressWarnings("deprecation")
	private Map<String, Map<Integer, Star>> read() throws IOException
	{
		Filepath f = dir.joinSegment(FILE);
		Map<String, Map<Integer, Star>> all = new LinkedHashMap<>();
		if (!f.exists())
		{
			return all;
		}
		JsonObject root;
		try
		{
			root = new JsonParser().parse(new String(AtomicFiles.read(f), StandardCharsets.UTF_8)).getAsJsonObject();
			if (!JournalLedgerStore.newerFormat(root, VERSION))
			{
				for (Map.Entry<String, JsonElement> a : root.getAsJsonObject("accounts").entrySet())
				{
					Map<Integer, Star> items = new LinkedHashMap<>();
					for (Map.Entry<String, JsonElement> i : a.getValue().getAsJsonObject().entrySet())
					{
						JsonObject s = i.getValue().getAsJsonObject();
						items.put(Integer.parseInt(i.getKey()), new Star(s.has("name") ? s.get("name").getAsString() : null,
							s.has("code") ? s.get("code").getAsString() : DEFAULT_CODE));
					}
					all.put(a.getKey(), items);
				}
				return all;
			}
		}
		catch (RuntimeException e)
		{
			String aside = FILE + ".unreadable-" + System.currentTimeMillis();
			log.warn("{} is unreadable; kept as {}", FILE, aside, e);
			f.moveTo(dir.joinSegment(aside));
			return new LinkedHashMap<>();
		}
		throw new IOException(FILE + " was written by a newer version of the plugin");
	}

	private static String toJson(Map<String, Map<Integer, Star>> all)
	{
		JsonObject accounts = new JsonObject();
		all.forEach((id, items) ->
		{
			JsonObject o = new JsonObject();
			items.forEach((item, star) ->
			{
				JsonObject s = new JsonObject();
				if (star.getName() != null)
				{
					s.addProperty("name", star.getName());
				}
				s.addProperty("code", star.getCode());
				o.add(String.valueOf(item), s);
			});
			accounts.add(id, o);
		});
		JsonObject root = new JsonObject();
		root.addProperty("v", VERSION);
		root.add("accounts", accounts);
		return root.toString();
	}
}
