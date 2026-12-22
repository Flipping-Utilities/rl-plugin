package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.RecordCodec;
import com.flippingutilities.v2.model.RecordFormatException;
import com.flippingutilities.v2.model.RecordGen;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.V2Fixtures;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import org.junit.Test;

/** {@link FastLines} never says anything else than the general decoder: same result, or null (not a fast line). */
public class FastLinesTest
{
	private static final List<Class<?>> FAST = Arrays.asList(TradeRecord.class, FillRecord.class, TransactionRecord.class,
		DecisionRecord.class);

	/** @return whether the line took the fast way */
	private static boolean compare(String line)
	{
		JournalLines.Decoded general;
		try
		{
			general = JournalLines.decodeGeneral(line, 42);
		}
		catch (RecordFormatException e)
		{
			assertNull("the general decoder refuses this line (" + e.getMessage() + "): " + line, FastLines.decode(line));
			return false;
		}
		JournalLines.Decoded fast = FastLines.decode(line);
		if (fast == null)
		{
			return false;
		}
		assertEquals(line, general.record, fast.record);
		assertEquals(line, general.arrivedAt, fast.arrivedAt);
		assertArrayEquals(line, general.items, fast.items);
		assertEquals(line, general.remote, fast.remote);
		return true;
	}

	@Test
	public void everyFixtureRecordDecodesTheSame() throws Exception
	{
		int[] n = new int[2];
		for (Path p : V2Fixtures.files())
		{
			records(V2Fixtures.load(p), o ->
			{
				n[0]++;
				if (compare(o.toString()))
				{
					n[1]++;
				}
			});
		}
		assertTrue(n[1] + " fast lines of " + n[0], n[0] > 200 && n[1] > n[0] / 2);
	}

	private static void records(JsonElement e, java.util.function.Consumer<JsonObject> sink)
	{
		if (e.isJsonObject())
		{
			if (e.getAsJsonObject().has("k"))
			{
				sink.accept(e.getAsJsonObject());
			}
			for (Map.Entry<String, JsonElement> c : e.getAsJsonObject().entrySet())
			{
				records(c.getValue(), sink);
			}
		}
		else if (e.isJsonArray())
		{
			e.getAsJsonArray().forEach(c -> records(c, sink));
		}
	}

	/**
	 * A field added to one of these records must be added to {@link FastLines} too (or listed here as rare enough for the
	 * general decoder): otherwise every line having it silently takes the slow way.
	 */
	@Test
	public void theFastDecoderKnowsEveryField()
	{
		for (Class<?> c : FAST)
		{
			for (int variant = 0; variant < 2; variant++)
			{
				LedgerRecord r = RecordGen.full(variant).without("DecisionRecord.rule", "TradeRecord.extra", "FillRecord.extra",
					"TransactionRecord.extra", "DecisionRecord.extra").build(c);
				String line = JournalLines.encode(r, 77, new int[]{5, 3, 5}, true);
				JournalLines.Decoded d = FastLines.decode(line);
				assertNotNull(c.getSimpleName() + ": FastLines doesn't know a key of " + line, d);
				assertEquals(r, d.record);
				assertEquals(77, d.arrivedAt);
				assertArrayEquals(new int[]{3, 5}, d.items);
				assertTrue(d.remote);
				assertTrue(compare(line));
			}
		}
	}

	@Test
	public void randomRecordsDecodeTheSame()
	{
		Random random = new Random(20261222);
		RecordGen gen = RecordGen.random(random);
		int fast = 0;
		int n = 20_000;
		for (int i = 0; i < n; i++)
		{
			fast += compare(randomLine(gen, random, FAST.get(i % FAST.size()))) ? 1 : 0;
		}
		assertTrue(fast + " fast lines of " + n, fast > n / 4);
	}

