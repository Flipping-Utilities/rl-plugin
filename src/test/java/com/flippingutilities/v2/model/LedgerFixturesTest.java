package com.flippingutilities.v2.model;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import org.junit.Test;

/**
 * Parses every shared ledger fixture (src/test/resources/v2/fixtures) and checks that the fixtures are internally
 * consistent: every line decodes, round-trips and is valid; every expected transaction's totals equal the conserving
 * shares of the legs it names, with the per-fill tax; every source's units are tiled exactly by transaction legs,
 * open lots and missing-buy (unfunded) ranges; profits add up. It does not run a ledger engine: W2's engine test
 * feeds {@code input} to the engine and compares with {@code expected}.
 */
public class LedgerFixturesTest
{
	private static final String NL = System.lineSeparator();
	private static final Set<String> CASE_KEYS = new HashSet<>(Arrays.asList(
		"name", "tags", "note", "settings", "input", "expected", "checkpoints"));
	private static final Set<String> EXPECTED_KEYS = new HashSet<>(Arrays.asList(
		"transactions", "unfunded", "lots", "movements", "profit", "suggestions", "note"));

	@Test
	public void fifoV2FixturesAreUpToDate() throws Exception
	{
		String generated = FifoV2FixtureConverter.generate();
		Path committed = V2Fixtures.SOURCE_DIR.resolve(FifoV2FixtureConverter.OUT);
		if (System.getenv("REGEN_V2_FIXTURES") != null)
		{
			Files.write(committed, generated.getBytes(StandardCharsets.UTF_8));
		}
		String text = new String(Files.readAllBytes(committed), StandardCharsets.UTF_8).replace("\r\n", "\n");
		assertEquals("fifo-v2.json is stale: run with REGEN_V2_FIXTURES=1", generated, text);
	}

	@Test
	public void everyFixtureFileParsesAndIsConsistent() throws Exception
	{
		List<Path> files = V2Fixtures.files();
		assertTrue("expected fixture files, got " + files, files.size() >= 2);
		int cases = 0;
		Set<String> names = new HashSet<>();
		for (Path p : files)
		{
			JsonObject root = V2Fixtures.load(p);
			assertEquals(p + ": format", V2Fixtures.FORMAT, root.get("format").getAsString());
			assertEquals(p + ": schema", Schema.VERSION, root.get("schema").getAsInt());
			assertEquals(p + ": taxVersion", Tax.VERSION, root.get("taxVersion").getAsInt());
			for (JsonElement e : root.getAsJsonArray("cases"))
			{
				JsonObject c = e.getAsJsonObject();
				String name = p.getFileName() + " / " + c.get("name").getAsString();
				assertTrue("duplicate case " + name, names.add(name));
				try
				{
					checkCase(c);
				}
				catch (AssertionError | RuntimeException ex)
				{
					throw new AssertionError(name + ": " + ex.getMessage(), ex);
				}
				cases++;
			}
		}
		assertTrue("expected the fifo_v2 and ledger cases, got " + cases, cases >= 25);
	}

	/** W2: every case runs through the real engine and ends in exactly the expected state (and every checkpoint). */
	@Test
	public void engineReproducesEveryFixture() throws Exception
	{
		List<String> failures = new ArrayList<>();
		int cases = 0;
		for (Path p : V2Fixtures.files())
		{
			for (JsonElement e : V2Fixtures.load(p).getAsJsonArray("cases"))
			{
				JsonObject c = e.getAsJsonObject();
				String name = p.getFileName() + " / " + c.get("name").getAsString();
				for (String problem : EngineFixtureRunner.run(c, false))
				{
					failures.add(name + ": " + problem);
				}
				cases++;
			}
		}
		assertTrue(failures.size() + " problems in " + cases + " cases:" + NL + String.join(NL, failures), failures.isEmpty());
	}

