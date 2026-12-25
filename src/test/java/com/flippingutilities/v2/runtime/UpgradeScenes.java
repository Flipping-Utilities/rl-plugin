package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.live.LiveSnapshotProvider;
import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.ui.model.FirstRunState;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.Random;
import java.util.UUID;

/**
 * A folder with 1.x files and the real runtime that starts on it, for the renders and tests of the first start of 2.0: what the
 * sidebar says about an upgrade comes from the upgrade itself. The files are made here, in a temporary folder.
 */
public final class UpgradeScenes extends MultiClientFixture implements LedgerSidebarSource.Host
{
	/** Item, GE limit, price: what a flipper trades. */
	private static final int[][] ITEMS = {{4151, 70, 1_700_000}, {11802, 8, 14_600_000}, {561, 18_000, 114}, {12934, 30_000, 150},
		{6685, 2_000, 11_000}, {13652, 8, 63_000_000}, {11832, 8, 18_900_000}, {2434, 2_000, 8_500}, {565, 25_000, 260}, {22324, 8, 26_500_000}};
	private static final String[] NAMES = {"Abyssal whip", "Armadyl godsword", "Nature rune", "Zulrah's scales", "Saradomin brew(4)",
		"Dragon claws", "Bandos chestplate", "Prayer potion(4)", "Blood rune", "Ghrazi rapier"};
	private static final long DAY = 86_400_000L;

	public final long at;
	private final ZoneId zone;
	private Client client;
	private Client shown;
	private AccountDirectory directory;
	private LedgerSidebarSource source;
	/** The What's new card was dismissed. */
	public boolean seen;
	/** What goes to osrs.cloud. */
	public FirstRunState.Sends sends;

	public UpgradeScenes(long at, ZoneId zone) throws IOException
	{
		this.at = at;
		this.zone = zone;
		setUpClients();
		now.set(at);
	}

	/**
	 * A 1.x file as the released plugin writes it: no account id.
	 *
	 * @param offers how many, a buy and its sale in turn
	 * @param years how far back the first one is
	 * @param unseen out of 10 items, how many have sales whose buys 1.x never saw: it counts those as free, 2.0 asks about them
	 */
	public UpgradeScenes file(String name, int offers, int years, int unseen) throws IOException
	{
		Random r = new Random(name.hashCode());
		JsonObject file = new JsonObject();
		file.add("lastOffers", new JsonObject());
		JsonArray trades = new JsonArray();
		int pairs = offers / 2 / ITEMS.length;
		long span = years * 365 * DAY - 10 * DAY;
		for (int i = 0; i < ITEMS.length; i++)
		{
			JsonArray history = new JsonArray();
			for (int p = 0; p < pairs; p++)
			{
				long t = at - 3 * DAY - span + span / Math.max(1, pairs) * p + i * 3_600_000L;
				int qty = Math.max(1, ITEMS[i][1] / (1 + r.nextInt(4)));
				long buy = ITEMS[i][2] - r.nextInt(ITEMS[i][2] / 50 + 1);
				long sell = ITEMS[i][2] + r.nextInt(ITEMS[i][2] / 16 + 2);
				if (i >= unseen || p % 9 != 4 && (unseen < ITEMS.length || p % 9 < 6))
				{
					history.add(offer(r, i, true, qty, buy, t));
				}
				history.add(offer(r, i, false, qty, sell, t + 9 * 3_600_000L));
			}
			JsonObject h = new JsonObject();
			h.add("sO", history);
			JsonObject item = new JsonObject();
			item.addProperty("id", ITEMS[i][0]);
			item.addProperty("name", NAMES[i]);
			item.addProperty("tGL", ITEMS[i][1]);
			item.addProperty("fB", name);
			item.addProperty("vFPI", true);
			item.addProperty("favorite", i == 1);
			item.addProperty("favoriteCode", "1");
			item.add("h", h);
			trades.add(item);
		}
		file.add("trades", trades);
		file.add("recipeFlipGroups", new JsonArray());
		file.addProperty("accumulatedSessionTimeMillis", 3_600_000);
		file.addProperty("sessionStartTime", at - 4 * DAY);
		// (no two files are saved in one millisecond: by this 2.0 knows one again)
		file.addProperty("lastModifiedAt", at - 3 * DAY + Math.floorMod(name.hashCode(), 60_000));
		return raw(name, file.toString());
	}

	/** A file with exactly this in it. */
	public UpgradeScenes raw(String name, String content) throws IOException
	{
		Path f = root.resolve(name + ".json");
		Files.write(f, content.getBytes(StandardCharsets.UTF_8));
		v1MayChange(f);
		return this;
	}

