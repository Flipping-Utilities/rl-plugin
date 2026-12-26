package com.flippingutilities.v2.sync;

import com.flippingutilities.utilities.HttpHeaders;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** The HTTP transport against canned answers (no network): headers, the hello's shapes, pulls, stop. */
public class HttpSyncTransportTest
{
	private final List<Request> requests = new CopyOnWriteArrayList<>();

	private OkHttpClient client(Function<Request, String> answer)
	{
		return new OkHttpClient.Builder().addInterceptor(chain ->
		{
			Request r = chain.request();
			requests.add(r);
			return new Response.Builder().request(r).protocol(Protocol.HTTP_1_1).code(200).message("OK")
				.body(ResponseBody.create(MediaType.parse("application/json"), answer.apply(r))).build();
		}).build();
	}

	private HttpSyncTransport transport(OkHttpClient http, OkHttpClient stop)
	{
		return new HttpSyncTransport(http, stop, () -> "https://beta.osrs.cloud/", () -> "jwt", "2.0.1");
	}

	@Test
	public void everyRequestSaysWhichPluginAndProtocolsAsk() throws Exception
	{
		HttpSyncTransport t = transport(client(r -> r.url().encodedPath().endsWith("hello")
			? "{\"protocol\":2,\"minClient\":\"2.0.0\",\"lease\":{\"ttlMs\":90000},\"cursor\":5,\"resync\":null}"
			: "{\"records\":[],\"cursor\":5,\"hasMore\":false}"), null);
		SyncWire.Hello h = t.hello(5L);
		t.pull("osrs", 5, 100);
		assertEquals(2, requests.size());
		for (Request r : requests)
		{
			assertEquals("2.0.1", r.header(SyncWire.CLIENT_HEADER));
			assertEquals("2,3", r.header(SyncWire.PROTOCOL_HEADER).replace(" ", ""));
			assertEquals(HttpHeaders.userAgent("2.0.1"), r.header("User-Agent"));
			assertEquals("Bearer jwt", r.header("Authorization"));
		}
		assertFalse("\"resync\": null is no resync", h.isResync());
		assertEquals(90_000, h.getLeaseTtlMs());
		assertEquals("2.0.0", h.getMinClient());
		assertTrue(h.speaks(SyncWire.PROTOCOLS));
	}

	@Test
	public void aHelloListingProtocolsIsReadAsSuch() throws Exception
	{
		HttpSyncTransport t = transport(client(r -> "{\"protocol\":3,\"protocols\":[2,3]}"), null);
		SyncWire.Hello h = t.hello(null);
		assertEquals(java.util.Arrays.asList(2, 3), h.getProtocols());
		assertTrue(h.speaks(SyncWire.PROTOCOLS));
		assertTrue("a site that moved on to 3", SyncWire.Hello.builder().protocol(3).build().speaks(SyncWire.PROTOCOLS));
		assertFalse(SyncWire.Hello.builder().protocol(4).build().speaks(SyncWire.PROTOCOLS));
	}

	@Test
	public void unreadablePulledRecordsAreCountedNotFatal() throws Exception
	{
		String good = com.flippingutilities.v2.model.RecordCodec.toJson(TradeRecord.builder().id("t1").account("1")
			.itemId(4151).buy(true).totalQty(1).filledQty(1).spent(100).state(TradeState.COMPLETE).createdAt(1).updatedAt(1)
			.build()).toString();
		// a known kind in a shape this version can't decode (a newer plugin's)
		String bad = "{\"k\":\"t\",\"i\":\"t2\"}";
		HttpSyncTransport t = transport(client(r -> "{\"records\":[" + good + "," + bad + "],\"cursor\":9,\"hasMore\":true}"), null);
		SyncWire.PullPage p = t.pull("osrs", 3, 100);
		assertEquals(9, p.getCursor());
		assertTrue(p.isHasMore());
		assertEquals(1, p.getUnreadable());
		assertEquals(1, p.getRecords().size());
	}

	@Test
	public void pushResultsKeepTheirIdsAndKinds() throws Exception
	{
		HttpSyncTransport t = transport(client(r -> "{\"results\":[{\"k\":\"t\",\"id\":\"t1\",\"status\":\"ok\",\"rev\":7}],"
			+ "\"sideVoids\":[{\"i\":\"x\"}],\"cursor\":7}"), null);
		TradeRecord trade = TradeRecord.builder().id("t1").account("1").itemId(1).buy(true).totalQty(1).filledQty(1).spent(1)
			.state(TradeState.COMPLETE).createdAt(1).updatedAt(1).build();
		SyncWire.PushResponse r = t.push("osrs", "pc", 0, 7L, Collections.singletonList(new SyncLedger.Outgoing("1", trade, 1)));
		assertEquals(SyncResult.ok("t", "t1", 7), r.getResults().get(0));
		assertEquals("t1", SyncWire.idOf(trade));
	}