	/** fifo_v2 cases fed in reverse arrival order, then recalculated, give the same answer (late data is deterministic). */
	@Test
	public void engineReversedArrivalPlusRematchEqualsFixture() throws Exception
	{
		List<String> failures = new ArrayList<>();
		for (JsonElement e : V2Fixtures.load(V2Fixtures.SOURCE_DIR.resolve(FifoV2FixtureConverter.OUT)).getAsJsonArray("cases"))
		{
			JsonObject c = e.getAsJsonObject();
			for (String problem : EngineFixtureRunner.run(c, true))
			{
				failures.add(c.get("name").getAsString() + ": " + problem);
			}
		}
		assertTrue(String.join(NL, failures), failures.isEmpty());
	}

	/** The ledger cases the M1 brief asks for exist (by tag). */
	@Test
	public void ledgerCasesCoverTheBrief() throws Exception
	{
		Set<String> tags = new HashSet<>();
		for (Path p : V2Fixtures.files())
		{
			for (JsonElement c : V2Fixtures.load(p).getAsJsonArray("cases"))
			{
				JsonArray t = c.getAsJsonObject().getAsJsonArray("tags");
				t.forEach(x -> tags.add(x.getAsString()));
			}
		}
		for (String want : Arrays.asList("fifo_v2", "swap", "awaiting_rebuy", "pools", "recipe-tree", "group",
			"late-data", "coalesced-fills", "produced", "writeoff-loss", "writeoff-close", "legacy-fills", "consumed"))
		{
			assertTrue("no fixture tagged " + want, tags.contains(want));
		}
	}

	// ------------------------------------------------------------------ one case

	private static void checkCase(JsonObject c)
	{
		for (String k : c.keySet())
		{
			assertTrue("unknown case key " + k, CASE_KEYS.contains(k));
		}
		List<JsonObject> input = new ArrayList<>();
		for (JsonElement e : c.getAsJsonArray("input"))
		{
			JsonObject raw = e.getAsJsonObject();
			for (String k : raw.keySet())
			{
				assertTrue("unknown fixture meta key " + k, !k.startsWith("@") || k.equals("@arr"));
			}
			JsonObject line = V2Fixtures.stripMeta(raw);
			LedgerRecord r = RecordCodec.fromJson(line);
			assertTrue("unknown record kind in " + line, !(r instanceof UnknownRecord));
			assertEquals("invalid " + line, "[]", RecordValidator.problems(r).toString());
			assertEquals("round trip of " + line, line, RecordCodec.toJson(r));
			input.add(line);
		}
		checkExpected(input, c.getAsJsonObject("expected"), "expected");
		if (c.has("checkpoints"))
		{
			for (JsonElement e : c.getAsJsonArray("checkpoints"))
			{
				JsonObject cp = e.getAsJsonObject();
				int after = cp.get("after").getAsInt();
				assertTrue("checkpoint after " + after, after > 0 && after < input.size());
				checkExpected(input.subList(0, after), cp.getAsJsonObject("expected"), "checkpoint after " + after);
			}
		}
	}

	private static final class Source
	{
		String ref;
		String account;
		int itemId;
		boolean inflow;
		long qty;
		Long total;
		long tax;
		long orderTime;
		String tradeId;
		boolean usable = true;
	}

