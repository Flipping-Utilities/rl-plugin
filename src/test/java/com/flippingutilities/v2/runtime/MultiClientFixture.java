package com.flippingutilities.v2.runtime;

import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.FlippingItem;
import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.v2.fixtures.V1FuzzGenerator;
import com.flippingutilities.v2.ledger.LedgerPosition;
import com.flippingutilities.v2.ledger.LedgerSnapshot;
import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.migration.V1Baseline;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.selfcheck.SelfCheckMetrics;
import com.flippingutilities.v2.storage.StoreOptions;
import com.flippingutilities.v2.storage.fills.FillCoalescer;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import net.runelite.client.util.Filepath;
import net.runelite.http.api.RuneLiteAPI;
import org.junit.After;
import org.junit.Before;

/**
 * Several RuneLite clients on one profile, in one JVM (docs/v2/multi-client.md): each {@link Client} is its own
 * {@link V2Runtime} over the same folder, so they share files and leases exactly like processes do (the leases are
 * keyed by owner object). The v1 files are synthetic ({@link V1FuzzGenerator}), so these tests run anywhere.
 */
abstract class MultiClientFixture
{
	static final Gson GSON = RuneLiteAPI.GSON;
	Path root;
	ScheduledExecutorService scheduler;
	final AtomicLong now = new AtomicLong(1_797_000_000_000L);
	final List<Client> clients = new ArrayList<>();
	/** A client that is alone doesn't give others 1.5 seconds to leave a folder before each rebuild. */
	boolean aloneIsQuick;
	/** The game's name, asked for by each upgrade: a test makes one fail. */
	volatile java.util.function.Supplier<String> gameName = () -> "osrs";

	final class Client
	{
		final int n;
		V2Runtime rt;
		boolean gone;

		Client(int n)
		{
			this.n = n;
		}

		@Override
		public String toString()
		{
			return "client " + n + (rt != null && rt.isWriter() ? " (writer)" : "");
		}
	}

	/**
	 * Seeds of a random multi-client test: {@code -D<single>=} replays one; {@code -D<list>=a,b,c} runs those; otherwise
	 * the fixed list, which CI runs on every build (several seeds catch what one seed's interleavings miss).
	 */
	static List<Object[]> seeds(String single, String list, long... fixed)
	{
		List<Object[]> out = new ArrayList<>();
		String one = System.getProperty(single), many = System.getProperty(list);
		if (one != null && !one.trim().isEmpty())
		{
			out.add(new Object[]{Long.parseLong(one.trim())});
		}
		else if (many != null && !many.trim().isEmpty())
		{
			for (String x : many.split(","))
			{
				out.add(new Object[]{Long.parseLong(x.trim())});
			}
		}
		else
		{
			for (long x : fixed)
			{
				out.add(new Object[]{x});
			}
		}
		return out;
	}

	@Before
	public void setUpClients() throws IOException
	{
		root = Files.createTempDirectory("w3-clients-");
		scheduler = Executors.newScheduledThreadPool(2);
	}

	@After
	public void tearDownClients()
	{
		for (Client c : clients)
		{
			if (!c.gone)
			{
				try
				{
					c.rt.close();
				}
				catch (RuntimeException e)
				{
					// next
				}
			}
		}
		scheduler.shutdownNow();
		assertV1FilesUntouched();
	}

	/** Each v1 file as seeded, or as a test allowed it to change ({@link #v1MayChange}): its mtime and content. */
	final Map<Path, String> v1Seen = new HashMap<>();

	static String v1Stamp(Path f) throws IOException
	{
		return Files.getLastModifiedTime(f).toMillis() + ":" + Arrays.hashCode(Files.readAllBytes(f));
	}

	/** What a client that died now would leave: a copy of the profile (lock files apart: a dead client holds none). */
	Path copyProfile()
	{
		try
		{
			Path to = Files.createTempDirectory("r8-crash-");
			try (java.util.stream.Stream<Path> s = Files.walk(root))
			{
				for (Path p : (Iterable<Path>) s::iterator)
				{
					Path t = to.resolve(root.relativize(p).toString());
					if (Files.isDirectory(p))
					{
						Files.createDirectories(t);
					}
					else if (!p.getFileName().toString().contains("lock"))
					{
						try
						{
							Files.copy(p, t, java.nio.file.StandardCopyOption.COPY_ATTRIBUTES);
						}
						catch (java.nio.file.NoSuchFileException e)
						{
							// a temporary file that went meanwhile
						}
					}
				}
			}
			return to;
		}
		catch (IOException e)
		{
			throw new AssertionError(e);
		}
	}

	/** The test wrote this v1 file itself (the escape hatch, a hand-made 1.x save): its current state is the expected one. */
	void v1MayChange(Path f) throws IOException
	{
		v1Seen.put(f, v1Stamp(f));
	}

