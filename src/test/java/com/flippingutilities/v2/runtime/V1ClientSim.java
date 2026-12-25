package com.flippingutilities.v2.runtime;

import com.flippingutilities.db.TradePersister;
import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.FlippingItem;
import com.flippingutilities.model.In1x;
import com.flippingutilities.model.OfferEvent;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import net.runelite.api.GrandExchangeOfferState;
import net.runelite.client.util.Filepath;

/**
 * A RuneLite client without 2.0 on the same profile, as far as its files go (docs/v2/multi-client.md, "Other plugin
 * versions"). It does what 1.x's {@code DataHandler} and {@code FlippingPlugin} do with the v1 files:
 * <ul>
 * <li>every account file is loaded at start;</li>
 * <li>offers go into the loaded copy of the account logged in here, which is marked changed; so is an account the
 * sidebar shows ({@code getItemsForCurrentView} calls {@code getAccountData});</li>
 * <li>changed accounts are saved at logout, by the periodic save and at exit, whole, from the loaded copy;</li>
 * <li>the directory watcher reloads a file another client wrote, replacing the loaded copy (what wasn't saved yet is
 * dropped), except the first event after this client's own last save ({@code thisClientLastStored}), which also
 * swallows another client's write landing before that event.</li>
 * </ul>
 * Two flavours:
 * <ul>
 * <li>{@link Flavour#RELEASED}: the Plugin Hub release (source {@code 7cf3c31}). Every GE snapshot gets a fresh random
 * uuid and replaces the earlier incomplete snapshot of its slot ({@code HistoryManager.deletePreviousOffersForTrade}
 * there), and a save drops the fields that release doesn't know (account id, sync outbox, the 2.0-era offer fields).</li>
 * <li>{@link Flavour#CLASSIC}: an earlier 2.0 beta with the Classic sidebar switch on (its 1.x code saved account
 * files; this tree's no longer does), which keeps an order's id across its snapshots
 * ({@link In1x#record}) and every field.</li>
 * </ul>
 */
final class V1ClientSim
{
	enum Flavour
	{
		RELEASED, CLASSIC
	}

	/** Offer fields the release doesn't know (OfferEvent's 2.0-era SerializedNames). */
	static final List<String> RELEASED_UNKNOWN_OFFER_FIELDS = Arrays.asList("pE", "cA", "tTFF", "n", "x", "del", "mA", "src", "r");
	/** Account fields the release doesn't know. */
	static final List<String> RELEASED_UNKNOWN_ACCOUNT_FIELDS = Arrays.asList("accountId", "sync");

	/** One GE order placed in this client. */
	static final class Order
	{
		final String account;
		final int slot;
		final int itemId;
		final boolean buy;
		final int total;
		final long priceEach;
		final Instant started;
		int filled;
		boolean complete;
		/** Every uuid its snapshots had (one for CLASSIC, one per snapshot for RELEASED). */
		final Set<String> uuids = new LinkedHashSet<>();
		/** Filled units of the last snapshot that reached the file (what 2.0 can know of). */
		int saved;

		Order(String account, int slot, int itemId, boolean buy, int total, long priceEach, Instant started)
		{
			this.account = account;
			this.slot = slot;
			this.itemId = itemId;
			this.buy = buy;
			this.total = total;
			this.priceEach = priceEach;
			this.started = started;
		}
	}

	final String name;
	final Flavour flavour;
	final Path root;
	final Gson gson;
	private final TradePersister persister;
	final Map<String, AccountData> loaded = new HashMap<>();
	final Set<String> unsaved = new LinkedHashSet<>();
	/** Content of each file as last seen by the watcher (a hash). */
	private final Map<String, Integer> seen = new HashMap<>();
	String lastStored;
	String loggedIn;
	final List<Order> orders = new ArrayList<>();
	/** Offers dropped from the loaded copy by a reload before they were saved (1.x's own behaviour). */
	int droppedByReload;
	/** Of those, dropped by a file 2.0 wrote (a new stamp); the others by another 1.x client's save. */
	int droppedBy2;
	/** What the watcher did that the test traces. */
	final List<String> events = new ArrayList<>();
	/** Saves of a file whose loaded copy was older than the file (another client wrote it after this one loaded it). */
	int staleSaves;
	private final Map<String, Integer> loadedFrom = new HashMap<>();
	/** Deterministic "random" uuids, shared by every simulated client of a test (runs replay by seed). */
	static final java.util.concurrent.atomic.AtomicLong UUIDS = new java.util.concurrent.atomic.AtomicLong();