	/** A converted 1.x history: half of a normal user's lines carry the converter's {@code est} mark. */
	@Test
	public void anEstimatedLineIsFast()
	{
		assertTrue(compare("{\"k\":\"f\",\"t\":\"a\",\"s\":0,\"it\":4,\"b\":true,\"q\":3,\"sp\":2,\"a0\":5,\"ql\":\"legacy\",\"est\":1}"));
	}

	private static String randomLine(RecordGen gen, Random random, Class<?> c)
	{
		LedgerRecord r = gen.build(c);
		int[] items = random.nextInt(3) == 0 ? new int[]{random.nextInt(5), random.nextInt(5)} : null;
		// arrivals are only written when they differ from the record's own time
		return JournalLines.encode(r, 1_768_003_200_000L + random.nextInt(1000), items, random.nextInt(4) == 0);
	}

	/** One or a few characters removed, added, replaced, doubled or cut off. */
	@Test
	public void damagedLinesDecodeTheSame()
	{
		Random random = new Random(7);
		RecordGen gen = RecordGen.random(random).without("DecisionRecord.rule");
		String alphabet = "{}[]:,\"\\ 0123456789-+.eEtrufalsn@kiacxd\u00e9\u0000\t";
		for (int i = 0; i < 60_000; i++)
		{
			StringBuilder b = new StringBuilder(randomLine(gen, random, FAST.get(i % FAST.size())));
			for (int k = 1 + random.nextInt(2); k > 0 && b.length() > 0; k--)
			{
				int at = random.nextInt(b.length());
				char c = alphabet.charAt(random.nextInt(alphabet.length()));
				switch (random.nextInt(5))
				{
					case 0:
						b.deleteCharAt(at);
						break;
					case 1:
						b.insert(at, c);
						break;
					case 2:
						b.setCharAt(at, c);
						break;
					case 3:
						b.insert(at, b.substring(at, Math.min(b.length(), at + 1 + random.nextInt(12))));
						break;
					default:
						b.setLength(at);
				}
			}
			compare(b.toString());
		}
	}

	@Test
	public void unusualLinesAreLeftToTheGeneralDecoder()
	{
		String fill = "{\"k\":\"f\",\"t\":\"a\",\"s\":0,\"it\":4,\"b\":true,\"q\":1,\"sp\":2,\"a0\":5,\"ql\":\"live\"}";
		assertTrue(compare(fill));
		List<String> unusual = new ArrayList<>(Arrays.asList(
			fill.replace("\"q\":1", "\"q\":1,\"q\":3"), // the last value counts
			fill.replace("\"q\":1", "\"q\": 1"),
			fill.replace("\"q\":1", "\"q\":\"1\""),
			fill.replace("\"q\":1", "\"q\":1.5"),
			fill.replace("\"q\":1", "\"q\":null"),
			fill.replace("\"q\":1", "\"q\":9223372036854775807"),
			fill.replace("\"q\":1", "\"q\":1,\"new\":[1]"),
			fill.replace("\"q\":1,", "\"q\":1,,"),
			fill.replace("\"q\":1,", "\"q\":1"),
			fill.replace("\"t\":\"a\"", "\"t\":\"\\u0061\""),
			fill.replace("}", ",}"),
			fill + "}",
			fill + " ",
			fill.replace("\"live\"", "\"later\""),
			"", "{", "{}", "null", "[]", "{\"k\":\"f\"", "{\"k\":\"f\"}", "{\"k\":\"zz\",\"q\":1}", "{\"q\":1,\"k\":\"f\"}"));
		for (String line : unusual)
		{
			assertNull(line, FastLines.decode(line));
			compare(line);
		}
	}

	/** Out-of-range numbers are bad lines, not a failed read. */
	@Test(expected = RecordFormatException.class)
	public void anItemIdTooLargeIsABadLine()
	{
		RecordCodec.decode("{\"k\":\"f\",\"t\":\"a\",\"s\":0,\"it\":99999999999,\"b\":true,\"q\":1,\"sp\":2,\"a0\":5,\"ql\":\"live\"}");
	}
}
