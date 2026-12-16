package com.flippingutilities.v2.model;

import com.flippingutilities.v2.ledger.IdSource;
import com.flippingutilities.v2.ledger.InMemoryLedgerStore;
import com.flippingutilities.v2.ledger.Ledger;
import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.ledger.LedgerPosition;
import com.flippingutilities.v2.ledger.LedgerSnapshot;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.Assert.assertEquals;
import org.junit.Test;

/**
 * Every shared fixture through the {@link LedgerEngine} facade: the journal it writes must hold the same active
 * transactions (and the snapshot the same open lots) as one plain {@link Ledger} fed the same lines, which
 * {@link LedgerFixturesTest} checks against the fixture's expected state. Run in one session, and reopening the engine
 * from derived state after every line (every recalculation then runs on a component ledger over stub books).
 */
public class EngineFixturesTest
{
	private static final IdSource IDS = IdSource.sequential("e");

	@Test
	public void oneSession() throws Exception
	{
		List<String> problems = new ArrayList<>();
		int n = 0;
		for (JsonObject c : cases())
		{
			n++;
			run(c, false, problems);
		}
		assertEquals(String.join("\n", problems), 0, problems.size());
		System.out.println("[engine fixtures] one session: " + n + " cases equal to the plain ledger");
	}

	@Test
	public void reopenAfterEveryLine() throws Exception
	{
		List<String> problems = new ArrayList<>();
		int n = 0;
		for (JsonObject c : cases())
		{
			n++;
			run(c, true, problems);
		}
		assertEquals(String.join("\n", problems), 0, problems.size());
		System.out.println("[engine fixtures] reopen after every line: " + n + " cases equal to the plain ledger");
	}

	static List<JsonObject> cases() throws Exception
	{
		List<JsonObject> out = new ArrayList<>();
		for (Path p : V2Fixtures.files())
		{
			for (JsonElement e : V2Fixtures.load(p).getAsJsonArray("cases"))
			{
				out.add(e.getAsJsonObject());
			}
		}
		return out;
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
		long window = settings.has("autoRematchWindowMs") ? settings.get("autoRematchWindowMs").getAsLong() : Ledger.DAY_MS;
		InMemoryLedgerStore store = new InMemoryLedgerStore();
		AtomicLong clock = new AtomicLong();
		LedgerEngine e = null;
		long last = 0;
		String lastAccount = "acc";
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
				}
				e = new LedgerEngine(store, LedgerEngine.Options.builder().inline(true).clock(clock::get).ids(IDS).prices(EngineFixtureRunner.prices(c))
					.autoRematchWindowMs(window).build());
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
		List<String> w = sigs(want.transactions());
		List<String> g = sigs(journaled(store).values());
		if (!w.equals(g))
		{
			List<String> missing = new ArrayList<>(w);
			missing.removeAll(g);
			List<String> extra = new ArrayList<>(g);
			extra.removeAll(w);
			problems.add(name + ": transactions missing " + missing + " extra " + extra);
		}
		Map<String, Long> wl = lots(want.openLots());
		Map<String, Long> gl = new TreeMap<>();
		LedgerSnapshot s = e.snapshot();
		for (Map<Integer, LedgerPosition> m : s.getPositions().values())
		{
			for (LedgerPosition p : m.values())
			{
				gl.putAll(lots(p.getOpenLots()));
			}
		}
		if (!wl.equals(gl))
		{
			problems.add(name + ": open lots " + wl + " vs " + gl);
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

	static Map<String, TransactionRecord> journaled(InMemoryLedgerStore store) throws Exception
	{
		Map<String, TransactionRecord> out = new LinkedHashMap<>();
		for (String a : store.accounts())
		{
			store.loadAll(a, s -> {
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

	static List<String> sigs(Iterable<TransactionRecord> txs)
	{
		List<String> out = new ArrayList<>();
		for (TransactionRecord x : txs)
		{
			out.add(RecordCodec.encode(x.toBuilder().id("x").createdAt(null).supersedes(null).provenance(null).note(null)
				.extra(null).build()));
		}
		out.sort(null);
		return out;
	}

	static Map<String, Long> lots(List<Ledger.OpenUnits> units)
	{
		Map<String, Long> out = new TreeMap<>();
		for (Ledger.OpenUnits u : units)
		{
			out.merge(u.ref + "|" + u.pool, u.qty(), Long::sum);
		}
		return out;
	}
}
