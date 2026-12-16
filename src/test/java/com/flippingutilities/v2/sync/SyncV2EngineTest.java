package com.flippingutilities.v2.sync;

import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class SyncV2EngineTest
{
	private final AtomicLong clock = new AtomicLong(1_767_225_600_000L);

	private static final class Host implements SyncV2Host
	{
		long cursor;
		String account;

		@Override
		public String game()
		{
			return "osrs";
		}

		@Override
		public String account()
		{
			return account;
		}

		@Override
		public String deviceId()
		{
			return "pc";
		}

		@Override
		public boolean enabled()
		{
			return true;
		}

		@Override
		public long loadCursor(String game)
		{
			return cursor;
		}

		@Override
		public void saveCursor(String game, long value)
		{
			cursor = value;
		}
	}

	/** A transport answering a fixed hello and empty pages, or failing. */
	private static class Stub implements SyncTransport
	{
		int protocol = 2;
		long serverCursor;
		IOException failure;
		int calls;

		@Override
		public SyncWire.Hello hello(Long since) throws IOException
		{
			calls++;
			if (failure != null)
			{
				throw failure;
			}
			return SyncWire.Hello.builder().protocol(protocol).maxPushRecords(100).maxPull(100).leaseRenewMs(30_000)
				.leaseTtlMs(120_000).cursor(serverCursor).resync(since != null && since > serverCursor).build();
		}

		@Override
		public SyncWire.Lease lease(String game, String accountId, String deviceId, boolean release)
		{
			return SyncWire.Lease.builder().accountId(accountId).held(true).epoch(1).expiresAt(Long.MAX_VALUE).build();
		}

		@Override
		public SyncWire.PushResponse push(String game, String deviceId, long since, List<SyncLedger.Outgoing> records)
		{
			List<SyncResult> results = new java.util.ArrayList<>();
			for (SyncLedger.Outgoing o : records)
			{
				results.add(SyncResult.ok(o.getRecord().kind(), "?", ++serverCursor));
			}
			return SyncWire.PushResponse.builder().results(results).cursor(serverCursor).build();
		}

		@Override
		public SyncWire.PullPage pull(String game, long since, int limit)
		{
			return SyncWire.PullPage.builder().cursor(since).build();
		}
	}

	@Test
	public void resyncResendsEverythingFromZero()
	{
		Host host = new Host();
		host.cursor = 500;
		Stub stub = new Stub();
		stub.serverCursor = 10;
		MiniLedger ledger = new MiniLedger("pc");
		SyncV2Engine engine = new SyncV2Engine(stub, ledger, host, clock::get, new Random(1));
		ledger.trade("1", "t1", true, 4151, 1, 100, clock.get(), clock.get());
		ledger.acknowledged(ledger.pending(10), Collections.nCopies(2, SyncResult.ok("t", "t1", 1)));
		assertEquals(0, ledger.pending(10).size());

		Stub counting = stub;
		long before = counting.serverCursor;
		engine.tick();
		assertEquals(0, host.cursor);
		assertEquals("everything sent again", before + 2, counting.serverCursor);
		assertEquals(0, ledger.pending(10).size());
	}

	@Test
	public void refusesAnotherProtocol()
	{
		Stub stub = new Stub();
		stub.protocol = 3;
		SyncV2Engine engine = new SyncV2Engine(stub, new MiniLedger("pc"), new Host(), clock::get, new Random(1));
		assertEquals(SyncV2Status.State.INCOMPATIBLE, engine.tick().getState());
		engine.requestSync();
		engine.tick();
		assertEquals("no retry before an hour", 1, stub.calls);
	}

	@Test
	public void backsOffExponentiallyWhileOffline()
	{
		Stub stub = new Stub();
		stub.failure = new IOException("down");
		SyncV2Engine engine = new SyncV2Engine(stub, new MiniLedger("pc"), new Host(), clock::get, new Random(1));
		long previous = 0;
		for (int i = 0; i < 8; i++)
		{
			SyncV2Status s = engine.tick();
			assertEquals(SyncV2Status.State.OFFLINE, s.getState());
			long wait = s.getNextAttemptAt() - clock.get();
			assertTrue("backoff grows: " + wait, wait >= previous || wait >= SyncV2Engine.MAX_BACKOFF_MS);
			assertTrue(wait <= SyncV2Engine.MAX_BACKOFF_MS * 1.2 + 1);
			previous = Math.min(wait, SyncV2Engine.MAX_BACKOFF_MS);
			engine.tick();
			assertEquals("no call while backing off", i + 1, stub.calls);
			clock.addAndGet(wait);
		}
		stub.failure = null;
		assertEquals(SyncV2Status.State.SYNCED, engine.tick().getState());
	}

	@Test
	public void encodesTheAccountAndParsesErrors()
	{
		FillRecord f = FillRecord.builder().tradeId("t1").seq(0).itemId(4151).buy(true).qty(2).spent(9_007_199_254_740_993L)
			.atMin(1).atMax(1).quality(Quality.LIVE).build();
		JsonObject json = HttpSyncTransport.encode(new SyncLedger.Outgoing("42", f, 1));
		assertEquals("42", json.get("ac").getAsString());
		assertEquals("9007199254740993", json.get("sp").getAsString());
		TradeRecord t = TradeRecord.builder().id("t1").account("7").itemId(1).buy(true).totalQty(1).filledQty(1).spent(1)
			.state(TradeState.COMPLETE).createdAt(1).updatedAt(1).build();
		assertEquals("an explicit account wins", "7",
			HttpSyncTransport.encode(new SyncLedger.Outgoing("42", t, 1)).get("ac").getAsString());

		SyncException e = HttpSyncTransport.error(429, "{\"error\":{\"code\":\"RATE_LIMITED\",\"message\":\"slow\"}}", "12");
		assertEquals("RATE_LIMITED", e.getCode());
		assertEquals(12, e.getRetryAfterSeconds());
		assertTrue(e.isRetryable());
		SyncException html = HttpSyncTransport.error(502, "<html>bad gateway</html>", null);
		assertEquals("HTTP_502", html.getCode());
		assertTrue(html.isRetryable());
		assertFalse(HttpSyncTransport.error(400, "{}", null).isRetryable());
	}

	@Test
	public void gzipRoundTrips() throws IOException
	{
		byte[] text = new String(new char[20_000]).replace('\0', 'a').getBytes();
		byte[] gz = HttpSyncTransport.gzip(text);
		assertTrue(gz.length < text.length / 10);
		java.util.zip.GZIPInputStream in = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(gz));
		java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
		byte[] buf = new byte[4096];
		for (int n; (n = in.read(buf)) > 0; )
		{
			out.write(buf, 0, n);
		}
		assertEquals(text.length, out.size());
	}
}
