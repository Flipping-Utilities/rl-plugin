package com.flippingutilities.jobs;

import com.flippingutilities.utilities.AccountSlotsUpdate;

import java.util.function.LongSupplier;

/**
 * What {@link SlotSenderJob} sends to osrs.cloud, and when. All calls but {@link #onAccountLogin} on the job's thread.
 *
 * <p>The slots go up when they changed and at a login. That alone can't tell the site an offer that sits idle from a
 * game that was closed. While trades sync, its lease already says that the game is open (every 30 s) and that it closed
 * (the release at logout), so nothing more is sent. For a user who shares only the live slots, a push says it too
 * ({@code playing}): unchanged slots are repeated every {@link #REPEAT_MS}, and once more at the logout.</p>
 */
final class OsrsCloudSlots {
    /** The site counts the game as open for 12 minutes after a push that said so: one lost repeat is no logout. */
    static final long REPEAT_MS = 5 * 60_000;

    /** Sends the slots; false when they didn't arrive. */
    interface Push {
        /** @param playing whether the game is open, or null to say nothing about it */
        boolean slots(AccountSlotsUpdate update, String accountId, Boolean playing);
    }

    private final Push push;
    //the accounts nothing is sent of; asked right before each push, as the player can switch one off at any time
    private final java.util.function.Predicate<String> keptHere;
    private final LongSupplier clock;
    private final SlotSenderJob.Backoff backoff;
    private AccountSlotsUpdate sent;
    private volatile boolean justLoggedIn;
    //the account the site was told is playing, by a slot push: null when it wasn't, or when it was told of the logout
    private String playingAccount;
    private long playingSaidAt;

    OsrsCloudSlots(Push push, java.util.function.Predicate<String> keptHere, LongSupplier clock, SlotSenderJob.Backoff backoff) {
        this.push = push;
        this.keptHere = keptHere;
        this.clock = clock;
        this.backoff = backoff;
    }

    /** Makes the next run send the slots even if they look unchanged. */
    void onAccountLogin() {
        justLoggedIn = true;
    }

    /** False while a failed push waits for its next attempt. */
    boolean ready() {
        return backoff.ready(clock.getAsLong());
    }

    /** @param tradesSync whether trades sync holds (or asks for) this account's lease, which tells that it is played */
    void send(AccountSlotsUpdate update, String accountId, boolean tradesSync) {
        if (accountId == null) {
            return;
        }
        if (playingAccount != null && !playingAccount.equals(accountId)) {
            loggedOut(true);
        }
        if (tradesSync) {
            //the lease tells it from here on, the logout too
            playingAccount = null;
        }
        long now = clock.getAsLong();
        boolean repeat = !tradesSync && (playingAccount == null || now - playingSaidAt >= REPEAT_MS);
        if (update.equals(sent) && !justLoggedIn && !repeat) {
            return;
        }
        if (keptHere.test(accountId)) {
            return;
        }
        if (!push.slots(update, accountId, tradesSync ? null : true)) {
            backoff.failure(now);
            return;
        }
        backoff.success();
        sent = update;
        justLoggedIn = false;
        playingAccount = tradesSync ? null : accountId;
        playingSaidAt = now;
    }

    /**
     * No account is logged in (any more): says so once, if a push said the game was open. A failure isn't retried: the
     * site counts the game as closed soon after the last repeat.
     *
     * @param allowed whether slots may be sent at all: signed in, and "Share live GE slots" on
     */
    void loggedOut(boolean allowed) {
        String account = playingAccount;
        playingAccount = null;
        if (account != null && allowed && !keptHere.test(account)) {
            push.slots(sent, account, false);
        }
    }
}
