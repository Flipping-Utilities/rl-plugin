package com.flippingutilities.v2.model;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import org.junit.Test;

public class RecordCodecTest
{
	@Test
	public void everySampleRoundTripsExactly()
	{
		for (LedgerRecord r : Samples.all())
		{
			String line = RecordCodec.encode(r);
			assertTrue(line, line.startsWith("{\"k\":\"" + r.kind() + "\""));
			assertTrue(line, !line.contains("\n"));
			LedgerRecord back = RecordCodec.decode(line);
			assertEquals(line, r, back);
			assertEquals(line, RecordCodec.encode(back));
		}
	}

	/** The wire format is frozen: these lines must never change for schema 1. */
	/** What {@code extra} says of a trade isn't the name of another field: the line would lose one of the two, or couldn't be read. */
	@Test
	public void aTradeThatWentAndCameBackWithItsFile()
	{
		for (Integer ticks : new Integer[]{null, 12})
		{
			TradeRecord t = Samples.trade().toBuilder().ticksToFirstFill(ticks).deleted(false).build();
			TradeRecord gone = (TradeRecord) RecordCodec.decode(RecordCodec.encode(t.givenBack(1_797_000_000_000L)));
			assertEquals(t.givenBack(1_797_000_000_000L), gone);
			assertTrue(gone.isGivenBack() && !gone.isTaken());
			TradeRecord back = (TradeRecord) RecordCodec.decode(RecordCodec.encode(gone.taken(1_797_000_000_001L)));
			assertTrue(back.isTaken() && !back.isGivenBack() && !back.isDeleted());
			assertEquals(ticks, back.getTicksToFirstFill());
			assertTrue("edited since", !back.toBuilder().modifiedAt(1_797_000_000_002L).build().isTaken());
		}
	}

	@Test
	public void frozenLines()
	{
		assertEquals("{\"k\":\"f\",\"t\":\"7f1c2d3e-0000-4000-8000-000000000001\",\"s\":0,\"ac\":\"1234567890123456789\","
				+ "\"it\":4151,\"b\":true,\"q\":10,\"sp\":14999997,\"a0\":1767225601000,\"a1\":1767225660000,\"ql\":\"live\"}",
			RecordCodec.encode(Samples.fill()));
		assertEquals("{\"k\":\"x\",\"i\":\"tx-1\",\"ac\":\"1234567890123456789\",\"ty\":\"flip\",\"m\":\"v2\","
				+ "\"in\":[[\"f:b1:0\",0,6],[\"f:b2:0\",0,4]],\"out\":[[\"f:s1:0\",0,10]],\"c\":1000,\"pr\":1200,\"tx\":20,"
				+ "\"pf\":180,\"oa\":1767225600000,\"a\":1767225660000,\"pv\":\"fifo@1\",\"cr\":1767225660001}",
			RecordCodec.encode(Samples.flip()));
		assertEquals("{\"k\":\"xv\",\"i\":\"tx-1\",\"a\":1767225600000,\"why\":\"decision\",\"by\":\"d-1\"}",
			RecordCodec.encode(Samples.voidRec()));
	}

	@Test
	public void aLiveFillWithOneInstantOmitsAtMax()
	{
		FillRecord f = Samples.fill().toBuilder().atMax(Samples.fill().getAtMin()).build();
		String line = RecordCodec.encode(f);
		assertTrue(line, !line.contains("a1"));
		assertEquals(f, RecordCodec.decode(line));
	}

	@Test
	public void nullMoneyIsOmittedAndZeroIsKept()
	{
		TransactionRecord open = Samples.awaitingRebuy();
		String line = RecordCodec.encode(open);
		assertTrue(line, !line.contains("\"c\":") && !line.contains("\"pf\":"));
		assertTrue(line, line.contains("\"st\":\"awaiting_rebuy\""));
		TransactionRecord back = (TransactionRecord) RecordCodec.decode(line);
		assertNull(back.getCost());
		assertNull(back.getProfit());

		String closed = RecordCodec.encode(Samples.writeoff(WriteoffMode.CLOSE));
		assertTrue(closed, closed.contains("\"pf\":0") && closed.contains("\"pr\":0"));
	}