	V1ClientSim(String name, Flavour flavour, Path root, Gson gson)
	{
		this.name = name;
		this.flavour = flavour;
		this.root = root;
		this.gson = gson;
		this.persister = new TradePersister(gson, Filepath.Unchecked.getRooted(root));
		for (String f : accountFiles())
		{
			load(f);
		}
	}

	@Override
	public String toString()
	{
		return name + " (" + flavour + ")";
	}

	private List<String> accountFiles()
	{
		List<String> out = new ArrayList<>();
		try (Stream<Path> s = Files.list(root))
		{
			s.forEach(p ->
			{
				String n = p.getFileName().toString();
				if (Files.isRegularFile(p) && n.endsWith(".json") && !n.equals("accountwide.json")
					&& !n.endsWith(".backup.json") && !n.endsWith(".special.json"))
				{
					out.add(n.substring(0, n.length() - ".json".length()));
				}
			});
		}
		catch (IOException e)
		{
			throw new RuntimeException(e);
		}
		out.sort(String::compareTo);
		return out;
	}

	private int contentHash(String account)
	{
		try
		{
			Path p = root.resolve(account + ".json");
			return Files.exists(p) ? Arrays.hashCode(Files.readAllBytes(p)) : 0;
		}
		catch (IOException e)
		{
			return -1;
		}
	}

	private void load(String account)
	{
		int h = contentHash(account);
		AccountData d = In1x.load(root, account, gson);
		// a file from before offers had ids: random ones at every load, and in the file at the next save
		d.getTrades().forEach(i -> i.getHistory().getCompressedOfferEvents().stream().filter(o -> o.getUuid() == null)
			.forEach(o -> o.setUuid(new UUID(0x1B00_0000_0000_0000L, UUIDS.incrementAndGet()).toString())));
		loaded.put(account, d);
		seen.put(account, h);
		loadedFrom.put(account, h);
	}

	// ------------------------------------------------------------------ what the player does

	void login(String account)
	{
		if (loggedIn != null)
		{
			logout();
		}
		loggedIn = account;
		if (!loaded.containsKey(account))
		{
			load(account);
		}
		unsaved.add(account); // session time is updated every second
	}

	/** What the GE holds at a login ({@link #changed}). Returns the slots it recorded something of. */
	List<Integer> shows(GameSim.Order[] slots, long now)
	{
		List<Integer> out = new ArrayList<>();
		for (int i = 0; i < slots.length; i++)
		{
			if (changed(i, slots[i], now, true))
			{
				out.add(i);
			}
		}
		return out;
	}

	/**
	 * An offer event as the release records it ({@code NewOfferEventPipelineHandler.screenOfferEvent}). The last offer of each
	 * slot is in the file. Without one, an offer only becomes that. One that is exactly that is dropped. Anything else is
	 * recorded, whoever placed it and also when it is over, with the start of the offer that was in the slot before. An empty slot
	 * tells it nothing at a login: that last offer stays.
	 *
	 * @param g     what the slot shows, null: nothing
	 * @param login the login's own event
	 * @return whether it recorded something
	 */
	boolean changed(int slot, GameSim.Order g, long now, boolean login)
	{
		AccountData d = loaded.get(loggedIn);
		unsaved.add(loggedIn);
		if (g == null)
		{
			if (!login)
			{
				d.getLastOffers().remove(slot);
			}
			return false;
		}
		OfferEvent last = d.getLastOffers().get(slot);
		OfferEvent e = event(slot, g.item, g.buy, g.filled, g.total, g.filled == 0 ? 0 : g.spent / g.filled, g.state, now);
		e.setBeforeLogin(login);
		if (last == null)
		{
			e.setTradeStartedAt(g.active() && g.filled == 0 ? Instant.ofEpochMilli(now) : null);
			d.getLastOffers().put(slot, e);
			return false;
		}
		if (last.getState() == e.getState() && last.getCurrentQuantityInTrade() == e.getCurrentQuantityInTrade()
			&& last.getTotalQuantityInTrade() == e.getTotalQuantityInTrade() && last.getItemId() == e.getItemId()
			&& last.getPreTaxPrice() == e.getPreTaxPrice() || g.active() && g.filled == g.total)
		{
			return false;
		}
		e.setTradeStartedAt(last.getTradeStartedAt());
		d.getLastOffers().put(slot, e);
		if (g.filled == 0)
		{
			return false;
		}
		record(e);
		return true;
	}

