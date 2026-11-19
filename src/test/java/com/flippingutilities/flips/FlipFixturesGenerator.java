package com.flippingutilities.flips;

import com.flippingutilities.sync.Trade;
import com.flippingutilities.utilities.Constants;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import org.junit.Assume;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static com.flippingutilities.flips.FlipFixtures.*;

/**
 * Writes src/test/resources/flip-fixtures.json. Only runs with REGENERATE_FLIP_FIXTURES=1:
 * <pre>REGENERATE_FLIP_FIXTURES=1 ./gradlew test --tests '*FlipFixturesGenerator'</pre>
 * <ul>
 *     <li>{@code legacy} expectations are computed by the plugin's real legacy code
 *     ({@code HistoryManager.getFlips}, through {@link FlipCalculator#legacy}), so they are ground truth by definition.</li>
 *     <li>{@code fifo_v2} and {@code hybrid} expectations are the hand-computed constants below (arithmetic in the
 *     comments). The generator refuses to write the file if the Java implementation disagrees with them.</li>
 * </ul>
 */
public class FlipFixturesGenerator
{
	/** 2026-01-01T00:00:00Z: 2% tax era. */
	static final long T0 = 1767225600000L;
	/** 2024-01-01T00:00:00Z: 1% tax era. */
	static final long T_OLD_TAX = 1704067200000L;
	/** 2020-01-01T00:00:00Z: before GE tax. */
	static final long T_NO_TAX = 1577836800000L;
	static final int WHIP = 4151;
	static final int BOND = 13190;

	@Test
	public void regenerate() throws Exception
	{
		Assume.assumeTrue("set REGENERATE_FLIP_FIXTURES=1 to rewrite the fixtures",
			"1".equals(System.getenv("REGENERATE_FLIP_FIXTURES")));
		File file = build();
		Gson gson = new GsonBuilder().setPrettyPrinting().serializeNulls().disableHtmlEscaping().create();
		Path out = Paths.get("src/test/resources/flip-fixtures.json");
		Files.createDirectories(out.getParent());
		Files.write(out, (gson.toJson(file) + "\n").getBytes(StandardCharsets.UTF_8));
	}