	private static JsonObject offer(Random r, int item, boolean buy, int qty, long price, long t)
	{
		JsonObject o = new JsonObject();
		o.addProperty("uuid", new UUID(r.nextLong(), r.nextLong()).toString());
		o.addProperty("b", buy);
		o.addProperty("id", ITEMS[item][0]);
		o.addProperty("cQIT", qty);
		o.addProperty("p", price);
		o.addProperty("t", t);
		o.addProperty("s", r.nextInt(8));
		o.addProperty("st", buy ? "BOUGHT" : "SOLD");
		o.addProperty("tAA", 100);
		o.addProperty("tSFO", 50);
		o.addProperty("tQIT", qty);
		o.addProperty("tradeStartedAt", t - 60_000);
		o.addProperty("beforeLogin", false);
		return o;
	}

	// ---- the runtime -------------------------------------------------------------------------------------------

	public UpgradeScenes start()
	{
		client = client();
		return show(client);
	}

	/** @param opening looks at the sidebar while the runtime hasn't opened the histories yet */
	public UpgradeScenes start(Runnable opening)
	{
		client = clientWith(rt ->
		{
			show(clients.get(clients.size() - 1));
			opening.run();
		});
		return show(client);
	}

	/** A second client on the folder (it doesn't write the history), which the sidebar shows from now on. */
	public UpgradeScenes second()
	{
		return show(client());
	}

	/** The first client goes away. */
	public void closeFirst()
	{
		close(client);
	}

	private UpgradeScenes show(Client c)
	{
		shown = c;
		directory = new AccountDirectory(() -> c.rt);
		source = new LedgerSidebarSource(() -> c.rt, this, (LiveSnapshotProvider) null, directory, this::name);
		return this;
	}

	/** A sidebar over the upgrade of an account (there is no such file: nothing else changes its status), which moves on at every look. */
	public LedgerSidebarSource sourceWhileItMoves(String hash, String name)
	{
		java.util.concurrent.atomic.AtomicInteger looks = new java.util.concurrent.atomic.AtomicInteger();
		return new LedgerSidebarSource(() ->
		{
			shown.rt.publish(name + ".json", MigrationStatus.queued(hash, name, name + ".json").running(0.5, looks.incrementAndGet(), 1_000));
			return shown.rt;
		}, this, (LiveSnapshotProvider) null, directory, this::name);
	}

	public V2Runtime runtime()
	{
		return client.rt;
	}

	/** The client the sidebar shows. */
	public V2Runtime shown()
	{
		return shown.rt;
	}

	/** Every client looks at what the others wrote. */
	public void sync()
	{
		settle();
	}

	/** How many trades an account's journal has. */
	public int trades(String hash)
	{
		return filled(client.rt, hash).size();
	}

	public void await(java.util.function.BooleanSupplier p) throws InterruptedException
	{
		await("the scene", p);
	}

	/** The Backup and data page's. */
	public LedgerDataSource data()
	{
		return new LedgerDataSource(() -> shown.rt, directory, this::name);
	}

	/** The player gave the file of an old name to the account. */
	public void claim(String oldName, String hash, String name)
	{
		client.rt.claim(oldName + ".json", hash, name).join();
		client.rt.read(() -> null).join();
	}

	public LedgerSidebarSource source()
	{
		return source;
	}

	public String name(int id)
	{
		for (int i = 0; i < ITEMS.length; i++)
		{
			if (ITEMS[i][0] == id)
			{
				return NAMES[i];
			}
		}
		return "Item " + id;
	}

	public void login(String hash, String name)
	{
		client.rt.onLogin(hash, name, now.get());
		client.rt.read(() -> null).join();
	}

	/** The claim has taken the file and writes the account's new history: what it publishes until that is there, while {@code look} runs. */
	public void whileClaiming(String oldName, String hash, java.util.concurrent.Callable<?> look) throws Exception
	{
		String file = oldName + ".json";
		MigrationStatus before = client.rt.statuses().get(file);
		client.rt.publish(file, MigrationStatus.queued(hash, name(hash), file).opened(true).running(0, 0, 0));
		look.call();
		client.rt.publish(file, before);
	}

	private String name(String hash)
	{
		return directory.displayName(hash);
	}

	public void logout(String hash)
	{
		client.rt.onLogout(hash);
		client.rt.read(() -> null).join();
	}

	/** The next look for new files in the folder. */
	public void look()
	{
		now.addAndGet(V2Runtime.FILE_SCAN_MS);
		client.rt.tickNow().join();
	}

	/** Until the file's upgrade is in one of {@code states}. */
	public void until(String name, MigrationStatus.State... states) throws InterruptedException
	{
		await(name + " in " + Arrays.toString(states), () ->
		{
			MigrationStatus s = client.rt.statuses().get(name + ".json");
			return s != null && Arrays.asList(states).contains(s.getState());
		});
		client.rt.read(() -> null).join();
	}

	public void close()
	{
		tearDownClients();
	}

	// ---- the sidebar's host -----------------------------------------------------------------------------------

	@Override
	public Long hiddenBefore(String accountId)
	{
		return null;
	}

	@Override
	public ZoneId zone()
	{
		return zone;
	}

	@Override
	public FirstRunState.Sends sends()
	{
		return sends;
	}

	@Override
	public boolean whatsNewSeen()
	{
		return seen;
	}
}
