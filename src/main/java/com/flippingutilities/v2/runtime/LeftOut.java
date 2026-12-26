package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.storage.AtomicFiles;
import com.flippingutilities.v2.storage.ProfileStore;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * The accounts the player keeps on this computer: nothing of them is sent to osrs.cloud, or taken from there. Beside the
 * journals, not in the RuneLite settings: those can follow the player to another computer, where the choice isn't meant.
 * Every client of the profile reads it; what one changes, the others see at their next {@link #refresh}. It also has the 1.x files that
 * were switched off under their name and wait for a login ({@code Alt.json}): the account that logs in under it is off then.
 */
@Slf4j
public final class LeftOut
{
	static final String FILE = "not-synced.json";
	private static final String ACCOUNTS = "accounts";

	private final ProfileStore profile;
	/** As the file has them, with the changes not written yet; null while an existing file was never read. */
	private volatile Set<String> accounts;
	private Set<String> saved = Collections.emptySet();
	/** Changes made here that aren't in the file yet: account to left out or not. */
	private final Map<String, Boolean> pending = new TreeMap<>();
	/** Size and time of the file as last read; null: not there. */
	private String seen = "never";
	/** One save at a time, from the read to the write: the ledger thread's, and the one before it. */
	private final Object writing = new Object();
	/** Test hook: between the read and the write of a save. */
	volatile Runnable beforeWriteForTest = () -> { };

	LeftOut(ProfileStore profile)
	{
		this.profile = profile;
		try
		{
			readAgain();
		}
		catch (IllegalStateException e)
		{
			log.warn("nothing is sent to osrs.cloud until {} can be read", FILE);
		}
	}

	/** Any thread, never waits. True also while the file can't be read: an account that was left out must not go up for that. */
	public boolean contains(String hash)
	{
		Set<String> now = accounts;
		return hash != null && (now == null || now.contains(hash));
	}

	/** The 1.x files in it. */
	Set<String> files()
	{
		Set<String> now = accounts;
		return now == null ? Collections.emptySet() : now.stream().filter(LeftOut::isFile).collect(Collectors.toCollection(TreeSet::new));
	}

	private static boolean isFile(String key)
	{
		return key.endsWith(".json"); // (no hash does)
	}

	/**
	 * Reads the file again when it changed, and returns the account hashes in it. One that can't be read changes nothing; when it
	 * never could, this throws.
	 */
	public Set<String> refresh()
	{
		return readAgain().stream().filter(a -> !isFile(a)).collect(Collectors.toCollection(TreeSet::new));
	}

	private synchronized Set<String> readAgain()
	{
		Filepath f = profile.accountsDir().joinSegment(FILE);
		try
		{
			String now = f.exists() ? f.size() + "|" + f.getLastModifiedTime().toMillis() : null;
			if (!java.util.Objects.equals(now, seen))
			{
				saved = now == null ? Collections.emptySet() : read(f);
				seen = now;
				withPending();
			}
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("{} is unreadable; the accounts kept on this computer stay as they were", FILE, e);
		}
		if (accounts == null)
		{
			throw new IllegalStateException(FILE + " is unreadable");
		}
		return accounts;
	}

	private void withPending()
	{
		Set<String> next = new TreeSet<>(saved);
		pending.forEach((hash, out) ->
		{
			if (out)
			{
				next.add(hash);
			}
			else
			{
				next.remove(hash);
			}
		});
		accounts = Collections.unmodifiableSet(next);
	}

	@SuppressWarnings("deprecation")
	private static Set<String> read(Filepath f) throws IOException
	{
		JsonObject o = new JsonParser().parse(new String(AtomicFiles.read(f), StandardCharsets.UTF_8)).getAsJsonObject();
		Set<String> out = new TreeSet<>();
		for (JsonElement e : o.getAsJsonArray(ACCOUNTS))
		{
			out.add(e.getAsString());
		}
		return Collections.unmodifiableSet(out);
	}

	/** Takes effect in this client at once. {@link #save} makes it last. Never waits. */
	synchronized void set(String hash, boolean leaveOut)
	{
		if (accounts != null)
		{
			pending.put(hash, leaveOut);
			withPending();
		}
	}

	/** {@link #save} before the ledger thread has the time for it: RuneLite can be killed until then. If this fails, that one tries again. */
	void saveSoon()
	{
		try
		{
			save(false);
		}
		catch (IOException | RuntimeException e)
		{
			log.debug("{} couldn't be written yet", FILE, e);
		}
	}

	/** Throws when it couldn't: the changes since the last time are undone then. Ledger thread. */
	void save() throws IOException
	{
		save(true);
	}

	private void save(boolean undo) throws IOException
	{
		synchronized (writing)
		{
			write(undo);
		}
	}

	private void write(boolean undo) throws IOException
	{
		Set<String> next;
		Map<String, Boolean> changes;
		synchronized (this)
		{
			if (pending.isEmpty())
			{
				return;
			}
			changes = new TreeMap<>(pending);
			next = readAgain(); // (another client can have changed it)
		}
		boolean ok = false;
		try
		{
			beforeWriteForTest.run();
			JsonArray a = new JsonArray();
			next.forEach(h -> a.add(new JsonPrimitive(h)));
			JsonObject o = new JsonObject();
			o.add(ACCOUNTS, a);
			AtomicFiles.writeString(profile.accountsDir(), FILE, o.toString());
			log.info("kept on this computer, not synced with osrs.cloud: {}", next);
			ok = true;
		}
		finally
		{
			synchronized (this)
			{
				saved = ok ? next : saved;
				if (ok || undo)
				{
					// (one pressed again since stays, for a save of its own)
					changes.forEach((account, out) -> pending.remove(account, out));
					withPending();
				}
			}
		}
	}
}
