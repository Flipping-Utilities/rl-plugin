package com.flippingutilities.jobs;

import com.flippingutilities.Logged;
import com.flippingutilities.controller.FlippingPlugin;
import com.flippingutilities.utilities.WikiDataSource;
import com.flippingutilities.utilities.WikiRequestWrapper;
import com.google.gson.Gson;
import net.runelite.api.WorldType;
import org.junit.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;

import static org.junit.Assert.*;

public class WikiDataFetcherJobTest {
    @Test
    public void oldWorldResponseCannotOverwriteNewWorldPrices() throws Exception {
        ManualClient client = new ManualClient();
        WikiDataFetcherJob job = job(client);
        try {
            List<WikiRequestWrapper> received = new ArrayList<>();
            job.subscribe((prices, time) -> received.add(prices));
            job.attemptToFetchWikiData(true);
            job.onWorldSwitch(EnumSet.of(WorldType.DEADMAN));
            assertTrue(client.calls.get(1).respond(200, prices(900)).closed);
            Instant completion = job.timeOfLastRequestCompletion;
            assertTrue(client.calls.get(0).respond(200, prices(100)).closed);

            assertEquals(1, received.size());
            assertEquals(WikiDataSource.DMM, received.get(0).getWikiDataSource());
            assertEquals(900L, received.get(0).getWikiRequest().getData().get(4151).getHigh());
            assertEquals(completion, job.timeOfLastRequestCompletion);
            assertFalse(job.inFlightRequest);
        } finally {
            job.executor.shutdownNow();
        }
    }

    @Test
    public void obsoleteFailureCannotClearCurrentRequestState() throws Exception {
        ManualClient client = new ManualClient();
        WikiDataFetcherJob job = job(client);
        try {
            job.attemptToFetchWikiData(true);
            job.onWorldSwitch(EnumSet.of(WorldType.DEADMAN));
            client.calls.get(0).fail();
            assertTrue(job.inFlightRequest);
            assertNull(job.timeOfLastRequestCompletion);
            client.calls.get(1).respond(200, "{ malformed");
            assertFalse(job.inFlightRequest);
            assertNotNull(job.timeOfLastRequestCompletion);
        } finally {
            job.executor.shutdownNow();
        }
    }

    @Test
    public void deadmanV2CanRecoverAfterAnInactiveEventResponse() throws Exception {
        ManualClient client = new ManualClient();
        WikiDataFetcherJob job = job(client);
        try {
            List<WikiRequestWrapper> received = new ArrayList<>();
            job.subscribe((prices, time) -> received.add(prices));
            job.onWorldSwitch(EnumSet.of(WorldType.DEADMAN));
            assertEquals("/api/v2/dmm/latest", client.calls.get(0).request().url().encodedPath());
            assertTrue(client.calls.get(0).respond(404, "Not found").closed);
            assertFalse(job.inFlightRequest);
            assertNotNull(job.timeOfLastRequestCompletion);
            assertTrue(received.isEmpty());

            job.attemptToFetchWikiData(true);
            assertEquals("/api/v2/dmm/latest", client.calls.get(1).request().url().encodedPath());
            assertTrue(client.calls.get(1).respond(200, prices(5_000_000_001L)).closed);
            assertEquals(1, received.size());
            assertEquals(WikiDataSource.DMM, received.get(0).getWikiDataSource());
            assertEquals(5_000_000_001L, received.get(0).getWikiRequest().getData().get(4151).getHigh());

            job.onWorldSwitch(EnumSet.noneOf(WorldType.class));
            assertEquals("/api/v2/osrs/latest", client.calls.get(2).request().url().encodedPath());
            assertTrue(client.calls.get(2).respond(200, prices(100)).closed);
            assertEquals(WikiDataSource.REGULAR, received.get(1).getWikiDataSource());
        } finally {
            job.executor.shutdownNow();
        }
    }

    @Test
    public void hardcoreWorldsRequestHardcoreMarketPrices() throws Exception {
        ManualClient client = new ManualClient();
        WikiDataFetcherJob job = job(client);
        try {
            List<WikiRequestWrapper> received = new ArrayList<>();
            job.subscribe((prices, time) -> received.add(prices));
            job.onWorldSwitch(EnumSet.of(WorldType.MEMBERS, WorldType.HARDCORE_MAIN));
            assertEquals(WikiDataSource.HARDCORE, job.getSource());
            assertEquals("/api/v2/osrs-hc/latest", client.calls.get(0).request().url().encodedPath());
            assertTrue(client.calls.get(0).respond(200, prices(300)).closed);
            assertEquals(WikiDataSource.HARDCORE, received.get(0).getWikiDataSource());

            job.onWorldSwitch(EnumSet.of(WorldType.MEMBERS));
            assertEquals("/api/v2/osrs/latest", client.calls.get(1).request().url().encodedPath());
        } finally {
            job.executor.shutdownNow();
        }
    }

    @Test
    public void worldTypesMapToTheirMarket() {
        assertEquals(WikiDataSource.REGULAR, WikiDataSource.fromWorldType(EnumSet.of(WorldType.MEMBERS)));
        assertEquals(WikiDataSource.HARDCORE, WikiDataSource.fromWorldType(EnumSet.of(WorldType.HARDCORE_MAIN)));
        assertEquals(WikiDataSource.DMM, WikiDataSource.fromWorldType(EnumSet.of(WorldType.DEADMAN)));
        assertTrue(WikiDataSource.isHardcoreWorld(EnumSet.of(WorldType.MEMBERS, WorldType.HARDCORE_MAIN)));
        assertFalse(WikiDataSource.isHardcoreWorld(EnumSet.of(WorldType.MEMBERS)));
    }

    private WikiDataFetcherJob job(ManualClient client) {
        FlippingPlugin plugin = new FlippingPlugin();
        plugin.gson = new Gson();
        return new WikiDataFetcherJob(plugin, client);
    }

    private String prices(long high) {
        return "{\"data\":{\"4151\":{\"high\":" + high + "}}}";
    }

    /** A request that never left was "on its way" for the rest of the session: no more prices. */
    @Test
    public void aRequestThatCantLeaveIsntOnItsWay() {
        ManualClient client = new ManualClient();
        client.rejectEnqueue = true;
        WikiDataFetcherJob job = job(client);
        try {
            job.attemptToFetchWikiData(true);
            fail("it left");
        } catch (java.util.concurrent.RejectedExecutionException e) {
            assertFalse(job.inFlightRequest);
        } finally {
            job.executor.shutdownNow();
        }
    }

    /** The plugin's own listener is one of several. */
    @Test
    public void aSubscriberThatFailsDoesntKeepThePricesFromTheOthers() throws Exception {
        ManualClient client = new ManualClient();
        WikiDataFetcherJob job = job(client);
        try (Logged log = new Logged()) {
            List<WikiRequestWrapper> received = new ArrayList<>();
            job.subscribe((prices, time) -> {
                throw new AssertionError("prices boom");
            });
            job.subscribe((prices, time) -> received.add(prices));
            job.attemptToFetchWikiData(true);
            client.calls.get(0).respond(200, prices(100));
            assertEquals(1, received.size());
            assertEquals(1, log.count("prices boom"));
        } finally {
            job.executor.shutdownNow();
        }
    }
}
