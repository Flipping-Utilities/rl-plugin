package com.flippingutilities.jobs;

import com.flippingutilities.controller.FlippingPlugin;
import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.ui.widgets.SlotActivityTimer;
import com.flippingutilities.utilities.SlotState;
import com.flippingutilities.utilities.AccountSlotsUpdate;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.GrandExchangeOffer;
import net.runelite.api.events.GrandExchangeOfferChanged;
import okhttp3.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.function.Consumer;

@Slf4j
public class SlotSenderJob {
    FlippingPlugin plugin;
    ScheduledExecutorService executor;
    OkHttpClient httpClient;
    Future slotStateSenderTask;
    AccountSlotsUpdate previouslySentSlotUpdate;
    List<Consumer<Integer>> subscribers = new ArrayList<>();
    public static int PERIOD = 10; //seconds
    public boolean justLoggedIn = false;
    private AccountSlotsUpdate previouslySentOsrsCloudUpdate;
    private boolean justLoggedInOsrsCloud = false;

    /** Makes the next run send the slots to every destination even if they look unchanged. */
    public void onAccountLogin() {
        justLoggedIn = true;
        justLoggedInOsrsCloud = true;
    }

    public SlotSenderJob(FlippingPlugin plugin, OkHttpClient httpClient) {
        this.plugin = plugin;
        this.httpClient = httpClient;
        this.executor = Executors.newSingleThreadScheduledExecutor();
    }

    public void subscribe(Consumer<Integer> subscriber) {
        subscribers.add(subscriber);
    }

    public void start() {
        slotStateSenderTask = executor.scheduleAtFixedRate(this::sendSlots, 10, PERIOD, TimeUnit.SECONDS);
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
        boolean legacy = plugin.getApiAuthHandler().canCommunicateWithApi(rsn);
        boolean osrsCloud = plugin.getOsrsCloud() != null && plugin.getOsrsCloud().isLoggedIn();
        if (!legacy && !osrsCloud) {
            return;
        }

        List<SlotState> currentSlotStates = this.getCurrentSlots();
        AccountSlotsUpdate accountSlotsUpdate = new AccountSlotsUpdate(rsn, currentSlotStates);
        //both destinations get the same 10s cadence and only receive the slots when they changed
        if (osrsCloud) {
            sendSlotsToOsrsCloud(accountSlotsUpdate);
        }
        if (!legacy) {
            return;
        }
        if (accountSlotsUpdate.equals(this.previouslySentSlotUpdate) && !justLoggedIn) {
            log.debug("no updates to slots since the last time I sent them, not sending any requests.");
            subscribers.forEach(subscriber -> subscriber.accept(0));
            return;
        }
        justLoggedIn = false;
        plugin.getApiRequestHandler().updateGeSlots(accountSlotsUpdate)
                .whenComplete((response, exception) -> {
                    if (exception != null) {
                        log.debug("could not send slot update successfully", exception);
                        subscribers.forEach(subscriber -> subscriber.accept(2));

                    } else {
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
    private void sendSlotsToOsrsCloud(AccountSlotsUpdate update) {
        AccountData accountData = plugin.getDataHandler().viewAccountData(update.getRsn());
        String accountId = accountData == null ? null : accountData.getAccountId();
        if (accountId == null) {
            return;
        }
        if (update.equals(previouslySentOsrsCloudUpdate) && !justLoggedInOsrsCloud) {
            return;
        }
        if (plugin.getOsrsCloud().pushSlots(update.getRsn(), accountId, update.getSlots())) {
            previouslySentOsrsCloudUpdate = update;
            justLoggedInOsrsCloud = false;
        }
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
     */
    private List<SlotState> getCurrentSlots() {
        Map<Integer, OfferEvent> lastOfferEventForEachSlot = plugin.getDataHandler().getAccountData(plugin.getCurrentlyLoggedInAccount()).getLastOffers();
        List<SlotActivityTimer> slotActivityTimers = plugin.getDataHandler().getAccountData(plugin.getCurrentlyLoggedInAccount()).getSlotTimers();
        List<SlotState> slotStates = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            GrandExchangeOffer grandExchangeOffer = plugin.getClient().getGrandExchangeOffers()[i];
            //the offer event constructed from the true offer retrieved from client.getGrandExchangeOffers()
            OfferEvent trueOfferInSlot = this.getOfferEventConstructedFromClient(i);

            if (lastOfferEventForEachSlot.containsKey(i)) {
                OfferEvent lastOfferEventForSlotTrackedByPlugin = lastOfferEventForEachSlot.get(i);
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
    private OfferEvent getOfferEventConstructedFromClient(int slot) {
        GrandExchangeOffer clientOffer = this.plugin.getClient().getGrandExchangeOffers()[slot];
        GrandExchangeOfferChanged grandExchangeOfferChanged = new GrandExchangeOfferChanged();
        grandExchangeOfferChanged.setSlot(slot);
        grandExchangeOfferChanged.setOffer(clientOffer);
        return OfferEvent.fromGrandExchangeEvent(grandExchangeOfferChanged);
    }
}