	/** The revs and the pace of the site's answers, and what the plugin sends for them; an older site has none of it. */
	@Test
	public void theSitesRevsAndPace() throws Exception
	{
		TradeRecord trade = TradeRecord.builder().id("t1").account("1").itemId(1).buy(true).totalQty(1).filledQty(1).spent(1)
			.state(TradeState.COMPLETE).createdAt(1).updatedAt(1).build();
		List<SyncLedger.Outgoing> batch = Collections.singletonList(new SyncLedger.Outgoing("1", trade, 1));
		HttpSyncTransport t = transport(client(r ->
		{
			String path = r.url().encodedPath();
			return path.endsWith("hello") ? "{\"protocol\":2,\"features\":[\"ledger\",\"seen\",\"trade-moves\"]}"
				: path.endsWith("lease") ? "{\"held\":false,\"heldByOther\":true,\"ttlMs\":180000,\"expiresInMs\":70000,\"renewMs\":120000,\"rev\":12}"
				: "{\"results\":[],\"sideVoids\":[{\"i\":\"x\"}],\"base\":7,\"cursor\":9}";
		}), null);
		assertTrue(t.hello(null).isSeen());
		assertTrue(t.hello(null).isTradeMoves());
		SyncWire.Lease l = t.lease("osrs", "1", "pc", false, true, true);
		assertEquals(180_000, l.getTtlMs());
		assertEquals(70_000, l.getExpiresInMs());
		assertEquals(120_000, l.getRenewMs());
		assertEquals(Long.valueOf(12), l.getRev());
		SyncWire.PushResponse p = t.push("osrs", "pc", 3, 7L, batch);
		assertEquals(Long.valueOf(7), p.getBase());
		assertEquals(Long.valueOf(9), p.getCursor());
		assertEquals(1, p.getSideVoids());
		assertTrue(body(requests.get(2)).get("idle").getAsBoolean());
		assertEquals(7, body(requests.get(3)).get("seen").getAsLong());

		requests.clear();
		HttpSyncTransport old = transport(client(r -> "{\"held\":true,\"ttlMs\":120000,\"results\":[],\"cursor\":9}"), null);
		assertFalse(old.hello(null).isSeen());
		assertFalse(old.hello(null).isTradeMoves());
		assertEquals(null, old.lease("osrs", "1", "pc", false, true, false).getRev());
		assertEquals(null, old.push("osrs", "pc", 3, null, batch).getBase());
		assertFalse(body(requests.get(2)).has("idle"));
		assertFalse(body(requests.get(3)).has("seen"));
	}

	private static com.google.gson.JsonObject body(Request r) throws IOException
	{
		okio.Buffer b = new okio.Buffer();
		r.body().writeTo(b);
		return new com.google.gson.JsonParser().parse(b.readUtf8()).getAsJsonObject();
	}

	@Test
	public void aStopCancelsTheCallInFlightAndUsesTheStopClient() throws Exception
	{
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		OkHttpClient slow = new OkHttpClient.Builder().addInterceptor(chain ->
		{
			entered.countDown();
			try
			{
				release.await(10, TimeUnit.SECONDS);
			}
			catch (InterruptedException e)
			{
				Thread.currentThread().interrupt();
			}
			// never the network: a canned answer, which OkHttp drops because the call was cancelled meanwhile
			return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
				.body(ResponseBody.create(MediaType.parse("application/json"), "{\"records\":[],\"cursor\":0}")).build();
		}).build();
		HttpSyncTransport t = transport(slow, client(r -> "{\"held\":false}"));
		AtomicReference<Throwable> roundFailure = new AtomicReference<>();
		Thread round = new Thread(() ->
		{
			try
			{
				t.pull("osrs", 0, 10);
				fail("the call in flight must be cancelled");
			}
			catch (Throwable e)
			{
				roundFailure.set(e);
			}
		});
		round.start();
		assertTrue(entered.await(10, TimeUnit.SECONDS));
		t.beginStop();
		release.countDown();
		round.join(10_000);
		assertTrue(String.valueOf(roundFailure.get()), roundFailure.get() instanceof IOException);
		// the stop's own calls go through the stop client
		t.lease("osrs", "1", "pc", true, false, false);
		assertEquals(1, requests.size());
		assertTrue(requests.get(0).url().encodedPath().endsWith("/api/sync/v2/lease"));
	}
}
