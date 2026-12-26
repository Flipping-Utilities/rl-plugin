package com.flippingutilities.jobs;

import com.flippingutilities.controller.FlippingPlugin;
import com.flippingutilities.osrscloud.OsrsCloudSession;
import com.flippingutilities.utilities.AccountSlotsUpdate;
import com.flippingutilities.utilities.Safely;
import com.flippingutilities.utilities.SlotState;
import com.flippingutilities.v2.live.GeEvent;
import com.flippingutilities.v2.live.GeOfferTracker;
import com.flippingutilities.v2.live.TrackedSlot;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.GrandExchangeOffer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.concurrent.*;

/**
 * Sends the logged in account's GE slots to osrs.cloud ("Live offers" on its page). The slots are read on the client
 * thread, with the GE tracker's times of each order; only the http calls run on this job's own thread. After a failed
 * send it is tried again with an exponential backoff.
 */
@Slf4j
public class SlotSenderJob {
    /** How long a run waits for the client thread to read the slots before skipping that run. */
    static final long CAPTURE_TIMEOUT_MS = 5_000;
    /** The longest wait between two attempts after repeated failures. */
    static final long MAX_BACKOFF_MS = 5 * 60_000;

    FlippingPlugin plugin;
    ScheduledExecutorService executor;
    Future slotStateSenderTask;
    public static int PERIOD = 10; //seconds
    private final OsrsCloudSlots osrsCloudSlots = new OsrsCloudSlots(this::pushToOsrsCloud, id -> plugin.keptHere(id), System::currentTimeMillis,
            new Backoff(PERIOD * 1000L, MAX_BACKOFF_MS));

    /** Makes the next run send the slots even if they look unchanged. */
    public void onAccountLogin() {
        osrsCloudSlots.onAccountLogin();
    }

    public SlotSenderJob(FlippingPlugin plugin) {
        this.plugin = plugin;
        this.executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "flipping-slot-sender");
            thread.setDaemon(true);
            return thread;
        });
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
        OsrsCloudSession cloud = plugin.getOsrsCloud();
        boolean shares = plugin.getConfig().shareLiveSlots() && cloud != null && cloud.takesSlots();
        if (rsn == null) {
            osrsCloudSlots.loggedOut(shares);
            return;
        }
        if (!shares || !osrsCloudSlots.ready()) {
            return;
        }

        Capture capture = captureOnClientThread(rsn);
        if (capture == null) {
            return;
        }
        if (plugin.keptHere(capture.accountId)) {
            osrsCloudSlots.loggedOut(true);
            return;
        }
        //sent when they changed; the site also hears every few minutes that the game is still open, unless trades sync
        //tells it
        osrsCloudSlots.send(new AccountSlotsUpdate(rsn, capture.slots), capture.accountId, cloud.syncsTrades());
    }

    /** Runs on this job's own thread, so the blocking call is fine here. */
    private boolean pushToOsrsCloud(AccountSlotsUpdate update, String accountId, Boolean playing) {
        return plugin.getOsrsCloud().pushSlots(update.getRsn(), accountId, update.getSlots(), playing);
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
            boolean same = t != null && t.fits(inSlot) && t.getFilledQty() == inSlot.getFilledQty()
                    && t.getState() == inSlot.getState();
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
     * Exponential backoff: after n failures in a row the next attempt waits base * 2^n, at most max. A success resets it.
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