	private static void checkExpected(List<JsonObject> lines, JsonObject expected, String where)
	{
		for (String k : expected.keySet())
		{
			assertTrue(where + ": unknown expected key " + k, EXPECTED_KEYS.contains(k));
		}
		Map<String, Source> sources = new LinkedHashMap<>();
		Map<String, TradeRecord> trades = new HashMap<>();
		List<JsonObject> all = new ArrayList<>(lines);
		if (expected.has("movements"))
		{
			for (JsonElement e : expected.getAsJsonArray("movements"))
			{
				MovementRecord m = (MovementRecord) RecordCodec.fromJson(e.getAsJsonObject());
				assertEquals(where + ": invalid engine movement", "[]", RecordValidator.problems(m).toString());
				all.add(e.getAsJsonObject());
			}
		}
		for (JsonObject line : all)
		{
			LedgerRecord r = RecordCodec.fromJson(line);
			if (r instanceof TradeRecord)
			{
				trades.put(((TradeRecord) r).getId(), (TradeRecord) r);
			}
			else if (r instanceof FillRecord)
			{
				FillRecord f = (FillRecord) r;
				Source s = new Source();
				s.ref = f.ref();
				s.account = f.getAccount();
				s.itemId = f.getItemId();
				s.inflow = f.isBuy();
				s.qty = f.getQty();
				s.total = f.getSpent();
				s.tax = f.tax();
				s.orderTime = f.orderTime();
				s.tradeId = f.getTradeId();
				assertTrue(where + ": duplicate fill " + s.ref, sources.put(s.ref, s) == null);
			}
			else if (r instanceof MovementRecord)
			{
				MovementRecord m = (MovementRecord) r;
				Source s = new Source();
				s.ref = m.ref();
				s.account = m.getAccount();
				s.itemId = m.getItemId();
				s.inflow = m.isInflow();
				s.qty = Math.abs(m.getQty());
				s.total = m.getValue();
				s.orderTime = m.getAt();
				s.usable = !m.isDeleted();
				sources.put(s.ref, s); // upsert
			}
		}
		for (Source s : sources.values())
		{
			if (s.tradeId != null)
			{
				TradeRecord t = trades.get(s.tradeId);
				assertTrue(where + ": fill without a trade line " + s.ref, t != null);
				assertEquals(where + ": fill item/side differ from the trade " + s.ref, t.getItemId() + "/" + t.isBuy(),
					s.itemId + "/" + s.inflow);
				s.usable = !t.isExcluded() && !t.isDeleted();
			}
		}

		Map<String, List<long[]>> cover = new HashMap<>();
		long profit = 0;
		int n = 0;
		for (JsonElement e : expected.getAsJsonArray("transactions"))
		{
			JsonObject j = e.getAsJsonObject().deepCopy();
			assertTrue(where + ": expected transactions have no id", !j.has("i"));
			j.addProperty("i", "expected-" + n++);
			TransactionRecord x = (TransactionRecord) RecordCodec.fromJson(j);
			List<String> problems = RecordValidator.problems(x);
			assertEquals(where + ": invalid " + e, "[]", problems.toString());
			checkTransaction(x, sources, where + ": " + e);
			for (Leg l : x.getInputs())
			{
				cover.computeIfAbsent(l.getRef(), k -> new ArrayList<>()).add(new long[]{l.getFrom(), l.getTo()});
			}
			for (Leg l : x.getOutputs())
			{
				cover.computeIfAbsent(l.getRef(), k -> new ArrayList<>()).add(new long[]{l.getFrom(), l.getTo()});
			}
			if (x.getProfit() != null)
			{
				profit += x.getProfit();
			}
		}
		for (JsonElement e : expected.getAsJsonArray("unfunded"))
		{
			JsonObject u = e.getAsJsonObject();
			Source s = sources.get(u.get("r").getAsString());
			assertTrue(where + ": unfunded of unknown ref " + u, s != null && !s.inflow);
			cover.computeIfAbsent(s.ref, k -> new ArrayList<>()).add(new long[]{u.get("u0").getAsLong(), u.get("u1").getAsLong()});
		}
		for (JsonElement e : expected.getAsJsonArray("lots"))
		{
			JsonObject lot = e.getAsJsonObject();
			Source s = sources.get(lot.get("r").getAsString());
			assertTrue(where + ": lot of unknown ref " + lot, s != null && s.inflow);
			long from = lot.get("u0").getAsLong();
			long to = lot.get("u1").getAsLong();
			assertTrue(where + ": lot needs a pool " + lot, Pool.fromWire(lot.get("pl").getAsString()) != null);
			Long cost = s.total == null ? null : Shares.share(s.total, from, to, s.qty);
			Long want = lot.has("c") ? lot.get("c").getAsLong() : null;
			assertEquals(where + ": lot cost " + lot, cost, want);
			cover.computeIfAbsent(s.ref, k -> new ArrayList<>()).add(new long[]{from, to});
		}
		for (Source s : sources.values())
		{
			List<long[]> ranges = cover.getOrDefault(s.ref, new ArrayList<>());
			if (!s.usable)
			{
				assertTrue(where + ": excluded/deleted source used " + s.ref, ranges.isEmpty());
				continue;
			}
			ranges.sort(Comparator.comparingLong(r -> r[0]));
			long at = 0;
			for (long[] r : ranges)
			{
				assertEquals(where + ": units of " + s.ref + " not tiled exactly (gap or overlap at " + at + ")", at, r[0]);
				at = r[1];
			}
			assertEquals(where + ": units of " + s.ref + " not all accounted for", s.qty, at);
		}
		assertEquals(where + ": profit", expected.get("profit").getAsLong(), profit);
		if (expected.has("suggestions"))
		{
			for (JsonElement e : expected.getAsJsonArray("suggestions"))
			{
				assertTrue(where + ": suggestion key " + e, e.getAsString().split(":", 3).length == 3);
			}
		}
	}