	static File build()
	{
		File file = new File();
		file.taxPolicy.put("geTaxStartEpochSeconds", Constants.GE_TAX_START);
		file.taxPolicy.put("geTaxIncreasedEpochSeconds", Constants.GE_TAX_INCREASED);
		file.taxPolicy.put("oldRatePercent", 1);
		file.taxPolicy.put("oldCapFromUnitPrice", Constants.OLD_MAX_PRICE_FOR_GE_TAX);
		file.taxPolicy.put("ratePercent", 2);
		file.taxPolicy.put("capFromUnitPrice", Constants.MAX_PRICE_FOR_GE_TAX);
		file.taxPolicy.put("capPerUnit", Constants.GE_TAX_CAP);
		file.taxPolicy.put("exemptItemIds", new TreeSet<>(Constants.TAX_EXEMPT_ITEMS));
		file.taxPolicy.put("exemptFromTaxIncreaseItemIds", new TreeSet<>(Constants.NEW_TAX_EXEMPT_ITEMS));
		if (!Constants.TAX_EXEMPT_ITEMS.contains(BOND))
		{
			throw new IllegalStateException("bond id changed");
		}

		// --- simple buy then sell. tax: unit 120 -> floor(2.4)=2 -> 20
		List<FixtureTrade> simple = list(
			t("simple-b1", "A", WHIP, true, 10, 1000, Trade.COMPLETE, T0, 10),
			t("simple-s1", "A", WHIP, false, 10, 1200, Trade.COMPLETE, T0 + 60_000, 10));
		add(file, "simple buy then sell", simple, "legacy", null);
		add(file, "simple buy then sell", simple, "fifo_v2", null,
			flip("A", WHIP, 10, 1000, 1200, 20, T0, T0 + 60_000, false));

		// --- sell before buy. v2: s1 has no earlier buy -> unmatched (1000 gross). s2 funded by b1:
		// tax unit 210 -> floor(4.2)=4 -> 20; profit 1050-20-750 = 280
		List<FixtureTrade> sellFirst = list(
			t("sf-s1", "A", WHIP, false, 5, 1000, Trade.COMPLETE, T0, 10),
			t("sf-b1", "A", WHIP, true, 5, 750, Trade.COMPLETE, T0 + 1000, 10),
			t("sf-s2", "A", WHIP, false, 5, 1050, Trade.COMPLETE, T0 + 2000, 10));
		add(file, "sell before buy", sellFirst, "legacy", null);
		add(file, "sell before buy", sellFirst, "fifo_v2", null,
			flip("A", WHIP, 5, 750, 1050, 20, T0 + 1000, T0 + 2000, false),
			unmatched("A", WHIP, 5, 1000));

		// --- deterministic batch splitting.
		// s1 (4 units, 1700, unit 425 -> tax 8 ea = 32): b1 all 3 = 1000, b2 units [0,1) of 3 = floor(1100*1/3) = 366
		//   -> buy 1366, profit 1700-32-1366 = 302
		// s2 (2 units, 900, unit 450 -> tax 9 ea = 18): b2 units [1,3) = floor(1100*3/3) - floor(1100*1/3) = 1100-366 = 734
		//   -> profit 900-18-734 = 148
		List<FixtureTrade> split = list(
			t("split-b1", "A", WHIP, true, 3, 1000, Trade.COMPLETE, T0, 10),
			t("split-b2", "A", WHIP, true, 3, 1100, Trade.COMPLETE, T0 + 1000, 10),
			t("split-s1", "A", WHIP, false, 4, 1700, Trade.COMPLETE, T0 + 5000, 10),
			t("split-s2", "A", WHIP, false, 2, 900, Trade.COMPLETE, T0 + 9000, 10));
		add(file, "batch splitting", split, "legacy", null);
		add(file, "batch splitting", split, "fifo_v2", null,
			flip("A", WHIP, 4, 1366, 1700, 32, T0, T0 + 5000, false),
			flip("A", WHIP, 2, 734, 900, 18, T0 + 1000, T0 + 9000, false));

		// --- sell larger than the buys. s1: 5 units 1001, unit floor(200.2)=200 -> tax 4 ea = 20.
		// matched [0,2): gross floor(1001*2/5) = 400, tax floor(20*2/5) = 8, profit 400-8-300 = 92
		// unmatched [2,5): gross 1001-400 = 601
		List<FixtureTrade> partialMatch = list(
			t("pm-b1", "A", WHIP, true, 2, 300, Trade.COMPLETE, T0, 10),
			t("pm-s1", "A", WHIP, false, 5, 1001, Trade.COMPLETE, T0 + 1000, 10));
		add(file, "sell larger than buys", partialMatch, "legacy", null);
		add(file, "sell larger than buys", partialMatch, "fifo_v2", null,
			flip("A", WHIP, 2, 300, 400, 8, T0, T0 + 1000, false),
			unmatched("A", WHIP, 3, 601));

		// --- margin check pair then a bulk flip. mc: buy 105, sell 100 (tax 2) -> -7.
		// bulk: unit 104 -> tax 2 ea = 20, profit 1040-20-1000 = 20
		List<FixtureTrade> margin = list(
			t("mc-b", "A", WHIP, true, 1, 105, Trade.COMPLETE, T0, 1),
			t("mc-s", "A", WHIP, false, 1, 100, Trade.COMPLETE, T0 + 30_000, 2),
			t("mc-b2", "A", WHIP, true, 10, 1000, Trade.COMPLETE, T0 + 60_000, 50),
			t("mc-s2", "A", WHIP, false, 10, 1040, Trade.COMPLETE, T0 + 120_000, 50));
		add(file, "margin check pair then bulk", margin, "legacy", null);
		add(file, "margin check pair then bulk", margin, "fifo_v2", null,
			flip("A", WHIP, 1, 105, 100, 2, T0, T0 + 30_000, true),
			flip("A", WHIP, 10, 1000, 1040, 20, T0 + 60_000, T0 + 120_000, false));

		// --- margin checks more than 60s apart are not paired; they go back to the fifo pool
		List<FixtureTrade> unpaired = list(
			t("up-b", "A", WHIP, true, 1, 105, Trade.COMPLETE, T0, 1),
			t("up-s", "A", WHIP, false, 1, 100, Trade.COMPLETE, T0 + 120_000, 1));
		add(file, "unpaired margin checks", unpaired, "legacy", null);
		add(file, "unpaired margin checks", unpaired, "fifo_v2", null,
			flip("A", WHIP, 1, 105, 100, 2, T0, T0 + 120_000, false));

		// --- accounts are never matched with each other
		List<FixtureTrade> accounts = list(
			t("acc-b", "111", WHIP, true, 5, 500, Trade.COMPLETE, T0, 10),
			t("acc-s", "222", WHIP, false, 5, 600, Trade.COMPLETE, T0 + 1000, 10));
		add(file, "accounts are separate", accounts, "legacy", null);
		add(file, "accounts are separate", accounts, "fifo_v2", null,
			unmatched("222", WHIP, 5, 600));

		// --- excluded and deleted trades are skipped. s1 unit 140 -> tax 2 ea = 10, funded by b2: 700-10-600 = 90
		List<FixtureTrade> skipped = list(
			t("sk-b1", "A", WHIP, true, 5, 500, Trade.COMPLETE, T0, 10).excluded(),
			t("sk-b2", "A", WHIP, true, 5, 600, Trade.COMPLETE, T0 + 1000, 10),
			t("sk-b3", "A", WHIP, true, 5, 400, Trade.COMPLETE, T0 + 1500, 10).deleted(),
			t("sk-s1", "A", WHIP, false, 5, 700, Trade.COMPLETE, T0 + 2000, 10));
		add(file, "excluded and deleted are skipped", skipped, "legacy", null);
		add(file, "excluded and deleted are skipped", skipped, "fifo_v2", null,
			flip("A", WHIP, 5, 600, 700, 10, T0 + 1000, T0 + 2000, false));

		// --- 1% era with its 5M cap from 500M. s1: unit 700M >= 500M -> 5M -> profit 95M.
		// s2: unit 1499 -> floor(14.99) = 14 ea = 28 -> profit 2998-28-2000 = 970
		List<FixtureTrade> oldTax = list(
			t("ot-b1", "A", WHIP, true, 1, 600_000_000, Trade.COMPLETE, T_OLD_TAX, 100),
			t("ot-s1", "A", WHIP, false, 1, 700_000_000, Trade.COMPLETE, T_OLD_TAX + 60_000, 100),
			t("ot-b2", "A", WHIP, true, 2, 2000, Trade.COMPLETE, T_OLD_TAX + 120_000, 100),
			t("ot-s2", "A", WHIP, false, 2, 2998, Trade.COMPLETE, T_OLD_TAX + 180_000, 100));
		add(file, "old tax rate and cap", oldTax, "legacy", null);
		add(file, "old tax rate and cap", oldTax, "fifo_v2", null,
			flip("A", WHIP, 1, 600_000_000, 700_000_000, 5_000_000, T_OLD_TAX, T_OLD_TAX + 60_000, false),
			flip("A", WHIP, 2, 2000, 2998, 28, T_OLD_TAX + 120_000, T_OLD_TAX + 180_000, false));

		// --- 2% era cap from 250M: unit 260M -> 5M. profit 260M-5M-300M = -45M
		List<FixtureTrade> cap = list(
			t("cap-b", "A", WHIP, true, 1, 300_000_000, Trade.COMPLETE, T0, 100),
			t("cap-s", "A", WHIP, false, 1, 260_000_000, Trade.COMPLETE, T0 + 60_000, 100));
		add(file, "tax cap", cap, "legacy", null);
		add(file, "tax cap", cap, "fifo_v2", null,
			flip("A", WHIP, 1, 300_000_000, 260_000_000, 5_000_000, T0, T0 + 60_000, false));

		// --- before the GE tax existed
		List<FixtureTrade> noTax = list(
			t("nt-b", "A", WHIP, true, 3, 30, Trade.COMPLETE, T_NO_TAX, 10),
			t("nt-s", "A", WHIP, false, 3, 45, Trade.COMPLETE, T_NO_TAX + 60_000, 10));
		add(file, "before tax", noTax, "legacy", null);
		add(file, "before tax", noTax, "fifo_v2", null,
			flip("A", WHIP, 3, 30, 45, 0, T_NO_TAX, T_NO_TAX + 60_000, false));

		// --- tax exempt item (old bond)
		List<FixtureTrade> exempt = list(
			t("ex-b", "A", BOND, true, 1, 10_000_000, Trade.COMPLETE, T0, 100),
			t("ex-s", "A", BOND, false, 1, 11_000_000, Trade.COMPLETE, T0 + 60_000, 100));
		add(file, "tax exempt item", exempt, "legacy", null);
		add(file, "tax exempt item", exempt, "fifo_v2", null,
			flip("A", BOND, 1, 10_000_000, 11_000_000, 0, T0, T0 + 60_000, false));

		// --- active (partially filled) sell and cancelled buy. Active sell: 4 of b1's 10 = floor(1000*4/10) = 400,
		// unit 120 -> tax 2 ea = 8, profit 480-8-400 = 72. Cancelled buy: 3 units 297; sell unit 110 -> tax 6,
		// profit 330-6-297 = 27
		List<FixtureTrade> partial = list(
			t("pa-b1", "A", WHIP, true, 10, 1000, Trade.COMPLETE, T0, 10),
			t("pa-s1", "A", WHIP, false, 4, 480, Trade.ACTIVE, T0 + 1000, 10),
			t("pa-b2", "B", WHIP, true, 3, 297, Trade.CANCELLED, T0, 10),
			t("pa-s2", "B", WHIP, false, 3, 330, Trade.COMPLETE, T0 + 1000, 10));
		add(file, "active and cancelled trades", partial, "legacy", null);
		add(file, "active and cancelled trades", partial, "fifo_v2", null,
			flip("A", WHIP, 4, 400, 480, 8, T0, T0 + 1000, false),
			flip("B", WHIP, 3, 297, 330, 6, T0, T0 + 1000, false));

		// --- a buy and a sell at the same instant: the buy counts as earlier (the ids would order it last).
		// unit 130 -> tax 2 ea = 4, profit 260-4-200 = 56
		List<FixtureTrade> sameTime = list(
			t("st-z-buy", "A", WHIP, true, 2, 200, Trade.COMPLETE, T0, 10),
			t("st-a-sell", "A", WHIP, false, 2, 260, Trade.COMPLETE, T0, 10));
		add(file, "buy and sell at the same instant", sameTime, "legacy", null);
		add(file, "buy and sell at the same instant", sameTime, "fifo_v2", null,
			flip("A", WHIP, 2, 200, 260, 4, T0, T0, false));

		// --- hybrid: legacy before the cutover, v2 after; v2 replays the pre-cutover trades.
		// legacy on [b1, s1]: 500 / 600 (unit 120 -> tax 10) -> 90, opened by b1.
		// v2 replay: s1 consumed b1 before the cutover, so s2 (after it) has no lot -> unmatched 650.
		long cutover = T0 + 100_000;
		List<FixtureTrade> hybrid = list(
			t("hy-b1", "A", WHIP, true, 5, 500, Trade.COMPLETE, T0, 10),
			t("hy-s1", "A", WHIP, false, 5, 600, Trade.COMPLETE, T0 + 10_000, 10),
			t("hy-s2", "A", WHIP, false, 5, 650, Trade.COMPLETE, T0 + 200_000, 10),
			t("hy-b2", "A", WHIP, true, 5, 550, Trade.COMPLETE, T0 + 300_000, 10));
		add(file, "hybrid replays v2 before the cutover", hybrid, "hybrid", cutover,
			legacyFlip("A", WHIP, 5, 500, 600, 10, T0, T0 + 10_000),
			unmatched("A", WHIP, 5, 650));
		add(file, "hybrid replays v2 before the cutover", hybrid, "legacy", null);
		add(file, "hybrid replays v2 before the cutover", hybrid, "fifo_v2", null,
			flip("A", WHIP, 5, 500, 600, 10, T0, T0 + 10_000, false),
			unmatched("A", WHIP, 5, 650));

		// --- hybrid where legacy funded a pre-cutover sell with a later buy: v2 still has that buy as an open lot
		// at the cutover, so it funds the post-cutover sell too (documented: the buy cost appears in both segments).
		// legacy [s1, b1]: 750 / 1000, tax 20 -> 230. v2: s2 funded by b1: 750 / 1050, tax 20 -> 280.
		List<FixtureTrade> hybridOverlap = list(
			t("ho-s1", "A", WHIP, false, 5, 1000, Trade.COMPLETE, T0, 10),
			t("ho-b1", "A", WHIP, true, 5, 750, Trade.COMPLETE, T0 + 1000, 10),
			t("ho-s2", "A", WHIP, false, 5, 1050, Trade.COMPLETE, T0 + 200_000, 10));
		add(file, "hybrid with a legacy look-ahead buy", hybridOverlap, "hybrid", cutover,
			legacyFlip("A", WHIP, 5, 750, 1000, 20, T0 + 1000, T0),
			flip("A", WHIP, 5, 750, 1050, 20, T0 + 1000, T0 + 200_000, false));

		// --- hybrid with a margin check after the cutover
		List<FixtureTrade> hybridMargin = list(
			t("hm-b0", "A", WHIP, true, 10, 1000, Trade.COMPLETE, T0, 50),
			t("hm-b", "A", WHIP, true, 1, 105, Trade.COMPLETE, T0 + 150_000, 1),
			t("hm-s", "A", WHIP, false, 1, 100, Trade.COMPLETE, T0 + 160_000, 1),
			t("hm-s0", "A", WHIP, false, 10, 1040, Trade.COMPLETE, T0 + 200_000, 50));
		add(file, "hybrid margin check after the cutover", hybridMargin, "hybrid", cutover,
			flip("A", WHIP, 1, 105, 100, 2, T0 + 150_000, T0 + 160_000, true),
			flip("A", WHIP, 10, 1000, 1040, 20, T0, T0 + 200_000, false));

		verify(file);
		return file;
	}