	/**
	 * The file has the slot's offer as an open one, recorded or only as the last it saw there: 2.0 knows that somebody saw it run. Not
	 * when 1.x last noted an equal one there with nothing filled, before this one was placed: it drops the second (seed 5844).
	 */
	boolean sawOpen(int slot, long placedAt)
	{
		OfferEvent last = loaded.get(loggedIn).getLastOffers().get(slot);
		return last != null && !last.isComplete() && last.getTime().toEpochMilli() >= placedAt;
	}

	private OfferEvent event(int slot, int itemId, boolean buy, int filled, int total, long price, GrandExchangeOfferState state, long now)
	{
		OfferEvent e = new OfferEvent();
		e.setUuid(new UUID(0x1A00_0000_0000_0000L, UUIDS.incrementAndGet()).toString());
		e.setBuy(buy);
		e.setItemId(itemId);
		e.setCurrentQuantityInTrade(filled);
		e.setTotalQuantityInTrade(total);
		e.setPrice(price);
		e.setSpent(price * filled);
		e.setTime(Instant.ofEpochMilli(now));
		e.setSlot(slot);
		e.setTickArrivedAt(1);
		e.setMadeBy(loggedIn);
		e.setState(state);
		return e;
	}

	/** Into the item's history. */
	private void record(OfferEvent e)
	{
		AccountData d = loaded.get(loggedIn);
		FlippingItem item = d.getTrades().stream().filter(i -> i.getItemId() == e.getItemId()).findFirst().orElse(null);
		if (item == null)
		{
			item = new FlippingItem(e.getItemId(), "item " + e.getItemId(), 100, loggedIn);
			item.setValidFlippingPanelItem(true);
			d.getTrades().add(0, item);
		}
		if (flavour == Flavour.CLASSIC)
		{
			// this tree's 1.x: the snapshot inherits the id of the one it replaces
			In1x.record(item.getHistory().getCompressedOfferEvents(), e);
			return;
		}
		// the release: the earlier incomplete snapshots of the slot go, the new one keeps its fresh uuid
		List<OfferEvent> h = item.getHistory().getCompressedOfferEvents();
		for (int i = h.size() - 1; i >= 0; i--)
		{
			OfferEvent prev = h.get(i);
			if (prev.getSlot() == e.getSlot() && prev.isBuy() == e.isBuy())
			{
				if (prev.isComplete())
				{
					break;
				}
				h.remove(i);
			}
		}
		h.add(e);
	}

	/** Ids of the finished offers in the history. */
	List<String> finished()
	{
		List<String> out = new ArrayList<>();
		for (FlippingItem i : loaded.get(loggedIn).getTrades())
		{
			i.getHistory().getCompressedOfferEvents().stream().filter(o -> o.isComplete() && o.getUuid() != null).forEach(o -> out.add(o.getUuid()));
		}
		return out;
	}

	/** The user deletes an offer from the history in 1.x. */
	void delete(String uuid)
	{
		for (FlippingItem i : loaded.get(loggedIn).getTrades())
		{
			i.getHistory().getCompressedOfferEvents().removeIf(o -> uuid.equals(o.getUuid()));
		}
		unsaved.add(loggedIn);
	}

	/** Logs in on an account 1.x finds no file of: it starts an empty history. */
	void startEmpty(String account)
	{
		loaded.put(account, new AccountData());
		login(account);
	}

	/** The sidebar shows another account: 1.x marks it changed and saves its loaded copy later. */
	void view(String account)
	{
		if (loaded.containsKey(account))
		{
			unsaved.add(account);
		}
	}

	/** Places an order in a free slot, first snapshot with {@code fill} units (0..total). */
	Order place(int itemId, boolean buy, int total, long priceEach, int fill, long now)
	{
		return place(itemId, buy, total, priceEach, fill, now, orders);
	}

