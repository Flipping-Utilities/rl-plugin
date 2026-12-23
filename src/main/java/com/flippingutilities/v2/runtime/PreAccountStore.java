package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.storage.AtomicFiles;
import com.flippingutilities.v2.storage.Dirs;
import com.flippingutilities.v2.storage.StoreOptions;
import com.flippingutilities.v2.storage.fills.OfferSeen;
import com.flippingutilities.v2.storage.fills.SlotSnapshot;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * Offers (and login slots) of accounts this client hasn't opened: the account is converting or being rebuilt, the
 * writer upgrades it while this client follows, a newer build wrote it (read-only here), or another client moves its
 * folder. They are kept in memory and in {@code accounts/.pending/<hash>/<client id>.json} (the {@code pending-*.json}
 * format plus the login slots), and recorded exactly once when a player of the account takes its lease: this client
 * hands its own to its player ({@link #take}), the player folds other clients' files ({@link #claimOthers}: claimed by a
 * rename, read, recorded, deleted). A crash between recording and deleting re-reads the file, and the fill coalescer's
 * identity rules (trade id, fills that never go down, a finished order seen again) record nothing twice.
 * <p>
 * The folder starts with a dot: {@code ProfileStore.accounts} never lists it as an account. Ledger thread only.
 */
@Slf4j
final class PreAccountStore
{
	static final String DIR = com.flippingutilities.v2.storage.Replaced.WAITING;

	/** What one client saw for one account. */
	static final class Waiting
	{
		/** In the order seen. */
		final List<OfferSeen> snapshots = new ArrayList<>();
		/** The GE slots read after the login (null: none), and when. */
		List<SlotSnapshot> slots;
		long slotsAt;
		/** How many of {@link #snapshots} came before the slots were read: they are reconciled at that point. */
		int slotsIndex;
		/** How many of {@link #snapshots} the file on disk holds (-1: never written). */
		int saved = -1;

		boolean isEmpty()
		{
			return snapshots.isEmpty() && slots == null;
		}
	}

	/** Another client's file, claimed (renamed) for folding. */
	static final class Claimed
	{
		final Filepath file;
		final Waiting waiting;

		Claimed(Filepath file, Waiting waiting)
		{
			this.file = file;
			this.waiting = waiting;
		}
	}

	private final Filepath root;
	private final String clientId;
	private final StoreOptions options;
	/** Concurrent for {@link #has}, which any thread asks. */
	private final Map<String, Waiting> mine = new java.util.concurrent.ConcurrentHashMap<>();
	private int claims;

	PreAccountStore(Filepath accountsDir, String clientId, StoreOptions options)
	{
		this.root = accountsDir.joinSegment(DIR);
		this.clientId = clientId;
		this.options = options;
	}

	private String ownName()
	{
		return clientId + ".json";
	}

	private static boolean validHash(String hash)
	{
		return hash != null && hash.matches("[A-Za-z0-9_-]{1,64}");
	}

	/** One offer snapshot for an account not open here: kept, and saved at once. */
	void add(String hash, OfferSeen offer)
	{
		if (!validHash(hash))
		{
			return;
		}
		Waiting w = mine.computeIfAbsent(hash, k -> new Waiting());
		trimClaimed(hash, w);
		w.snapshots.add(offer);
		save(hash);
	}

	/** The GE slots read after a login of an account not open here. */
	void slots(String hash, List<SlotSnapshot> slots, long at)
	{
		if (!validHash(hash))
		{
			return;
		}
		Waiting w = mine.computeIfAbsent(hash, k -> new Waiting());
		trimClaimed(hash, w);
		w.slots = new ArrayList<>(slots);
		w.slotsAt = at;
		w.slotsIndex = w.snapshots.size();
		save(hash);
	}

	/** Accounts this client has offers waiting for. */
	Set<String> hashes()
	{
		return new LinkedHashSet<>(mine.keySet());
	}

	/** Any thread. */
	boolean has(String hash)
	{
		return mine.containsKey(hash);
	}

	/** Offers of this client waiting for an account (0 when none). */
	int count(String hash)
	{
		Waiting w = mine.get(hash);
		return w == null ? 0 : w.snapshots.size();
	}

	/**
	 * This client's waiting offers of an account, handed to its player (which saves them in the account's own pending
	 * file before {@link #forget} deletes this one). Null when none.
	 */
	Waiting take(String hash)
	{
		Waiting w = mine.get(hash);
		if (w != null)
		{
			trimClaimed(hash, w);
		}
		return w;
	}

	/**
	 * This client wrote its file and it is gone: another client claimed it ({@link #claimOthers}) and records what it
	 * held. Those snapshots go from here, or the next save would hand them over again (an earlier snapshot of a trade
	 * removed in 2.0 since came back as a new trade). The login slots stay: only this client's player uses them.
	 */
	private void trimClaimed(String hash, Waiting w)
	{
		if (w.saved <= 0 || root.joinSegment(hash).joinSegment(ownName()).exists())
		{
			return;
		}
		int n = Math.min(w.saved, w.snapshots.size());
		w.snapshots.subList(0, n).clear();
		w.slotsIndex = Math.max(0, w.slotsIndex - n);
		w.saved = 0;
		log.debug("account {}: another client took {} offers this client kept for it", hash, n);
	}

	/** The offers {@link #take} returned are safe elsewhere: dropped here, file deleted. */
	void forget(String hash)
	{
		mine.remove(hash);
		try
		{
			root.joinSegment(hash).joinSegment(ownName()).deleteIfExists();
			deleteIfEmpty(hash);
		}
		catch (IOException e)
		{
			log.debug("couldn't remove the waiting offers of {} (folded again later: nothing is recorded twice)", hash, e);
		}
	}

	private void save(String hash)
	{
		Waiting w = mine.get(hash);
		try
		{
			Filepath dir = root.joinSegment(hash);
			dir.createDirectories();
			AtomicFiles.write(dir, ownName(), encode(w).toString().getBytes(StandardCharsets.UTF_8), false);
			w.saved = w.snapshots.size();
		}
		catch (IOException e)
		{
			// kept in memory: recorded when the account opens in this session; only a crash before then loses it
			log.warn("account {}: couldn't save the offers waiting for it to open", hash, e);
		}
	}

	/**
	 * Every other client's waiting file of the account (and what a crashed fold left), oldest first, each claimed by a
	 * rename before it is read: its owner may write a new one meanwhile, which is a new file folded later.
	 */
	@SuppressWarnings("deprecation")
	List<Claimed> claimOthers(String hash) throws IOException
	{
		return claimOthers(hash, Long.MAX_VALUE);
	}

	/** @param until only files written by then */
	@SuppressWarnings("deprecation")
	List<Claimed> claimOthers(String hash, long until) throws IOException
	{
		Filepath dir = root.joinSegment(hash);
		if (!validHash(hash) || !dir.exists())
		{
			return Collections.emptyList();
		}
		List<Filepath> files = new ArrayList<>();
		try (Stream<Filepath> s = Dirs.listing(dir))
		{
			Iterator<Filepath> it = s.iterator();
			while (it.hasNext())
			{
				Filepath f = it.next();
				String n = f.getFileName();
				if (claimable(n) && writtenBy(f, until))
				{
					files.add(f);
				}
			}
		}
		files.sort((x, y) ->
		{
			try
			{
				return Long.compare(x.getLastModifiedTime().toMillis(), y.getLastModifiedTime().toMillis());
			}
			catch (IOException e)
			{
				return 0;
			}
		});
		List<Claimed> out = new ArrayList<>();
		for (Filepath file : files)
		{
			String name = file.getFileName();
			Filepath f = dir.joinSegment(name.substring(0, name.length() - ".json".length()) + ".folding-" + clientId + "-"
				+ options.now() + "-" + (claims++) + ".json");
			try
			{
				file.moveTo(f, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
			}
			catch (IOException e)
			{
				log.debug("account {}: {} went meanwhile", hash, name, e);
				continue;
			}
			try
			{
				out.add(new Claimed(f, decode(new JsonParser().parse(new String(AtomicFiles.read(f), StandardCharsets.UTF_8))
					.getAsJsonObject())));
			}
			catch (IOException | RuntimeException e)
			{
				log.warn("account {}: waiting offers {} are unreadable; kept aside", hash, name, e);
				try
				{
					f.moveTo(dir.joinSegment(f.getFileName() + ".unreadable-" + options.now()));
				}
				catch (IOException x)
				{
					log.debug("couldn't set {} aside", f.getFileName(), x);
				}
			}
		}
		return out;
	}

	/** A claimed file was recorded: deleted. */
	void done(String hash, Claimed c)
	{
		try
		{
			c.file.deleteIfExists();
			deleteIfEmpty(hash);
		}
		catch (IOException e)
		{
			log.debug("couldn't remove {} (folded again later: nothing is recorded twice)", c.file.getFileName(), e);
		}
	}

	private void deleteIfEmpty(String hash) throws IOException
	{
		Filepath dir = root.joinSegment(hash);
		if (!dir.exists())
		{
			return;
		}
		try (Stream<Filepath> s = Dirs.listing(dir))
		{
			if (s.anyMatch(f -> !f.equals(dir)))
			{
				return;
			}
		}
		try
		{
			dir.deleteIfExists();
		}
		catch (IOException e)
		{
			// another client wrote one meanwhile
		}
	}

	/** The accounts any client keeps offers waiting for (the folder names under {@code .pending}). */
	@SuppressWarnings("deprecation")
	Set<String> waitingAccounts()
	{
		Set<String> out = new LinkedHashSet<>();
		if (!root.exists())
		{
			return out;
		}
		try (Stream<Filepath> s = Dirs.listing(root))
		{
			Iterator<Filepath> it = s.iterator();
			while (it.hasNext())
			{
				Filepath f = it.next();
				if (!f.equals(root) && f.isDirectory() && validHash(f.getFileName()))
				{
					out.add(f.getFileName());
				}
			}
		}
		catch (IOException e)
		{
			log.debug("couldn't list the waiting offers", e);
		}
		return out;
	}

	/** Whether another client's waiting file (or what a crashed fold left) is there to claim for the account. */
	@SuppressWarnings("deprecation")
	boolean othersWaiting(String hash)
	{
		return othersWaiting(hash, Long.MAX_VALUE);
	}

	/** Any written by {@code until}. */
	@SuppressWarnings("deprecation")
	boolean othersWaiting(String hash, long until)
	{
		Filepath dir = root.joinSegment(hash);
		if (!validHash(hash) || !dir.exists())
		{
			return false;
		}
		try (Stream<Filepath> s = Dirs.listing(dir))
		{
			return s.anyMatch(f -> claimable(f.getFileName()) && writtenBy(f, until));
		}
		catch (IOException e)
		{
			return false;
		}
	}

	/** Its last write is from then or before; one that went meanwhile isn't. */
	static boolean writtenBy(Filepath f, long until)
	{
		try
		{
			return until == Long.MAX_VALUE || f.getLastModifiedTime().toMillis() <= until;
		}
		catch (IOException e)
		{
			return false;
		}
	}

	private boolean claimable(String n)
	{
		return n.endsWith(".json") && !n.equals(ownName()) && !n.contains(".tmp") && !n.contains(".unreadable-");
	}

	/** Whether any client left offers waiting for the account (a stat or two: checked when an account opens). */
	boolean anyFor(String hash)
	{
		if (mine.containsKey(hash))
		{
			return true;
		}
		return validHash(hash) && root.joinSegment(hash).exists();
	}

	static JsonObject encode(Waiting w)
	{
		JsonObject root = new JsonObject();
		root.addProperty("v", 1);
		root.add("snapshots", OfferSeen.toJson(w.snapshots));
		if (w.slots != null)
		{
			JsonArray slots = new JsonArray();
			for (SlotSnapshot s : w.slots)
			{
				JsonArray x = new JsonArray();
				x.add(s.getSlot());
				x.add(s.getItemId());
				x.add(s.isBuy());
				x.add(s.getTotalQty());
				x.add(s.getFilledQty());
				x.add(s.getSpent());
				x.add(s.isFinished());
				x.add(s.isCancelled());
				x.add(s.getListedPrice());
				slots.add(x);
			}
			root.add("slots", slots);
			root.addProperty("slotsAt", w.slotsAt);
			root.addProperty("slotsIndex", w.slotsIndex);
		}
		return root;
	}

	static Waiting decode(JsonObject root)
	{
		Waiting w = new Waiting();
		if (root.has("snapshots"))
		{
			w.snapshots.addAll(OfferSeen.fromJson(root.getAsJsonArray("snapshots")));
		}
		if (root.has("slots") && root.get("slots").isJsonArray())
		{
			List<SlotSnapshot> slots = new ArrayList<>();
			for (JsonElement e : root.getAsJsonArray("slots"))
			{
				JsonArray x = e.getAsJsonArray();
				slots.add(new SlotSnapshot(x.get(0).getAsInt(), x.get(1).getAsInt(), x.get(2).getAsBoolean(), x.get(3).getAsLong(),
					x.get(4).getAsLong(), x.get(5).getAsLong(), x.get(6).getAsBoolean(), x.get(7).getAsBoolean(), x.size() > 8 ? x.get(8).getAsLong() : 0));
			}
			w.slots = slots;
			w.slotsAt = root.has("slotsAt") ? root.get("slotsAt").getAsLong() : 0;
			w.slotsIndex = root.has("slotsIndex") ? Math.min(root.get("slotsIndex").getAsInt(), w.snapshots.size())
				: w.snapshots.size();
		}
		return w;
	}
}