	/** Fills legacy expectations from the legacy code and checks the hand-written v2/hybrid ones. */
	private static void verify(File file)
	{
		for (Case c : file.cases)
		{
			FlipReport actual = FlipFixturesTest.run(c);
			if ("legacy".equals(c.algorithm))
			{
				c.expected.flips = FlipFixturesTest.canonicalFlips(actual.getFlips());
				c.expected.unmatched = FlipFixturesTest.canonicalUnmatched(actual.getUnmatched());
			}
			else
			{
				c.expected.flips = FlipFixturesTest.canonicalFlips(c.expected.flips);
				c.expected.unmatched = FlipFixturesTest.canonicalUnmatched(c.expected.unmatched);
				FlipFixturesTest.assertMatches(c, actual);
			}
		}
	}

	private static void add(File file, String name, List<FixtureTrade> trades, String algorithm, Long cutover, Object... expected)
	{
		Case c = new Case();
		c.name = name + " (" + algorithm + ")";
		c.algorithm = algorithm;
		c.hybridCutoverAt = cutover;
		c.trades = trades;
		for (Object e : expected)
		{
			if (e instanceof ComputedFlip)
			{
				c.expected.flips.add((ComputedFlip) e);
			}
			else
			{
				c.expected.unmatched.add((UnmatchedSale) e);
			}
		}
		file.cases.add(c);
	}