	/**
	 * {@code open}: every order that may still hold a slot of the account (the GE is the account's, whichever client
	 * placed the order).
	 */
	Order place(int itemId, boolean buy, int total, long priceEach, int fill, long now, List<Order> open)
	{
		boolean[] used = new boolean[8];
		for (Order o : open)
		{
			if (!o.complete && o.account.equals(loggedIn))
			{
				used[o.slot] = true;
			}
		}
		int slot = 0;
		while (slot < 8 && used[slot])
		{
			slot++;
		}
		if (slot == 8)
		{
			return null;
		}
		Order o = new Order(loggedIn, slot, itemId, buy, total, priceEach, Instant.ofEpochMilli(now));
		orders.add(o);
		snapshot(o, fill, now);
		return o;
	}

	/**
	 * An order that was in its slot when this client logged in (placed in 2.0, or on mobile). 1.x records nothing of it until
	 * it changes, and doesn't know when it was placed: {@code tradeStartedAt} is set by the event of an order starting only
	 * (the release's {@code NewOfferEventPipelineHandler.screenOfferEvent}).
	 */
	Order found(int slot, int itemId, boolean buy, int total, long priceEach, int filled)
	{
		Order o = new Order(loggedIn, slot, itemId, buy, total, priceEach, null);
		o.filled = filled;
		orders.add(o);
		return o;
	}

	/** The next snapshot of an order: {@code add} more units; complete once full (or when {@code close}). */
	void snapshot(Order o, int add, long now)
	{
		snapshot(o, add, false, now);
	}

	void snapshot(Order o, int add, boolean close, long now)
	{
		if (o.complete || !o.account.equals(loggedIn))
		{
			throw new IllegalStateException("order not open here");
		}
		o.filled = Math.min(o.total, o.filled + add);
		o.complete = close || o.filled == o.total;
		OfferEvent e = event(o.slot, o.itemId, o.buy, o.filled, o.total, o.priceEach, o.complete
			? (o.filled == o.total ? (o.buy ? GrandExchangeOfferState.BOUGHT : GrandExchangeOfferState.SOLD)
			: (o.buy ? GrandExchangeOfferState.CANCELLED_BUY : GrandExchangeOfferState.CANCELLED_SELL))
			: (o.buy ? GrandExchangeOfferState.BUYING : GrandExchangeOfferState.SELLING), now);
		e.setTradeStartedAt(o.started);
		AccountData d = loaded.get(loggedIn);
		record(e);
		o.uuids.add(e.getUuid());
		d.getLastOffers().put(o.slot, e);
		unsaved.add(loggedIn);
	}

	/**
	 * 1.x's {@code DataHandler.renameAccount} (the account changed its display name while logged in here): the loaded
	 * copy moves to the new name, is saved there, and the old file is deleted.
	 */
	void rename(String oldName, String newName)
	{
		if (!loaded.containsKey(oldName))
		{
			load(oldName);
		}
		AccountData d = loaded.remove(oldName);
		if (d == null || loaded.containsKey(newName))
		{
			return;
		}
		d.getTrades().forEach(item ->
		{
			item.setFlippedBy(newName);
		});
		loaded.put(newName, d);
		unsaved.remove(oldName);
		unsaved.add(newName);
		if (oldName.equals(loggedIn))
		{
			loggedIn = newName;
		}
		for (int i = 0; i < orders.size(); i++)
		{
			Order o = orders.get(i);
			if (o.account.equals(oldName))
			{
				Order moved = new Order(newName, o.slot, o.itemId, o.buy, o.total, o.priceEach, o.started);
				moved.filled = o.filled;
				moved.complete = o.complete;
				moved.saved = o.saved;
				moved.uuids.addAll(o.uuids);
				orders.set(i, moved);
			}
		}
		save();
		try
		{
			Files.deleteIfExists(root.resolve(oldName + ".json"));
		}
		catch (IOException e)
		{
			throw new RuntimeException(e);
		}
	}

	void logout()
	{
		if (loggedIn == null)
		{
			return;
		}
		save();
		loggedIn = null;
	}

	// ------------------------------------------------------------------ files