	private static void checkTransaction(TransactionRecord x, Map<String, Source> sources, String where)
	{
		List<Source> ins = new ArrayList<>();
		Long cost = 0L;
		for (Leg l : x.getInputs())
		{
			Source s = sources.get(l.getRef());
			assertTrue(where + ": unknown input " + l, s != null);
			assertTrue(where + ": input must be an inflow " + l, s.inflow);
			assertTrue(where + ": input beyond the source " + l, l.getTo() <= s.qty);
			cost = cost == null || s.total == null ? null : cost + Shares.of(s.total, s.qty, l);
			ins.add(s);
		}
		Long proceeds = 0L;
		long tax = 0;
		List<Source> outs = new ArrayList<>();
		for (Leg l : x.getOutputs())
		{
			Source s = sources.get(l.getRef());
			assertTrue(where + ": unknown output " + l, s != null);
			assertTrue(where + ": output must be an outflow " + l, !s.inflow);
			assertTrue(where + ": output beyond the source " + l, l.getTo() <= s.qty);
			proceeds = proceeds == null || s.total == null ? null : proceeds + Shares.of(s.total, s.qty, l);
			tax += Shares.share(s.tax, l.getFrom(), l.getTo(), s.qty);
			outs.add(s);
		}
		for (Leg l : x.getMakes())
		{
			Source s = sources.get(l.getRef());
			assertTrue(where + ": crafted lot must be listed in expected.movements " + l, s != null && s.inflow);
		}
		assertEquals(where + ": tax = per-fill tax shares", tax, x.getTax());
		if (x.getMethod() == Method.LEGACY && x.getInputs().isEmpty())
		{
			return;
		}
		if (x.getType() != TxKind.PRODUCED && !x.isOpen() && !missesIngredient(x))
		{
			assertEquals(where + ": cost = input shares", cost, x.getCost());
		}
		if (!x.getOutputs().isEmpty() && x.getType() != TxKind.WRITEOFF)
		{
			assertEquals(where + ": proceeds = output shares", proceeds, x.getProceeds());
		}
		// accounts: one account unless a group funds it
		if (x.getGroup() == null && x.getAccount() != null)
		{
			for (Source s : ins)
			{
				assertEquals(where + ": cross-account input without a group", x.getAccount(), s.account);
			}
		}
		for (Source s : outs)
		{
			assertTrue(where + ": the attribution account is the seller", x.getAccount() == null || x.getAccount().equals(s.account));
		}
		// time-range rule: buys available from atMin, sells ordered at atMax
		long firstOut = outs.stream().mapToLong(s -> s.orderTime).min().orElse(Long.MAX_VALUE);
		long lastOut = outs.stream().mapToLong(s -> s.orderTime).max().orElse(Long.MIN_VALUE);
		if (x.getMethod() == Method.V2 && x.getType() == TxKind.FLIP)
		{
			for (Source s : ins)
			{
				assertTrue(where + ": not causal: " + s.ref, s.orderTime <= firstOut);
			}
			assertEquals(where + ": closedAt = the sale", lastOut, x.getClosedAt());
		}
		if (x.getType() == TxKind.REVERSE)
		{
			for (Source s : ins)
			{
				assertTrue(where + ": a reverse re-buy comes after the sale: " + s.ref, s.orderTime > lastOut);
			}
			assertEquals(where + ": reverse openedAt = the sale", Long.valueOf(firstOut), x.getOpenedAt());
			long close = x.isOpen() ? lastOut : ins.stream().mapToLong(s -> s.orderTime).max().getAsLong();
			assertEquals(where + ": reverse closedAt = the re-buy", close, x.getClosedAt());
		}
		else if (!ins.isEmpty())
		{
			assertEquals(where + ": openedAt = earliest input", Long.valueOf(ins.stream().mapToLong(s -> s.orderTime).min()
				.getAsLong()), x.getOpenedAt());
		}
		if (x.getTree() != null)
		{
			checkTree(x, sources, where);
		}
	}

