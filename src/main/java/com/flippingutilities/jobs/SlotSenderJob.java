package com.flippingutilities.jobs;

import com.flippingutilities.controller.FlippingPlugin;
import com.flippingutilities.utilities.AccountSlotsUpdate;
import com.flippingutilities.utilities.Safely;
import com.flippingutilities.utilities.SlotState;
import com.flippingutilities.v2.live.GeEvent;
import com.flippingutilities.v2.live.GeOfferTracker;
import com.flippingutilities.v2.live.TrackedSlot;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.GrandExchangeOffer;
import okhttp3.*;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Sends the logged in account's GE slots to the legacy Flipping Utilities api (Flopper token) and to osrs.cloud
 * ("Share live GE slots" setting). The slots are read on the client thread, with the GE tracker's times of each
 * order; only the http calls run on this job's own thread. After a failed send, a destination is retried with an
 * exponential backoff.
 */
@Slf4j
public class SlotSenderJob {
    /** How long a run waits for the client thread to read the slots before skipping that run. */
    static final long CAPTURE_TIMEOUT_MS = 5_000;
    /** The longest wait between two attempts after repeated failures. */
    static final long MAX_BACKOFF_MS = 5 * 60_000;

    FlippingPlugin plugin;
    ScheduledExecutorService executor;
    OkHttpClient httpClient;
    Future slotStateSenderTask;
    //set by the legacy api's response callback (an http thread), read by the job thread
    volatile AccountSlotsUpdate previouslySentSlotUpdate;
    List<Consumer<Integer>> subscribers = new CopyOnWriteArrayList<>();
    public static int PERIOD = 10; //seconds
    public volatile boolean justLoggedIn = false;
    private AccountSlotsUpdate previouslySentOsrsCloudUpdate;
    private volatile boolean justLoggedInOsrsCloud = false;
    private final Backoff legacyBackoff = new Backoff(PERIOD * 1000L, MAX_BACKOFF_MS);
    private final Backoff osrsCloudBackoff = new Backoff(PERIOD * 1000L, MAX_BACKOFF_MS);
    //a legacy request still waiting for its response: don't stack another one on top while the api is slow
    private final AtomicBoolean legacyRequestInFlight = new AtomicBoolean();

    /** Makes the next run send the slots to every destination even if they look unchanged. */
    public void onAccountLogin() {
        justLoggedIn = true;
        justLoggedInOsrsCloud = true;
    }