	@Test
	public void defaultsAreOmitted()
	{
		String line = RecordCodec.encode(Samples.flip());
		assertTrue(line, !line.contains("\"st\"") && !line.contains("\"pl\"") && !line.contains("\"mk\"")
			&& !line.contains("\"oc\"") && !line.contains("\"rt\""));
		TransactionRecord back = (TransactionRecord) RecordCodec.decode(line);
		assertEquals(TxState.CLOSED, back.getState());
		assertEquals(Pool.FLIP, back.getPool());
	}

	@Test
	public void unknownKeysArePreservedAndWrittenBack()
	{
		String line = "{\"k\":\"m\",\"i\":\"mv-9\",\"it\":2,\"q\":5,\"ty\":\"gift\",\"a\":7,\"future\":{\"x\":[1,2]},\"zz\":\"y\"}";
		MovementRecord m = (MovementRecord) RecordCodec.decode(line);
		assertEquals("{\"future\":{\"x\":[1,2]},\"zz\":\"y\"}", m.getExtra());
		assertEquals(line, RecordCodec.encode(m));
		// a changed record keeps them too
		String edited = RecordCodec.encode(m.toBuilder().note("edited").build());
		assertTrue(edited, edited.contains("\"n\":\"edited\"") && edited.endsWith("\"future\":{\"x\":[1,2]},\"zz\":\"y\"}"));
	}

	@Test
	public void unknownKindsAreKeptVerbatim()
	{
		String line = "{\"k\":\"snap\",\"v\":2,\"what\":\"a newer record\"}";
		LedgerRecord r = RecordCodec.decode(line);
		assertTrue(r instanceof UnknownRecord);
		assertEquals("snap", r.kind());
		assertEquals(line, RecordCodec.encode(r));
	}

	@Test
	public void longsSurviveBeyondDoublePrecision()
	{
		long big = 9_007_199_254_740_993L; // 2^53 + 1
		TradeRecord t = Samples.trade().toBuilder().spent(big).filledQty(1).totalQty(1).build();
		String line = RecordCodec.encode(t);
		assertTrue(line, line.contains("\"sp\":9007199254740993"));
		assertEquals(big, ((TradeRecord) RecordCodec.decode(line)).getSpent());
	}

	@Test
	public void badLinesAreRejectedWithAReason()
	{
		List<String> bad = new ArrayList<>();
		bad.add("{\"k\":\"f\",\"t\":\"a\",\"s\":0,\"it\":1,\"b\":true,\"q\":2,\"sp\":3,\"a0\":4,\"ql\":\"li"); // torn
		bad.add("[1,2]");
		bad.add("{\"i\":\"no-kind\"}");
		bad.add("{\"k\":\"f\",\"t\":\"a\",\"s\":0,\"it\":1,\"b\":true,\"q\":2,\"sp\":3,\"ql\":\"live\"}"); // no a0
		bad.add("{\"k\":\"f\",\"t\":\"a\",\"s\":0,\"it\":1,\"b\":true,\"q\":2.5,\"sp\":3,\"a0\":4,\"ql\":\"live\"}");
		bad.add("{\"k\":\"f\",\"t\":\"a\",\"s\":0,\"it\":1,\"b\":\"yes\",\"q\":2,\"sp\":3,\"a0\":4,\"ql\":\"live\"}");
		bad.add("{\"k\":\"f\",\"t\":\"a\",\"s\":0,\"it\":1,\"b\":true,\"q\":2,\"sp\":3,\"a0\":4,\"ql\":\"psychic\"}");
		bad.add("{\"k\":\"x\",\"i\":\"t\",\"ty\":\"flip\",\"m\":\"v2\",\"in\":[[\"f:a:0\",0]],\"out\":[],\"a\":1}");
		for (String line : bad)
		{
			try
			{
				RecordCodec.decode(line);
				fail("accepted " + line);
			}
			catch (RecordFormatException expected)
			{
				// ok
			}
		}
	}

	@Test
	public void theTypeAdapterPlugsIntoRuneLitesGson()
	{
		Gson gson = new Gson().newBuilder().registerTypeHierarchyAdapter(LedgerRecord.class, RecordCodec.TYPE_ADAPTER)
			.create();
		Payload p = new Payload();
		p.records = new ArrayList<>(Samples.all());
		String json = gson.toJson(p);
		Payload back = gson.fromJson(json, Payload.class);
		assertEquals(p.records, back.records);
		JsonObject tree = gson.fromJson(json, JsonObject.class);
		assertEquals("h", tree.getAsJsonArray("records").get(0).getAsJsonObject().get("k").getAsString());
	}

	static final class Payload
	{
		List<LedgerRecord> records;
	}
}