	/** {@code DataHandler.storeData}: every account marked changed, from its loaded copy. */
	void save()
	{
		for (String account : new ArrayList<>(unsaved))
		{
			unsaved.remove(account);
			AccountData d = loaded.get(account);
			if (d == null)
			{
				continue;
			}
			if (contentHash(account) != loadedFrom.getOrDefault(account, 0))
			{
				staleSaves++;
			}
			lastStored = account;
			d.setLastStoredAt(Instant.now());
			try
			{
				if (flavour == Flavour.CLASSIC)
				{
					persister.writeToFile(account, d);
				}
				else
				{
					writeAsReleased(account, d);
				}
			}
			catch (IOException e)
			{
				throw new RuntimeException(e);
			}
			try
			{
				WRITTEN.put(root.resolve(account + ".json"), MultiClientFixture.v1Stamp(root.resolve(account + ".json")));
			}
			catch (IOException e)
			{
				throw new RuntimeException(e);
			}
			loadedFrom.put(account, contentHash(account));
			for (Order o : orders)
			{
				if (o.account.equals(account) && inLoadedCopy(o))
				{
					o.saved = o.filled;
				}
			}
		}
	}

	private boolean inLoadedCopy(Order o)
	{
		AccountData d = loaded.get(o.account);
		for (FlippingItem i : d.getTrades())
		{
			for (OfferEvent e : i.getHistory().getCompressedOfferEvents())
			{
				if (o.uuids.contains(e.getUuid()) && e.getCurrentQuantityInTrade() == o.filled)
				{
					return true;
				}
			}
		}
		return false;
	}

	/** What the release's Gson writes: the fields it doesn't know are gone. */
	@SuppressWarnings("deprecation")
	private void writeAsReleased(String account, AccountData d) throws IOException
	{
		JsonObject o = new JsonParser().parse(gson.toJson(d)).getAsJsonObject();
		RELEASED_UNKNOWN_ACCOUNT_FIELDS.forEach(o::remove);
		if (o.has("trades"))
		{
			for (JsonElement item : o.getAsJsonArray("trades"))
			{
				JsonObject h = item.getAsJsonObject().getAsJsonObject("h");
				if (h != null && h.has("sO"))
				{
					stripOffers(h.getAsJsonArray("sO"));
				}
			}
		}
		if (o.has("lastOffers"))
		{
			for (Map.Entry<String, JsonElement> e : o.getAsJsonObject("lastOffers").entrySet())
			{
				RELEASED_UNKNOWN_OFFER_FIELDS.forEach(e.getValue().getAsJsonObject()::remove);
			}
		}
		Path tmp = root.resolve(account + ".json.tmp");
		Files.write(tmp, o.toString().getBytes(StandardCharsets.UTF_8));
		Files.move(tmp, root.resolve(account + ".json"), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
	}

	/** What a simulated 1.x client last saved to each file (mtime and content): the multi-client tests' v1 write check. */
	static final Map<Path, String> WRITTEN = new java.util.concurrent.ConcurrentHashMap<>();

	private static void stripOffers(JsonArray offers)
	{
		for (JsonElement e : offers)
		{
			RELEASED_UNKNOWN_OFFER_FIELDS.forEach(e.getAsJsonObject()::remove);
		}
	}

	/**
	 * The directory watcher: a file whose content moved since this client last saw it is reloaded, replacing the
	 * loaded copy, unless it's the first event after this client's own last save.
	 */
	void watch()
	{
		for (String account : accountFiles())
		{
			int h = contentHash(account);
			Integer before = seen.get(account);
			if (before != null && before == h)
			{
				continue;
			}
			if (account.equals(lastStored))
			{
				lastStored = null;
				seen.put(account, h);
				continue;
			}
			int lost = 0;
			for (Order o : orders)
			{
				if (o.account.equals(account) && o.filled > o.saved && loaded.containsKey(account) && inLoadedCopy(o))
				{
					lost++;
				}
			}
			droppedByReload += lost;
			Instant had = loaded.containsKey(account) ? loaded.get(account).getLastModifiedAt() : null;
			load(account);
			Instant has = loaded.get(account).getLastModifiedAt();
			if (lost > 0 && !java.util.Objects.equals(had, has))
			{
				droppedBy2 += lost; // the file carries a new stamp: 2.0 wrote it
			}
			if (lost > 0)
			{
				events.add(name + " reload of " + account + " dropped " + lost + (java.util.Objects.equals(had, has) ? " (1.x save)" : " (2.0 write)")
					+ (account.equals(loggedIn) ? " while playing it" : ""));
			}
		}
	}

	/** Exit: {@code onClientShutdown} saves what changed. */
	void close()
	{
		save();
	}
}
