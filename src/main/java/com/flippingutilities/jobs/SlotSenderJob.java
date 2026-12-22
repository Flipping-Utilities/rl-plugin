package com.flippingutilities.jobs;

import com.flippingutilities.controller.FlippingPlugin;
import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.ui.widgets.SlotActivityTimer;
import com.flippingutilities.utilities.AccountSlotsUpdate;
import com.flippingutilities.utilities.Safely;
import com.flippingutilities.utilities.SlotState;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.GrandExchangeOffer;
import net.runelite.api.events.GrandExchangeOfferChanged;
import okhttp3.*;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Sends the logged in account's GE slots to the legacy Flipping Utilities api (Flopper token) and to osrs.cloud
 * ("Share live GE slots" setting). The slots are read on the client thread, from copies of the tracked offers; only the
 * http calls run on this job's own thread. After a failed send, a destination is retried with an exponential backoff.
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
        AccountData accountData = plugin.getDataHandler().viewAccountData(rsn);
        GrandExchangeOffer[] offers = plugin.getClient().getGrandExchangeOffers();
        if (accountData == null || offers == null) {
            return null;
        }
        Map<Integer, OfferEvent> lastOffers = accountData.getLastOffers();
        List<SlotActivityTimer> timers = accountData.getSlotTimers();
        return new Capture(currentSlots(offers, lastOffers == null ? Collections.emptyMap() : lastOffers,
                timers == null ? Collections.emptyList() : timers), accountData.getAccountId());
    }

    /**
     * Gets the current slots by looking at both the history tracked by the plugin (lastOffers in the DataHandler) and
     * the current slots returned by client.getGrandExchangeOffers(). client.getGrandExchangeOffers is always correct.
     * The reason we don't solely rely on it is because it simply tells us the current offers in the ge and is missing
     * additional info such as when the trade for that offer was created. And the reason we can't solely rely on the
     * offers in lastOffers in DataHandler is because it may not always reflect the current state of the slot. For
     * example, if someone collected an offer on mobile and then logged into runelite, the slot is empty, but lastOffers
     * won't reflect that.
     * <p>
     * Whenever the offer in lastOffers reflects the offer actually in the slot, we prefer to use it over the
     * offer in client.getGrandExchangeOffers(). This is because the offer in lastOffers is decorated with additional
     * info such as the time the trade for the offer was created.
     * <p>
     * Whenever the offer in lastOffers does not reflect the offer actually in the slot, we use the offer from
     * client.getGrandExchangeOffers(). However, in this case, the slotState object will have its createdAt field be null
     * as the offer from client.getGrandExchangeOffers() is missing that information.
     * <p>
     * The tracked offers are saved with the account, so they are copied before the live price, amount spent and timer
     * info are filled in: this only builds what is sent and never changes the account's data.
     */
    static List<SlotState> currentSlots(GrandExchangeOffer[] offers, Map<Integer, OfferEvent> lastOfferEventForEachSlot,
                                        List<SlotActivityTimer> slotActivityTimers) {
        List<SlotState> slotStates = new ArrayList<>();
        for (int i = 0; i < 8 && i < offers.length; i++) {
            GrandExchangeOffer grandExchangeOffer = offers[i];
            //the offer event constructed from the true offer retrieved from client.getGrandExchangeOffers()
            OfferEvent trueOfferInSlot = offerEventFromClient(i, grandExchangeOffer);
            OfferEvent tracked = lastOfferEventForEachSlot.get(i);

            if (tracked != null) {
                OfferEvent lastOfferEventForSlotTrackedByPlugin = tracked.clone();
                lastOfferEventForSlotTrackedByPlugin.setListedPrice(grandExchangeOffer.getPrice());
                lastOfferEventForSlotTrackedByPlugin.setSpent(grandExchangeOffer.getSpent());
                if (i < slotActivityTimers.size()) {
                    lastOfferEventForSlotTrackedByPlugin.setBeforeLogin(slotActivityTimers.get(i).offerOccurredAtUnknownTime);
                    lastOfferEventForSlotTrackedByPlugin.setTradeStartedAt(slotActivityTimers.get(i).tradeStartTime);
                }
                //when tracked offer is the same, prefer to use it as it has more info.
                if (lastOfferEventForSlotTrackedByPlugin.isDuplicate(trueOfferInSlot)) {
                    slotStates.add(SlotState.fromOfferEvent(lastOfferEventForSlotTrackedByPlugin));
                }
                //sometimes tracked offer can be incongruent with slot (collected an offer on mobile). In that case, use
                //the true offer from the client object.
                else {
                    trueOfferInSlot.setBeforeLogin(true); //we don't know when this offer came in as it wasn't tracked
                    if (trueOfferInSlot.isCausedByEmptySlot()) {
                        slotStates.add(SlotState.createEmptySlot(i));
                    }
                    else {
                        slotStates.add(SlotState.fromOfferEvent(trueOfferInSlot));
                    }
                }
            }
            //in the case when there is no tracked offer for the slot
            else {
                //check if the slot is actually empty
                if (trueOfferInSlot.isCausedByEmptySlot()) {
                    slotStates.add(SlotState.createEmptySlot(i));
                }
                //if it is not actually empty, add the true offer we got from client.getGrandExchangeOffers()
                else {
                    slotStates.add(SlotState.fromOfferEvent(trueOfferInSlot));
                }
            }
        }
        return slotStates;
    }

    /**
     * Converts a GrandExchangeOffer from client.getGrandExchangeOffers into an OfferEvent object which is our
     * representation of offer events with extra methods that make it easier to deal with.
     */
    private static OfferEvent offerEventFromClient(int slot, GrandExchangeOffer clientOffer) {
        GrandExchangeOfferChanged grandExchangeOfferChanged = new GrandExchangeOfferChanged();
        grandExchangeOfferChanged.setSlot(slot);
        grandExchangeOfferChanged.setOffer(clientOffer);
        return OfferEvent.fromGrandExchangeEvent(grandExchangeOfferChanged);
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
