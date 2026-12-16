package com.flippingutilities.v2.data;

import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.FlippingItem;
import com.flippingutilities.utilities.TimeRange;
import com.flippingutilities.v2.fixtures.V1FuzzGenerator;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.StringReader;
import java.io.StringWriter;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.runelite.http.api.RuneLiteAPI;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class DataExportsTest
{
	private static final String RSN = "Zezima";
	private static final String HASH = "1234567890123456789";

	/** A 1.x file with an account hash, a name in fB and a note on one offer. */
	private static String accountFile()
	{
		V1FuzzGenerator.Result r = V1FuzzGenerator.generate(3, 60);
		JsonObject file = new JsonParser().parse(r.json).getAsJsonObject();
		file.addProperty("accountId", HASH);
		JsonObject sync = new JsonObject();
		sync.add("d", new com.google.gson.JsonArray());
		file.add("sync", sync);
		JsonObject firstItem = file.getAsJsonArray("trades").get(0).getAsJsonObject();
		firstItem.addProperty("fB", RSN);
		firstItem.getAsJsonObject("h").getAsJsonArray("sO").get(0).getAsJsonObject().addProperty("n", "sold to " + RSN + "'s friend");
		return file.toString().replace(r.accountName, RSN);
	}

	@Test
	public void anonymisedExportHasNoNamesNorAccountHash() throws Exception
	{
		String raw = accountFile();
		assertTrue(raw.contains(RSN));
		StringWriter out = new StringWriter();
		AnonymisedHistoryExport.Summary s = AnonymisedHistoryExport.write(
			Arrays.asList(() -> new StringReader(raw), () -> new StringReader(raw)), "2.0.0-beta.1", 1765800000000L, out);

		String jsonl = out.toString();
		assertFalse("no account name", jsonl.contains(RSN));
		assertFalse("no account hash", jsonl.contains(HASH));
		assertEquals(2, s.accounts);
		assertEquals(0, s.failedAccounts);

		String[] lines = jsonl.split("\n");
		JsonObject header = new JsonParser().parse(lines[0]).getAsJsonObject();
		assertEquals(AnonymisedHistoryExport.KIND, header.get("kind").getAsString());
		assertEquals(2, header.get("accounts").getAsInt());
		List<String> ids = new ArrayList<>();
		long items = 0;
		for (int i = 1; i < lines.length; i++)
		{
			JsonObject line = new JsonParser().parse(lines[i]).getAsJsonObject();
			if (line.get("kind").getAsString().equals("account"))
			{
				ids.add(line.get("accountId").getAsString());
				assertFalse(line.getAsJsonObject("fields").has("sync"));
			}
			else
			{
				items++;
				assertFalse(line.getAsJsonObject("item").has("fB"));
			}
		}
		assertEquals(s.items, items);
		assertEquals(2, ids.size());
		assertNotEquals("each account gets its own random id", ids.get(0), ids.get(1));
	}

	/** The export keeps the file as written: offers, prices and both time encodings survive and still load. */
	@Test
	public void anonymisedExportKeepsTheHistory() throws Exception
	{
		V1FuzzGenerator.Result r = V1FuzzGenerator.generate(11, 80);
		StringWriter out = new StringWriter();
		AnonymisedHistoryExport.write(Collections.singletonList(() -> new StringReader(r.json)), "x", 0, out);

		int offers = 0;
		for (String line : out.toString().split("\n"))
		{
			JsonObject o = new JsonParser().parse(line).getAsJsonObject();
			if (o.get("kind").getAsString().equals("item"))
			{
				FlippingItem item = RuneLiteAPI.GSON.fromJson(o.get("item"), FlippingItem.class);
				item.hydrate(item.getTotalGELimit());
				offers += item.getHistory().getCompressedOfferEvents().size();
			}
		}
		assertEquals(r.offers, offers);
		assertTrue("seconds/nanos times kept as written", out.toString().contains("\"seconds\""));
	}

	@Test
	public void unreadableAccountIsSkippedNotFatal() throws Exception
	{
		StringWriter out = new StringWriter();
		AnonymisedHistoryExport.Summary s = AnonymisedHistoryExport.write(
			Arrays.asList(() -> new StringReader("{not json"), () -> new StringReader(V1FuzzGenerator.generate(1, 10).json)),
			"x", 0, out);
		assertEquals(1, s.accounts);
		assertEquals(1, s.failedAccounts);
	}

	@Test
	public void csvTradesAndFlips() throws Exception
	{
		AccountData data = RuneLiteAPI.GSON.fromJson(V1FuzzGenerator.generate(5, 40).json, AccountData.class);
		for (FlippingItem item : data.getTrades())
		{
			item.hydrate(item.getTotalGELimit());
		}
		Map<String, List<FlippingItem>> accounts = new LinkedHashMap<>();
		accounts.put("Main, the \"best\"", data.getTrades());
		accounts.put("Other", Collections.emptyList());
		V1HistoryCsv csv = new V1HistoryCsv(() -> accounts);

		StringWriter trades = new StringWriter();
		int rows = csv.write(HistoryCsv.Kind.TRADES, null, TimeRange.ALL, trades);
		String[] lines = trades.toString().split("\r\n");
		assertEquals("time_utc,account,item_id,item,side,state,quantity,price_each,total_gp,trade_id", lines[0]);
		assertEquals(rows + 1, lines.length);
		assertTrue(rows > 50);
		assertTrue("quoted per RFC 4180", lines[1].contains("\"Main, the \"\"best\"\"\""));
		assertTrue("sorted by time", lines[1].compareTo(lines[lines.length - 1]) <= 0);

		StringWriter none = new StringWriter();
		assertEquals(0, csv.write(HistoryCsv.Kind.TRADES, "Other", TimeRange.ALL, none));

		StringWriter flips = new StringWriter();
		assertTrue(csv.write(HistoryCsv.Kind.TRANSACTIONS, null, TimeRange.ALL, flips) > 0);
		assertTrue(flips.toString().startsWith("time_utc,account,item_id,item,quantity,buy_each,sell_each_after_tax"));

		assertNull(csv.unavailableReason(HistoryCsv.Kind.TRADES));
		assertTrue(csv.unavailableReason(HistoryCsv.Kind.FILLS) != null);
	}

	@Test
	public void csvFieldsAreSafeInSpreadsheets()
	{
		assertEquals("'=HYPERLINK(1)", HistoryCsv.field("=HYPERLINK(1)"));
		assertEquals("-5", HistoryCsv.field(-5L));
		assertEquals("\" padded \"", HistoryCsv.field(" padded "));
		assertEquals("", HistoryCsv.field(null));
	}

	@Test
	public void calendarPeriods()
	{
		ZoneId zone = ZoneId.of("America/Toronto");
		Instant now = Instant.parse("2026-12-16T03:30:00Z"); // 22:30 on Tue 15 Dec in Toronto
		assertEquals(Instant.parse("2026-12-15T05:00:00Z"), DataPeriod.TODAY.range(now, zone).getFrom());
		assertEquals(Instant.parse("2026-12-14T05:00:00Z"), DataPeriod.THIS_WEEK.range(now, zone).getFrom());
		assertEquals(Instant.parse("2026-12-01T05:00:00Z"), DataPeriod.THIS_MONTH.range(now, zone).getFrom());
		assertEquals(Instant.parse("2026-01-01T05:00:00Z"), DataPeriod.THIS_YEAR.range(now, zone).getFrom());
		TimeRange last = DataPeriod.LAST_YEAR.range(now, zone);
		assertTrue(last.contains(Instant.parse("2025-12-31T23:00:00Z")));
		assertFalse(last.contains(Instant.parse("2026-01-01T05:00:00Z")));
		assertEquals(TimeRange.ALL, DataPeriod.ALL_TIME.range(now, zone));
	}
}