    public SlotSenderJob(FlippingPlugin plugin, OkHttpClient httpClient) {
        this.plugin = plugin;
        this.httpClient = httpClient;
        this.executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "flipping-slot-sender");
            thread.setDaemon(true);
            return thread;
        });
    }

    public void subscribe(Consumer<Integer> subscriber) {
        subscribers.add(subscriber);
    }

    public void start() {
        //a scheduled task stops repeating once it throws, so one bad run must not end the job
        slotStateSenderTask = executor.scheduleAtFixedRate(Safely.safely("sending the GE slots", this::sendSlots),
                10, PERIOD, TimeUnit.SECONDS);
        log.debug("started slot sender job");
    }

    public void stop() {
        if (slotStateSenderTask != null && !slotStateSenderTask.isCancelled()) {
            slotStateSenderTask.cancel(true);
        }
        //this job owns its executor (a new instance is created on every plugin start up), so
        //shut the executor down to release its thread; otherwise every disable/enable cycle
        //of the plugin leaks a thread
        executor.shutdownNow();
        log.debug("shut down slot sender job");
    }

    private void sendSlots() {
        String rsn = plugin.getCurrentlyLoggedInAccount();
        if (rsn == null) {
            return;
        }
        long now = System.currentTimeMillis();
        boolean legacy = plugin.getApiAuthHandler().canCommunicateWithApi(rsn)
                && legacyBackoff.ready(now) && !legacyRequestInFlight.get();
        boolean osrsCloud = plugin.getConfig().shareLiveSlots()
                && plugin.getOsrsCloud() != null && plugin.getOsrsCloud().isLoggedIn()
                && osrsCloudBackoff.ready(now);
        if (!legacy && !osrsCloud) {
            return;
        }

        Capture capture = captureOnClientThread(rsn);
        if (capture == null) {
            return;
        }
        AccountSlotsUpdate accountSlotsUpdate = new AccountSlotsUpdate(rsn, capture.slots);
        //both destinations get the same 10s cadence and only receive the slots when they changed
        if (osrsCloud) {
            sendSlotsToOsrsCloud(accountSlotsUpdate, capture.accountId);
        }
        if (!legacy) {
            return;
        }
        if (accountSlotsUpdate.equals(this.previouslySentSlotUpdate) && !justLoggedIn) {
            log.debug("no updates to slots since the last time I sent them, not sending any requests.");
            subscribers.forEach(subscriber -> subscriber.accept(0));
            return;
        }
        CompletableFuture<Integer> request = plugin.getApiRequestHandler().updateGeSlots(accountSlotsUpdate);
        if (request == null) {
            //no valid jwt (anymore): nothing was sent
            return;
        }
        justLoggedIn = false;
        legacyRequestInFlight.set(true);
        request.whenComplete((response, exception) -> {
            legacyRequestInFlight.set(false);
            if (exception != null) {
                legacyBackoff.failure(System.currentTimeMillis());
                log.debug("could not send slot update successfully", exception);
                subscribers.forEach(subscriber -> subscriber.accept(2));
            } else {
                legacyBackoff.success();
                previouslySentSlotUpdate = accountSlotsUpdate;
                subscribers.forEach(subscriber -> subscriber.accept(1));
                log.debug("sent slot update successfully!");
            }
        });
    }

    /**
     * Sends the slots to osrs.cloud (Convex {@code slots:pushFromPlugin}), keyed by the account hash. Runs on this
     * job's own thread, so the blocking call is fine here.
     */
    private void sendSlotsToOsrsCloud(AccountSlotsUpdate update, String accountId) {
        if (accountId == null) {
            return;
        }
        if (update.equals(previouslySentOsrsCloudUpdate) && !justLoggedInOsrsCloud) {
            return;
        }
        if (plugin.getOsrsCloud().pushSlots(update.getRsn(), accountId, update.getSlots())) {
            osrsCloudBackoff.success();
            previouslySentOsrsCloudUpdate = update;
            justLoggedInOsrsCloud = false;
        } else {
            osrsCloudBackoff.failure(System.currentTimeMillis());
        }
    }

    /** What a run sends, read on the client thread. */
    private static final class Capture {
        final List<SlotState> slots;
        final String accountId;

        Capture(List<SlotState> slots, String accountId) {
            this.slots = slots;
            this.accountId = accountId;
        }
    }

    /**
     * Reads the slots on the client thread (the game's offers and the account's tracked offers both belong to it) and
     * waits for them here, on the job's thread. Returns null when the read fails, times out, or the account changed.
     */
    private Capture captureOnClientThread(String rsn) {
        CompletableFuture<Capture> future = new CompletableFuture<>();
        plugin.getClientThread().invoke(() -> {
            try {
                future.complete(capture(rsn));
            } catch (RuntimeException e) {
                future.completeExceptionally(e);
            }
        });
        try {
            return future.get(CAPTURE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            log.debug("the client thread didn't read the GE slots in time, skipping this run");
        } catch (ExecutionException e) {
            log.debug("could not read the GE slots", e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return null;
    }

    /** Runs on the client thread. */
    private Capture capture(String rsn) {
        if (!rsn.equals(plugin.getCurrentlyLoggedInAccount())) {
            return null;
        }
        GrandExchangeOffer[] offers = plugin.getClient().getGrandExchangeOffers();
        if (offers == null) {
            return null;
        }
        GeOfferTracker tracker = plugin.geTracker();
        String accountId = tracker != null ? tracker.account()
                : FlippingPlugin.accountIdOf(plugin.getClient().getAccountHash());
        return new Capture(currentSlots(offers, tracker == null ? Collections.emptyList() : tracker.slots()), accountId);
    }

    /**
     * The slots to send: what client.getGrandExchangeOffers() says is in each slot (always right), with the times the
     * GE tracker knows of that order (when it was placed, its last fill) when the tracked order is the one in the slot.
     * An order the tracker hasn't seen being placed (placed on mobile, or before a restart without its session), or
     * whose last fill came while logged out, is sent without those times.
     */
    static List<SlotState> currentSlots(GrandExchangeOffer[] offers, List<TrackedSlot> tracked) {
        List<SlotState> slotStates = new ArrayList<>();
        for (int i = 0; i < 8 && i < offers.length; i++) {
            GeEvent inSlot = GeEvent.of(i, offers[i], -1);
            if (inSlot.isEmpty()) {
                slotStates.add(SlotState.createEmptySlot(i));
                continue;
            }
            TrackedSlot t = i < tracked.size() ? tracked.get(i) : null;
            boolean same = t != null && t.getItemId() == inSlot.getItemId() && t.isBuy() == inSlot.isBuy()
                    && t.getTotalQty() == inSlot.getTotalQty() && t.getFilledQty() == inSlot.getFilledQty()
                    && t.getState() == inSlot.getState()
                    && t.samePrice(inSlot.getListedPrice());
            Long lastFill = same ? t.getLastActivityAt() : null;
            Long created = same ? t.getCreatedAt() : null;
            slotStates.add(new SlotState(
                    inSlot.isBuy(),
                    inSlot.getItemId(),
                    (int) inSlot.getFilledQty(),
                    lastFill == null ? null : new Date(lastFill),
                    i,
                    SlotState.convertStateEnum(inSlot.getState()),
                    (int) inSlot.getTotalQty(),
                    inSlot.getListedPrice(),
                    inSlot.getSpent(),
                    created == null ? null : new Date(created)));
        }
        return slotStates;
    }

    /**
     * Exponential backoff for one destination: after n failures in a row the next attempt waits base * 2^n, at most
     * max. A success resets it. Thread-safe: failures are reported from http callback threads.
     */
    static final class Backoff {
        private final long baseMs;
        private final long maxMs;
        private int failures;
        private long nextAttemptAt;

        Backoff(long baseMs, long maxMs) {
            this.baseMs = baseMs;
            this.maxMs = maxMs;
        }

        synchronized boolean ready(long now) {
            return now >= nextAttemptAt;
        }

        synchronized void success() {
            failures = 0;
            nextAttemptAt = 0;
        }

        synchronized void failure(long now) {
            failures++;
            nextAttemptAt = now + delayMs();
        }

        synchronized long delayMs() {
            if (failures == 0) {
                return 0;
            }
            int shift = Math.min(failures, 20);
            return Math.min(maxMs, baseMs << shift);
        }
    }
}