	private static List<FixtureTrade> list(T... trades)
	{
		return Arrays.stream(trades).map(t -> t.trade).collect(Collectors.toCollection(ArrayList::new));
	}

	static final class T
	{
		final FixtureTrade trade;

		T(FixtureTrade trade)
		{
			this.trade = trade;
		}

		T excluded()
		{
			trade.excluded = true;
			return this;
		}

		T deleted()
		{
			trade.deleted = true;
			return this;
		}
	}

	private static T t(String id, String account, int item, boolean buy, long qty, long spent, String state, long at, Integer ticks)
	{
		return new T(new FixtureTrade(id, account, item, buy, qty, spent, state, at - 5000, at, ticks, false, false));
	}

	private static ComputedFlip flip(String account, int item, long qty, long buy, long sell, long tax, long opened, long closed, boolean margin)
	{
		return new ComputedFlip(account, item, qty, buy, sell, tax, sell - tax - buy, opened, closed, margin);
	}

	private static ComputedFlip legacyFlip(String account, int item, long qty, long buy, long sell, long tax, long opened, long closed)
	{
		return new ComputedFlip(account, item, qty, buy, sell, tax, sell - tax - buy, opened, closed, false);
	}

	private static UnmatchedSale unmatched(String account, int item, long qty, long revenue)
	{
		return new UnmatchedSale(account, item, qty, revenue, 0);
	}
}