	/**
	 * WP1: 2.0 never writes a v1 file (no mtime moves, no new file) except through the escape hatch; only the
	 * simulated 1.x clients ({@link V1ClientSim}) and the test itself do. Checked after every multi-client test.
	 */
	void assertV1FilesUntouched()
	{
		if (root == null || !Files.isDirectory(root))
		{
			return;
		}
		List<String> moved = new ArrayList<>();
		try (java.util.stream.Stream<Path> s = Files.list(root))
		{
			for (Path f : (Iterable<Path>) s::iterator)
			{
				if (!Files.isRegularFile(f) || !f.getFileName().toString().endsWith(".json"))
				{
					continue;
				}
				String now = v1Stamp(f);
				// a byte-for-byte move (2.0 follows a rename) keeps both: any known stamp is fine
				if (!v1Seen.containsValue(now) && !V1ClientSim.WRITTEN.containsValue(now))
				{
					moved.add(f.getFileName() + (v1Seen.containsKey(f) || V1ClientSim.WRITTEN.containsKey(f) ? " changed" : " created"));
				}
			}
		}
		catch (IOException e)
		{
			throw new AssertionError(e);
		}
		if (!moved.isEmpty())
		{
			throw new AssertionError("2.0 wrote v1 files outside the escape hatch: " + moved);
		}
	}

	/** A synthetic 1.x file that records its account id (upgraded at the writer's start); returns its display name. */
	String seed(long seed, int trades, String hash) throws IOException
	{
		V1FuzzGenerator.Result r = V1FuzzGenerator.generate(seed, trades);
		JsonObject file = new JsonParser().parse(r.json).getAsJsonObject();
		file.addProperty("accountId", hash);
		// every 1.x file has it (AccountData's creation time, never changed by 1.x)
		file.addProperty("lastModifiedAt", 1_700_000_000_000L + seed);
		Files.write(root.resolve(r.accountName + ".json"), file.toString().getBytes(StandardCharsets.UTF_8));
		v1MayChange(root.resolve(r.accountName + ".json"));
		return r.accountName;
	}

	Client client()
	{
		return client(com.flippingutilities.v2.model.Schema.VERSION);
	}

	/** A client of a build that writes schema {@code schema} (lower: an older build, which opens newer accounts read-only). */
	Client client(int schema)
	{
		return client(schema, r -> { });
	}

	/** A current client; {@code beforeStart} runs on its runtime before {@link V2Runtime#start} (a login, a held thread). */
	Client clientWith(java.util.function.Consumer<V2Runtime> beforeStart)
	{
		return client(com.flippingutilities.v2.model.Schema.VERSION, beforeStart);
	}

	/** Runs once, while the upgrade reads a 1.x file. */
	volatile Runnable whileItIsRead;

	/** Runs once, when an import of a 1.x file has failed and before 2.0 has noted that. */
	volatile Runnable onFailedImport;

	Client client(int schema, java.util.function.Consumer<V2Runtime> beforeStart)
	{
		Client c = new Client(clients.size());
		V2Runtime.Host host = new V2Runtime.Host()
		{
			final SelfCheckMetrics metrics = new SelfCheckMetrics();

			@Override
			public Gson gson()
			{
				Runnable then = whileItIsRead;
				if (then != null && java.util.Arrays.stream(new Throwable().getStackTrace()).anyMatch(e -> e.getMethodName().equals("load")))
				{
					whileItIsRead = null;
					then.run();
				}
				return GSON;
			}

			@Override
			public String game()
			{
				return gameName.get();
			}

			@Override
			public Filepath gameRoot()
			{
				return Filepath.Unchecked.getRooted(root);
			}

			@Override
			public SelfCheckMetrics metrics()
			{
				Runnable then = onFailedImport;
				if (then != null && java.util.Arrays.stream(new Throwable().getStackTrace()).anyMatch(e -> e.getMethodName().equals("catchUpLogged")))
				{
					onFailedImport = null;
					then.run();
				}
				return metrics;
			}
		};
		try
		{
			c.rt = new V2Runtime(host, scheduler, StoreOptions.builder().fsync(false).clock(now::get).schema(schema).build());
		}
		catch (IOException e)
		{
			throw new RuntimeException(e);
		}
		clients.add(c);
		for (Client x : live())
		{
			x.rt.folderOpWaitMs = aloneIsQuick && live().size() == 1 ? 0 : V2Runtime.FOLDER_OP_WAIT_MS;
		}
		beforeStart.accept(c.rt);
		c.rt.start().join();
		return c;
	}

	void close(Client c)
	{
		c.rt.close();
		c.gone = true;
	}

	void crash(Client c)
	{
		c.rt.crashForTest();
		c.gone = true;
	}

	List<Client> live()
	{
		List<Client> out = new ArrayList<>();
		for (Client c : clients)
		{
			if (!c.gone)
			{
				out.add(c);
			}
		}
		return out;
	}

	Client writer()
	{
		for (Client c : live())
		{
			if (c.rt.isWriter())
			{
				return c;
			}
		}
		return null;
	}

	/** Every live client runs its fast tick a few times: the writer journals inboxes, the others follow. */
	void settle()
	{
		for (int round = 0; round < 3; round++)
		{
			for (Client c : live())
			{
				c.rt.syncNow().join();
			}
		}
	}