	/** A recipe with an ingredient no lot was found for: it isn't among the legs, so the cost is unknown. */
	private static boolean missesIngredient(TransactionRecord x)
	{
		return x.getType() == TxKind.RECIPE && x.getMethod() == Method.USER && x.getCost() == null;
	}

	/**
	 * Recomputes a recipe tree's costs from its legs: leftovers, co-products and retained must match. With a missing
	 * ingredient, the lots whose value isn't known have none and nothing is retained.
	 */
	private static void checkTree(TransactionRecord x, Map<String, Source> sources, String where)
	{
		Map<String, Long> leftovers = new HashMap<>();
		long rootUsed = nodeCost(x.getTree(), x, sources, leftovers, true);
		long retained = 0;
		for (Leg l : x.getMakes())
		{
			Source s = sources.get(l.getRef());
			Long left = leftovers.get(l.getRef());
			long value = left != null ? left : rootUsed; // a make that isn't a leftover is the kept product
			if (missesIngredient(x) && s.total == null)
			{
				continue;
			}
			assertEquals(where + ": crafted lot value " + l, Long.valueOf(value), s.total);
			retained += value;
		}
		assertEquals(where + ": retained = crafted lots' cost", missesIngredient(x) ? 0 : retained, x.getRetained());
	}

	private static long nodeCost(RecipeNode n, TransactionRecord x, Map<String, Source> sources,
		Map<String, Long> leftovers, boolean root)
	{
		long batch = n.getOtherCost();
		for (int i : n.getLegs())
		{
			Leg l = x.getInputs().get(i);
			Source s = sources.get(l.getRef());
			assertEquals("leg " + l + " is item " + s.itemId + ", not a component of node " + n.getItemId(), true,
				s.total != null);
			batch += Shares.of(s.total, s.qty, l);
		}
		for (RecipeNode c : n.getChildren())
		{
			batch += nodeCost(c, x, sources, leftovers, false);
		}
		long total = n.getWeight();
		for (RecipeNode.CoProduct p : n.getCoProducts())
		{
			total += p.getWeight();
		}
		long own = batch;
		long from = n.getWeight();
		for (RecipeNode.CoProduct p : n.getCoProducts())
		{
			long value = Shares.share(batch, from, from + p.getWeight(), total);
			leftovers.put(p.getLot(), value);
			from += p.getWeight();
			own -= value;
		}
		long used = Shares.share(own, 0, n.getQty(), n.batch());
		if (n.getLeftover() != null)
		{
			leftovers.put(n.getLeftover(), own - used);
		}
		return used;
	}

	@Test
	public void theCheckerCatchesABrokenFixture()
	{
		JsonObject c = new JsonObject();
		JsonArray input = new JsonArray();
		input.add(RecordCodec.toJson(TradeRecord.builder().id("b").itemId(4151).buy(true).totalQty(2).filledQty(2)
			.spent(100).state(TradeState.COMPLETE).createdAt(1).updatedAt(1).build()));
		input.add(RecordCodec.toJson(FillRecord.builder().tradeId("b").itemId(4151).buy(true).qty(2).spent(100).atMin(1)
			.atMax(1).quality(Quality.LIVE).build()));
		c.add("input", input);
		JsonObject expected = new JsonObject();
		expected.add("transactions", new JsonArray());
		expected.add("unfunded", new JsonArray());
		JsonArray lots = new JsonArray();
		lots.add(FifoV2FixtureConverter.range("f:b:0", 0, 1, Pool.FLIP, 50L)); // one unit missing
		expected.add("lots", lots);
		expected.addProperty("profit", 0);
		c.add("expected", expected);
		try
		{
			checkCase(c);
			fail("a lot range missing one unit must be caught");
		}
		catch (AssertionError expectedError)
		{
			assertTrue(expectedError.getMessage(), expectedError.getMessage().contains("not all accounted for"));
		}
	}
}
