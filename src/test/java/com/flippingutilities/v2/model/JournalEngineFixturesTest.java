package com.flippingutilities.v2.model;

import com.flippingutilities.v2.ledger.IdSource;
import com.flippingutilities.v2.ledger.Ledger;
import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.ledger.LedgerPosition;
import com.flippingutilities.v2.ledger.LedgerSnapshot;
import com.flippingutilities.v2.storage.JournalLedgerStore;
import com.flippingutilities.v2.storage.ProfileStore;
import com.flippingutilities.v2.storage.StoreOptions;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicLong;
import net.runelite.client.util.Filepath;
import org.junit.Test;

import static org.junit.Assert.assertEquals;

/**
 * {@link EngineFixturesTest} on the real disk store: every shared fixture through the engine over
 * {@link JournalLedgerStore}, in one session and closing everything (store and engine) after every line, so each
 * reopen goes through account.json, the journal and the derived state in lots.json.gz/totals.json.gz. The journal must
 * hold the same active transactions and the snapshot the same open lots as a plain {@link Ledger} fed the same lines.
 */
public class JournalEngineFixturesTest
{
	private static final IdSource IDS = IdSource.sequential("e");

	@Test
	public void oneSessionOnDisk() throws Exception
	{
		check(false);
	}

	@Test
	public void reopenStoreAndEngineAfterEveryLine() throws Exception
	{
		check(true);
	}

	private static void check(boolean reopen) throws Exception
	{
		List<String> problems = new ArrayList<>();
		int n = 0;
		for (JsonObject c : EngineFixturesTest.cases())
		{
			n++;
			run(c, reopen, problems);
		}
		assertEquals(String.join("\n", problems), 0, problems.size());
		System.out.println("[journal engine fixtures] " + (reopen ? "reopen after every line" : "one session") + ": "
			+ n + " cases equal to the plain ledger");
	}

	private static void run(JsonObject c, boolean reopen, List<String> problems) throws Exception
	{
		String name = c.get("name").getAsString() + (reopen ? " (reopen)" : "");
		List<JsonObject> input = new ArrayList<>();
		for (JsonElement e : c.getAsJsonArray("input"))
		{
			input.add(e.getAsJsonObject());
		}
		Ledger want = EngineFixtureRunner.feed(c, input, new ArrayList<>());
		JsonObject settings = c.has("settings") ? c.getAsJsonObject("settings") : new JsonObject();
		long window = settings.has("autoRematchWindowMs") ? settings.get("autoRematchWindowMs").getAsLong()
			: Ledger.DAY_MS;
		Path dir = Files.createTempDirectory("w1-engine-");
		Filepath root = Filepath.Unchecked.getRooted(dir);
		AtomicLong clock = new AtomicLong();
		StoreOptions opts = StoreOptions.builder().clock(clock::get).fsync(false).build();
		ProfileStore profile = null;
		JournalLedgerStore store = null;
		LedgerEngine e = null;
		long last = 0;
		String lastAccount = "acc";
		try
		{
			for (JsonObject raw : input)
			{
				LedgerRecord r = RecordCodec.fromJson(V2Fixtures.stripMeta(raw));
				long arr = raw.has("@arr") ? raw.get("@arr").getAsLong() : EngineFixtureRunner.defaultArrival(r, last);
				last = arr;
				clock.set(arr);
				if (e == null || reopen)
				{
					if (e != null)
					{
						e.flush().join();
						profile.close();
					}
					profile = new ProfileStore(root, opts);
					store = new JournalLedgerStore(profile);
					e = new LedgerEngine(store, LedgerEngine.Options.builder().inline(true).clock(clock::get).ids(IDS)
						.prices(EngineFixtureRunner.prices(c)).autoRematchWindowMs(window).build());
					e.open().join();
				}
				String account = accountOf(r, lastAccount);
				lastAccount = account;
				try
				{
					e.append(account, Collections.singletonList(r)).join();
				}
				catch (CompletionException ex)
				{
					if (!(ex.getCause() instanceof com.flippingutilities.v2.ledger.LedgerException))
					{
						problems.add(name + ": " + RecordCodec.encode(r) + " threw " + ex.getCause());
						ex.getCause().printStackTrace();
					}
				}
			}
			e.flush().join();
			List<String> w = EngineFixturesTest.sigs(want.transactions());
			List<String> g = EngineFixturesTest.sigs(journaled(store).values());
			if (!w.equals(g))
			{
				List<String> missing = new ArrayList<>(w);
				missing.removeAll(g);
				List<String> extra = new ArrayList<>(g);
				extra.removeAll(w);
				problems.add(name + ": transactions missing " + missing + " extra " + extra);
			}
			Map<String, Long> wl = EngineFixturesTest.lots(want.openLots());
			Map<String, Long> gl = new TreeMap<>();
			LedgerSnapshot s = e.snapshot();
			for (Map<Integer, LedgerPosition> m : s.getPositions().values())
			{
				for (LedgerPosition p : m.values())
				{
					gl.putAll(EngineFixturesTest.lots(p.getOpenLots()));
				}
			}
			if (!wl.equals(gl))
			{
				problems.add(name + ": open lots " + wl + " vs " + gl);
			}
			for (String a : store.accounts())
			{
				long corrupt = profile.account(a).health().corruptionEvents();
				if (corrupt != 0)
				{
					problems.add(name + ": " + corrupt + " storage corruption events in " + a);
				}
			}
		}
		finally
		{
			if (profile != null)
			{
				profile.close();
			}
		}
	}

	private static String accountOf(LedgerRecord r, String fallback)
	{
		String a = null;
		if (r instanceof FillRecord)
		{
			a = ((FillRecord) r).getAccount();
		}
		else if (r instanceof TradeRecord)
		{
			a = ((TradeRecord) r).getAccount();
		}
		else if (r instanceof MovementRecord)
		{
			a = ((MovementRecord) r).getAccount();
		}
		else if (r instanceof DecisionRecord)
		{
			a = ((DecisionRecord) r).getAccount();
		}
		else if (r instanceof PolicyRecord)
		{
			a = ((PolicyRecord) r).getAccount();
		}
		else if (r instanceof AccountRecord)
		{
			a = ((AccountRecord) r).getId();
		}
		return a == null ? fallback : a;
	}

	private static Map<String, TransactionRecord> journaled(JournalLedgerStore store) throws Exception
	{
		Map<String, TransactionRecord> out = new LinkedHashMap<>();
		for (String a : store.accounts())
		{
			store.loadAll(a, s ->
			{
				if (s.getRecord() instanceof TransactionRecord)
				{
					out.put(((TransactionRecord) s.getRecord()).getId(), (TransactionRecord) s.getRecord());
				}
				else if (s.getRecord() instanceof VoidRecord)
				{
					out.remove(((VoidRecord) s.getRecord()).getTransactionId());
				}
			});
		}
		return out;
	}
}