	static void await(String what, BooleanSupplier p) throws InterruptedException
	{
		long end = System.currentTimeMillis() + 120_000;
		while (!p.getAsBoolean())
		{
			if (System.currentTimeMillis() > end)
			{
				throw new AssertionError("timed out: " + what);
			}
			Thread.sleep(20);
		}
	}

	void awaitUpgraded(Client c, String displayName) throws InterruptedException
	{
		String file = displayName + ".json";
		await(displayName + " upgraded", () ->
		{
			MigrationStatus s = c.rt.statuses().get(file);
			if (s != null && s.getState() == MigrationStatus.State.FAILED)
			{
				throw new AssertionError("upgrade failed: " + s.getError() + "\n" + s.getDetails());
			}
			return s != null && s.isUpgraded();
		});
		c.rt.read(() -> null).join();
	}

	static TradeRecord trade(String id, boolean buy, long qty, long spent, long at)
	{
		return TradeRecord.builder().id(id).account(null).itemId(1333).buy(buy).slot(0).offerPrice(spent / qty).totalQty(qty)
			.filledQty(qty).spent(spent).state(TradeState.COMPLETE).createdAt(at - 1000).updatedAt(at).source("plugin").build();
	}

	/** Units journaled under each trade id (aliases folded in). */
	static Map<String, Long> filled(V2Runtime r, String hash)
	{
		Map<String, Long> out = new HashMap<>();
		r.read(() ->
		{
			r.profile().account(hash).loadAll(e ->
			{
				if (e.getRecord() instanceof FillRecord)
				{
					String t = ((FillRecord) e.getRecord()).getTradeId();
					int cut = t.indexOf(FillCoalescer.ALIAS_SEPARATOR);
					out.merge(cut < 0 ? t : t.substring(0, cut), ((FillRecord) e.getRecord()).getQty(), Long::sum);
				}
			});
			return null;
		}).join();
		return out;
	}

	static Set<String> v1Offers(Path file) throws IOException
	{
		AccountData d = V1Baseline.load(Filepath.Unchecked.getRooted(file), GSON);
		Set<String> out = new HashSet<>();
		for (FlippingItem i : d.getTrades())
		{
			for (OfferEvent o : i.getHistory().getCompressedOfferEvents())
			{
				if (o.getUuid() != null)
				{
					out.add(o.getUuid());
				}
			}
		}
		return out;
	}

	/**
	 * What a client shows, minus what depends on the client itself (its session start, prices): held items, holdings,
	 * unresolved and activity per account, the hot window's transactions, answers, and all-time totals per account and
	 * for every account together.
	 */
	static String view(V2Runtime r)
	{
		LedgerSnapshot s = r.snapshot();
		Set<String> accts = new TreeSet<>(r.upgradedAccounts());
		StringBuilder b = new StringBuilder();
		for (String a : accts)
		{
			b.append("== ").append(a).append('\n');
			Map<Integer, LedgerPosition> pos = new TreeMap<>(s.getPositions().getOrDefault(a, Collections.emptyMap()));
			for (LedgerPosition p : pos.values())
			{
				b.append(" pos ").append(p.getItemId()).append(' ').append(p.getHeldQty()).append(' ').append(p.getCostTotal())
					.append(' ').append(p.getUnknownCostQty()).append(' ').append(new TreeMap<>(p.getByPool())).append('\n');
			}
			s.getHoldings().getOrDefault(a, Collections.emptyMap()).entrySet().stream()
				.sorted(Comparator.comparing(e -> e.getKey().name()))
				.forEach(e -> b.append(" hold ").append(e.getKey()).append(' ').append(Arrays.toString(e.getValue())).append('\n'));
			long[] u = s.getUnresolved().get(a);
			b.append(" unresolved ").append(u == null ? "-" : Arrays.toString(u)).append('\n');
			new TreeMap<>(s.getActivity().getOrDefault(a, Collections.emptyMap()))
				.forEach((i, v) -> b.append(" act ").append(i).append(' ').append(Arrays.toString(v)).append('\n'));
			b.append(" total ").append(r.engine().totals(0, Long.MAX_VALUE, Collections.singleton(a)).join()).append('\n');
		}
		b.append("== all ").append(r.engine().totals(0, Long.MAX_VALUE, accts).join()).append('\n');
		List<String> recent = new ArrayList<>();
		for (TransactionRecord t : s.getRecent())
		{
			recent.add(t.getId() + " " + t.getAccount() + " " + t.getType() + " " + t.getProfit() + " " + t.getClosedAt());
		}
		Collections.sort(recent);
		for (String t : recent)
		{
			b.append(" tx ").append(t).append('\n');
		}
		List<String> answers = new ArrayList<>();
		s.getAnswers().forEach(d -> answers.add(d.getId()));
		Collections.sort(answers);
		b.append(" answers ").append(answers).append('\n');
		return b.toString();
	}
}
