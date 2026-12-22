/*
 * Copyright (c) 2020, Belieal <https://github.com/Belieal>
 * All rights reserved.
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions are met:
 *
 * 1. Redistributions of source code must retain the above copyright notice, this
 *    list of conditions and the following disclaimer.
 *
 * 2. Redistributions in binary form must reproduce the above copyright notice,
 *    this list of conditions and the following disclaimer in the documentation
 *    and/or other materials provided with the distribution.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
 * AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
 * IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
 * DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE
 * FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
 * DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR
 * SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER
 * CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY,
 * OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
 * OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */

package com.flippingutilities.controller;

import com.flippingutilities.db.TradePersister;
import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.AccountWideData;
import com.flippingutilities.model.BackupCheckpoints;
import com.flippingutilities.v2.selfcheck.SelfCheckMetrics;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Responsible for loading data from disk, handling any operations to access/change data during the plugin's life, and storing
 * data to disk.
 * <p>
 * Threads: the loaded accounts are changed on the client thread. Every other thread (sidebar readers, sync, the EDT)
 * reads them through an immutable map that is replaced on each change ({@link #accountsForSync}), so iterating it never
 * races an account being added or reloaded. The regular save copies an account on the client thread and serializes
 * and writes the copy on the plugin's IO thread ({@link #storeDataLater}), so a save never walks a list the client
 * thread is changing.
 */
@Slf4j
public class DataHandler {
    /** Write markers older than this are stale: the write's directory event came and went. */
    private static final long WRITE_MARKER_MS = 30_000;
    /** How long a save from another thread waits for the client thread to finish copying an account. */
    private static final long SNAPSHOT_WAIT_MS = 10_000;
    private static final String ACCOUNT_WIDE_FILE = "accountwide";

    FlippingPlugin plugin;
    private volatile AccountWideData accountWideData;
    private BackupCheckpoints backupCheckpoints;
    /** Copy-on-write: replaced, never changed in place (see {@link #putAccount}). */
    private volatile Map<String, AccountData> accountSpecificData = Collections.emptyMap();
    private final Object accountsLock = new Object();
    private volatile boolean accountWideDataChanged = false;
    //marked from the client thread (and the EDT), saved from the IO thread too
    private final Set<String> accountsWithUnsavedChanges = ConcurrentHashMap.newKeySet();
    /**
     * Files this client just wrote (name → until when): the directory watcher doesn't reload its own writes. One marker
     * per file, so saving several accounts at once doesn't make the watcher reload (and drop the newer in-memory offers
     * of) all but the last one.
     */
    private final Map<String, Long> ownWrites = new ConcurrentHashMap<>();
    /**
     * Accounts whose v1 file 2.0 writes (W3: upgraded, dual-written until confirmed, then left as it is). 1.x never
     * saves them: its copy would drop what only 2.0 recorded. See {@link #handOver} / {@link #giveBack}.
     */
    private final Set<String> ownedBy2 = ConcurrentHashMap.newKeySet();
    /** Serializes 1.x file writes with the hand-over, so no 1.x save lands after 2.0 took a file. Held while writing. */
    private final Object saveLock = new Object();
    /**
     * Guards the save bookkeeping: {@link #ownedBy2} changes, {@link #pendingWrites}, {@link #snapshotting}. Never held
     * while writing or serializing, so the client thread taking it never waits on the disk. Taken after saveLock.
     */
    private final Object stateLock = new Object();
    /** Copies taken on the client thread that the IO thread hasn't written yet. Guarded by stateLock. */
    private final Map<FileKey, Object> pendingWrites = new HashMap<>();
    /** Accounts the client thread is copying right now (dirty mark taken, copy not queued yet). Guarded by stateLock. */
    private final Set<String> snapshotting = new HashSet<>();
    /** Set while another history folder is being read: nothing of the folder being left is saved meanwhile. */
    private volatile boolean savesHeld;
    /** Files 2.0 is about to write (name → until when): the directory watcher must not reload them. */
    private final Map<String, Long> writesBy2 = new ConcurrentHashMap<>();

    public DataHandler(FlippingPlugin plugin) {
        this.plugin = plugin;
    }

    public AccountWideData viewAccountWideData() {
        return accountWideData;
    }

    public AccountWideData getAccountWideData() {
        accountWideDataChanged = true;
        return accountWideData;
    }

    public void addAccount(String displayName) {
        log.info("adding {} to data handler", displayName);
        AccountData accountData = new AccountData();
        accountData.prepareForUse(plugin);
        putAccount(displayName, accountData);
    }

    public void deleteAccount(String displayName) {
        log.info("deleting account: {}", displayName);
        removeAccount(displayName);
        synchronized (stateLock) {
            //a save marked or queued before the delete would write the file again
            accountsWithUnsavedChanges.remove(displayName);
            pendingWrites.remove(new FileKey(plugin.tradePersister, displayName, false));
        }
        plugin.tradePersister.deleteFile(displayName + ".json");
    }

    /**
     * @return the display name of the loaded account with the given account id, if any
     */
    public String findAccountNameById(String accountId) {
        if (accountId == null) {
            return null;
        }
        for (Map.Entry<String, AccountData> entry : accountSpecificData.entrySet()) {
            if (accountId.equals(entry.getValue().getAccountId())) {
                return entry.getKey();
            }
        }
        return null;
    }

    /**
     * Moves an account's data to a new display name, used when an account changed its RSN. The data is stored
     * under the new name before the old file is deleted, so a failure can't lose it.
     */
    public void renameAccount(String oldName, String newName) {
        AccountData data = accountSpecificData.get(oldName);
        if (data == null || accountSpecificData.containsKey(newName)) {
            return;
        }
        if (ownedBy2.contains(oldName)) {
            throw new IllegalStateException("2.0 writes " + oldName + ".json: use renameOwnedAccount");
        }
        log.info("account {} was renamed to {}, moving its data", oldName, newName);
        data.getTrades().forEach(item -> {
            item.setFlippedBy(newName);
            item.getHistory().setOfferMadeBy(newName);
        });
        moveAccount(oldName, newName, data);
        accountsWithUnsavedChanges.remove(oldName);
        synchronized (saveLock) {
            storeAccountData(newName);
        }
        try {
            // a capitalisation-only change names the same file on Windows/macOS: deleting the "old" one would delete
            // what was just written (review M10)
            if (plugin.tradePersister.sameFile(oldName + ".json", newName + ".json")) {
                log.info("{} and {} are the same file here; nothing to delete", oldName, newName);
                return;
            }
        } catch (java.io.IOException e) {
            log.warn("couldn't tell whether {}.json and {}.json are one file; keeping both", oldName, newName, e);
            return;
        }
        if (!plugin.tradePersister.getDirectory().joinSegment(newName + ".json").exists()) {
            log.warn("{}.json wasn't written; keeping {}.json", newName, oldName);
            return;
        }
        plugin.tradePersister.deleteFile(oldName + ".json");
    }

    /**
     * The rename of an account whose file 2.0 writes: 1.x renames its loaded copy only; 2.0 moves the file (see
     * V2Runtime.renamed), then {@link #renameDone} settles who owns what. Both names are 2.0's meanwhile.
     *
     * @return false when there is nothing to rename
     */
    public boolean renameOwnedAccount(String oldName, String newName) {
        AccountData data = accountSpecificData.get(oldName);
        if (data == null || accountSpecificData.containsKey(newName) || !ownedBy2.contains(oldName)) {
            return false;
        }
        log.info("account {} was renamed to {}; 2.0 moves its file", oldName, newName);
        data.getTrades().forEach(item -> {
            item.setFlippedBy(newName);
            item.getHistory().setOfferMadeBy(newName);
        });
        synchronized (stateLock) {
            ownedBy2.add(newName);
        }
        moveAccount(oldName, newName, data);
        accountsWithUnsavedChanges.remove(oldName);
        return true;
    }

    /**
     * {@code moved}: 2.0 moved the file to the new name and writes it there. Otherwise the old file stays 2.0's
     * (untouched) and 1.x saves its copy under the new name, so nothing is lost either way.
     */
    public void renameDone(String oldName, String newName, boolean moved) {
        synchronized (saveLock) {
            synchronized (stateLock) {
                ownedBy2.remove(oldName);
                if (!moved) {
                    ownedBy2.remove(newName);
                    accountsWithUnsavedChanges.add(newName);
                }
            }
        }
    }

    /**
     * 2.0 takes an account's v1 file over: what 1.x changed and hasn't saved yet is saved first (2.0 re-imports it),
     * then 1.x stops writing the file. Any thread but the client thread; blocking (it waits for a copy the client
     * thread may be taking, and for the write).
     */
    public void handOver(String displayName) {
        synchronized (saveLock) {
            FileKey key = new FileKey(plugin.tradePersister, displayName, false);
            Object queued;
            boolean changed;
            synchronized (stateLock) {
                awaitSnapshots();
                queued = pendingWrites.remove(key);
                changed = accountSpecificData.containsKey(displayName) && accountsWithUnsavedChanges.remove(displayName);
                //from here on no copy of it is queued: the client thread checks this set under the same lock
                ownedBy2.add(displayName);
            }
            if (queued != null) {
                write(key, queued);
            }
            if (changed) {
                storeAccountData(displayName);
            }
        }
    }

    /**
     * 1.x writes the file again. {@code saveOwnCopy}: 1.x's loaded copy is the newest (a failed upgrade, 2.0 never
     * wrote the file), so it is saved; otherwise the caller reloads the file 2.0 wrote before anything saves it.
     */
    public void giveBack(String displayName, boolean saveOwnCopy) {
        synchronized (saveLock) {
            synchronized (stateLock) {
                ownedBy2.remove(displayName);
                if (saveOwnCopy) {
                    accountsWithUnsavedChanges.add(displayName);
                }
                else {
                    accountsWithUnsavedChanges.remove(displayName);
                }
            }
        }
    }

    /** Every file goes back to 1.x without a save (2.0 stopped; the loaded copies are reloaded or discarded). */
    public void giveBackAll() {
        synchronized (saveLock) {
            synchronized (stateLock) {
                for (String name : ownedBy2) {
                    accountsWithUnsavedChanges.remove(name);
                }
                ownedBy2.clear();
            }
        }
    }

    public boolean isOwnedBy2(String displayName) {
        return ownedBy2.contains(displayName);
    }

    public Set<String> ownedBy2() {
        return java.util.Collections.unmodifiableSet(new java.util.HashSet<>(ownedBy2));
    }

    /** 2.0 is about to rewrite this file: the next directory event for it is its own. */
    public void expectWriteBy2(String displayName) {
        writesBy2.put(displayName, System.currentTimeMillis() + WRITE_MARKER_MS);
    }

    /** True (once) when a directory event for this file is 2.0's own write. */
    public boolean wasWrittenBy2(String displayName) {
        Long until = writesBy2.remove(displayName);
        return until != null && until >= System.currentTimeMillis();
    }

    /** True (once) when a directory event for this file ({@code accountwide} included) is this client's own save. */
    public boolean wasWrittenByThisClient(String fileName) {
        Long until = ownWrites.remove(fileName);
        return until != null && until >= System.currentTimeMillis();
    }

    /** Another folder is loaded: markers of writes to the previous one mean nothing there. */
    public void forgetOwnWrites() {
        ownWrites.clear();
    }

    public Collection<AccountData> getAllAccountData() {
        Map<String, AccountData> accounts = accountSpecificData;
        accountsWithUnsavedChanges.addAll(accounts.keySet());
        return accounts.values();
    }

    public Collection<AccountData> viewAllAccountData() {
        return accountSpecificData.values();
    }

    //TODO this is a weird solution to the problem of having to know whether data changed...
    //TODO change it to something that perhaps takes a snapshot of data at plugin start and compares it to
    //TODO data at logout/plugin shutdown.
    //calls it if data is going to be updated,
    public AccountData getAccountData(String displayName) {
        accountsWithUnsavedChanges.add(displayName);
        return accountSpecificData.get(displayName);
    }

    //is called if account data just needs to be viewed, not updated
    public AccountData viewAccountData(String displayName) {
        return accountSpecificData.get(displayName);
    }

    /**
     * The loaded accounts, for the osrs.cloud sync, the sidebar and the live loop: an immutable map, replaced whenever
     * an account is added, removed or reloaded, so any thread may iterate it. The {@link AccountData} in it are the
     * live ones, changed on the client thread.
     */
    public Map<String, AccountData> accountsForSync() {
        return accountSpecificData;
    }

    /** The names of the loaded accounts, as of now (an immutable set). */
    public Set<String> getCurrentAccounts() {
        return accountSpecificData.keySet();
    }

    public void markDataAsHavingChanged(String displayName) {
        if (displayName.equals(FlippingPlugin.ACCOUNT_WIDE)) {
            accountWideDataChanged = true;
        }
        else {
            accountsWithUnsavedChanges.add(displayName);
        }
    }

    // ------------------------------------------------------------------ saving

    /**
     * The regular save (client thread): every changed account is copied now, on the thread that changes it, and the
     * copy is written on the plugin's IO thread. A failed write marks the account changed again, so the next save
     * retries it. Without the IO thread (stopped, or in tests) it saves at once instead.
     */
    public void storeDataLater() {
        PluginIo io = plugin.io();
        if (io == null || io.isClosed()) {
            storeData();
            return;
        }
        if (savesHeld) {
            log.debug("not saving: another history folder is being loaded");
            return;
        }
        TradePersister persister = plugin.tradePersister;
        for (String accountName : new ArrayList<>(accountsWithUnsavedChanges)) {
            synchronized (stateLock) {
                if (!accountsWithUnsavedChanges.remove(accountName) || ownedBy2.contains(accountName)) {
                    //2.0 writes this file (its dual-write carries the same offers)
                    continue;
                }
                snapshotting.add(accountName);
            }
            FileKey key = new FileKey(persister, accountName, false);
            AccountData copy = null;
            try {
                AccountData data = dataToStore(accountName);
                data.setLastStoredAt(Instant.now());
                copy = copyForSave(data, persister);
            }
            catch (RuntimeException e) {
                log.warn("couldn't copy {}'s trades for saving; trying again at the next save", accountName, e);
                accountsWithUnsavedChanges.add(accountName);
            }
            finally {
                synchronized (stateLock) {
                    snapshotting.remove(accountName);
                    if (copy != null) {
                        pendingWrites.put(key, copy);
                    }
                    stateLock.notifyAll();
                }
            }
            if (copy != null) {
                io.submit("saving " + accountName + "'s trades", () -> writePending(key));
            }
        }

        if (accountWideDataChanged) {
            accountWideDataChanged = false;
            FileKey key = new FileKey(persister, ACCOUNT_WIDE_FILE, true);
            try {
                AccountWideData copy = persister.copyViaJson(accountWideData, AccountWideData.class);
                synchronized (stateLock) {
                    pendingWrites.put(key, copy);
                }
                io.submit("saving the accountwide data", () -> writePending(key));
            }
            catch (RuntimeException e) {
                log.warn("couldn't copy the accountwide data for saving; trying again at the next save", e);
                accountWideDataChanged = true;
            }
        }
    }

    /**
     * Saves every changed account now, on the calling thread (shutdown, a hand-over, a rename, an explicit save).
     * Copies queued by {@link #storeDataLater} and not written yet are written first.
     */
    public void storeData() {
        log.debug("storing data");
        if (savesHeld) {
            log.debug("not saving: another history folder is being loaded");
            return;
        }
        synchronized (saveLock) {
            Map<FileKey, Object> queued;
            synchronized (stateLock) {
                awaitSnapshots();
                queued = new LinkedHashMap<>(pendingWrites);
                pendingWrites.clear();
            }
            queued.forEach(this::write);
        }
        if (accountsWithUnsavedChanges.size() > 0) {
            log.debug("accounts with unsaved changes are {}. Saving them.", accountsWithUnsavedChanges);
            //each name is removed before its save, so a change marked while saving is saved next time, not lost
            for (String accountName : new ArrayList<>(accountsWithUnsavedChanges)) {
                synchronized (saveLock) {
                    synchronized (stateLock) {
                        if (!accountsWithUnsavedChanges.remove(accountName) || ownedBy2.contains(accountName)) {
                            //2.0 writes this file (its dual-write carries the same offers)
                            continue;
                        }
                    }
                    plugin.getSelfCheckMetrics().time(SelfCheckMetrics.V1_SAVE, () -> storeAccountData(accountName));
                }
            }
        }

        if (accountWideDataChanged) {
            log.debug("accountwide data changed, saving it.");
            accountWideDataChanged = false;
            synchronized (saveLock) {
                try {
                    write(new FileKey(plugin.tradePersister, ACCOUNT_WIDE_FILE, true), accountWideData);
                }
                catch (RuntimeException e) {
                    log.warn("couldn't save the accountwide data; trying again at the next save", e);
                    accountWideDataChanged = true;
                }
            }
        }
    }

    /** IO thread: writes a copy queued by {@link #storeDataLater}, unless a synchronous save or a hand-over did. */
    private void writePending(FileKey key) {
        synchronized (saveLock) {
            Object copy;
            synchronized (stateLock) {
                copy = pendingWrites.remove(key);
            }
            if (copy != null) {
                write(key, copy);
            }
        }
    }

    /** Under saveLock. A failure is logged and marks the file changed again (if it is still this folder's). */
    private void write(FileKey key, Object data) {
        boolean current = key.persister == plugin.tradePersister;
        if (current) {
            markOwnWrite(key.name);
        }
        try {
            if (key.accountWide) {
                key.persister.writeToFile(key.name, data);
            }
            else {
                IOException[] failure = new IOException[1];
                plugin.getSelfCheckMetrics().time(SelfCheckMetrics.V1_SAVE, () -> {
                    try {
                        key.persister.writeToFile(key.name, data);
                    }
                    catch (IOException e) {
                        failure[0] = e;
                    }
                });
                if (failure[0] != null) {
                    throw failure[0];
                }
            }
        }
        catch (IOException | RuntimeException e) {
            log.warn("couldn't save {}.json; it is saved again at the next save", key.name, e);
            if (current) {
                ownWrites.remove(key.name);
                if (key.accountWide) {
                    accountWideDataChanged = true;
                }
                else {
                    markChangedUnlessOwned(key.name);
                }
            }
        }
    }

    /** Under saveLock: serializes and writes on the calling thread. */
    private void storeAccountData(String displayName)
    {
        try
        {
            AccountData data = dataToStore(displayName);
            markOwnWrite(displayName);
            data.setLastStoredAt(Instant.now());
            plugin.tradePersister.writeToFile(displayName, data);
        }
        catch (IOException | RuntimeException e)
        {
            log.warn("couldn't save {}'s trades; they are saved again at the next save", displayName, e);
            ownWrites.remove(displayName);
            markChangedUnlessOwned(displayName);
        }
    }

    private static final java.lang.reflect.Type SLOT_TIMERS =
        new com.google.gson.reflect.TypeToken<List<com.flippingutilities.ui.widgets.SlotActivityTimer>>(){}.getType();
    private static final java.lang.reflect.Type RECIPE_FLIP_GROUPS =
        new com.google.gson.reflect.TypeToken<List<com.flippingutilities.model.RecipeFlipGroup>>(){}.getType();

    /**
     * Client thread: a copy of everything the account's file holds, for the IO thread to write while the client thread
     * goes on changing the original. The history (the bulk) is cloned object by object, about twenty times faster than
     * serializing it here; the small parts without a faithful clone go through json. A field added to
     * {@link AccountData} must be copied here too (DataHandlerSaveTest checks every field).
     */
    static AccountData copyForSave(AccountData live, TradePersister persister) {
        AccountData copy = new AccountData();
        copy.setVersion(live.getVersion());
        Map<Integer, com.flippingutilities.model.OfferEvent> lastOffers = new LinkedHashMap<>();
        if (live.getLastOffers() != null) {
            live.getLastOffers().forEach((slot, offer) -> lastOffers.put(slot, offer == null ? null : offer.clone()));
        }
        copy.setLastOffers(live.getLastOffers() == null ? null : lastOffers);
        List<com.flippingutilities.model.FlippingItem> trades = new ArrayList<>(live.getTrades().size());
        for (com.flippingutilities.model.FlippingItem item : live.getTrades()) {
            trades.add(item.clone());
        }
        copy.setTrades(trades);
        copy.setSessionStartTime(live.getSessionStartTime());
        copy.setAccumulatedSessionTimeMillis(live.getAccumulatedSessionTimeMillis());
        copy.setLastSessionTimeUpdate(live.getLastSessionTimeUpdate());
        copy.setSlotTimers(persister.copyViaJson(live.getSlotTimers(), SLOT_TIMERS));
        copy.setRecipeFlipGroups(persister.copyViaJson(live.getRecipeFlipGroups(), RECIPE_FLIP_GROUPS));
        copy.setLastStoredAt(live.getLastStoredAt());
        copy.setLastModifiedAt(live.getLastModifiedAt());
        copy.setAccountId(live.getAccountId());
        copy.setSync(live.getSync().snapshot());
        return copy;
    }

    private AccountData dataToStore(String displayName) {
        AccountData data = accountSpecificData.get(displayName);
        if (data == null)
        {
            log.debug("for an unknown reason the data associated with {} has been set to null. Storing" +
                    "an empty AccountData object instead.", displayName);
            data = new AccountData();
        }
        return data;
    }

    private void markChangedUnlessOwned(String displayName) {
        synchronized (stateLock) {
            if (!ownedBy2.contains(displayName)) {
                accountsWithUnsavedChanges.add(displayName);
            }
        }
    }

    private void markOwnWrite(String fileName) {
        ownWrites.put(fileName, System.currentTimeMillis() + WRITE_MARKER_MS);
    }

    /** Under stateLock: waits (bounded) until the client thread has queued the copies it is taking. */
    private void awaitSnapshots() {
        long deadline = System.currentTimeMillis() + SNAPSHOT_WAIT_MS;
        while (!snapshotting.isEmpty()) {
            long left = deadline - System.currentTimeMillis();
            if (left <= 0) {
                log.warn("copying {} for saving is taking too long; saving without waiting for it", snapshotting);
                return;
            }
            try {
                stateLock.wait(left);
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    // ------------------------------------------------------------------ loading

    /** Startup: reads and prepares every file of the loaded folder (client thread, as preparing uses the item manager). */
    public void loadData() {
        log.debug("Loading data on startup");
        install(read(plugin.tradePersister));
    }

    /**
     * Leaving a history folder: nothing is saved until {@link #install} puts the other folder's data in place, so no
     * change made in between writes the previous folder's copy into the new folder.
     */
    void holdSaves() {
        savesHeld = true;
    }

    /** Every file of a history folder as read from disk, before {@link #install} prepares it. */
    static final class Loaded {
        final TradePersister persister;
        final BackupCheckpoints checkpoints;
        final AccountWideRead accountWide;
        final Map<String, AccountData> accounts;

        Loaded(TradePersister persister, BackupCheckpoints checkpoints, AccountWideRead accountWide,
               Map<String, AccountData> accounts) {
            this.persister = persister;
            this.checkpoints = checkpoints;
            this.accountWide = accountWide;
            this.accounts = accounts;
        }
    }

    /** The accountwide file as read, and whether defaults had to be filled in (then it is saved again). */
    static final class AccountWideRead {
        final AccountWideData data;
        final boolean defaultsSet;

        AccountWideRead(AccountWideData data, boolean defaultsSet) {
            this.data = data;
            this.defaultsSet = defaultsSet;
        }
    }

    /**
     * Reads every file of a history folder and backs up the accounts that are due for it. Any thread: big histories
     * take seconds to parse, so callers that can run it off the client thread do.
     */
    Loaded read(TradePersister persister) {
        BackupCheckpoints checkpoints = persister.fetchBackupCheckpoints();
        AccountWideRead accountWide = readAccountWideData(persister);
        Map<String, AccountData> accounts = fetchAllAccountData(persister);
        backupAllAccountData(persister, checkpoints, accounts);
        return new Loaded(persister, checkpoints, accountWide, accounts);
    }

    /** Client thread: prepares what {@link #read} returned and puts it in place of the loaded data. */
    void install(Loaded loaded) {
        try {
            backupCheckpoints = loaded.checkpoints;
            try {
                installAccountWideData(loaded.accountWide);
            }
            catch (RuntimeException e) {
                log.warn("couldn't load the accountwide data; loading the accounts anyway", e);
            }
            prepareAllAccountData(loaded.accounts);
        }
        finally {
            //whatever failed above, the folder's accounts replace the previous folder's (saving those into this folder
            //would mix the two histories) and saves resume
            synchronized (stateLock) {
                //marks of the previous folder's copies: those were saved before it was left, or are discarded with it
                accountsWithUnsavedChanges.clear();
                savesHeld = false;
            }
            publishAccounts(loaded.accounts);
        }
    }

    /**
     * Backups are taken from the files as read, before anything changed them (the copies aren't shared with any other
     * thread yet), so this can run off the client thread.
     */
    private void backupAllAccountData(TradePersister persister, BackupCheckpoints checkpoints,
                                      Map<String, AccountData> accounts) {
        log.debug("backing up account data");
        boolean backupCheckpointsChanged = false;
        for (String displayName : accounts.keySet()) {
            AccountData accountData = accounts.get(displayName);
            //the data could be empty because there was an exception when loading it (such as in fetchAccountData)
            //or perhaps there are legitimately no trades because it is a new file or the user reset their history. In
            //any of these cases, we shouldn't back it up as its useless to backup an empty AccountData and, even worse,
            //we may overwrite a previous backup with nothing.

            if (!accountData.getTrades().isEmpty() && checkpoints.shouldBackup(displayName, accountData.getLastStoredAt())) {
                try {
                    persister.writeToFile(displayName + ".backup", accountData);
                    checkpoints.getAccountToBackupTime().put(displayName, accountData.getLastStoredAt());
                    backupCheckpointsChanged = true;
                }
                catch (Exception e) {
                    log.warn("Couldn't backup account data for {}", displayName, e);
                }
            }
            else {
                log.debug("Not backing up data for {} as it's empty or it hasn't changed since last backup", displayName);
            }
        }
        if (backupCheckpointsChanged) {
            try {
                persister.writeToFile("backupCheckpoints.special", checkpoints);
            }
            catch (Exception e) {
                log.warn("couldn't store the backup checkpoints", e);
            }
        }
    }

    /** Any thread: the accountwide file as on disk, for {@link #installAccountWideData}. */
    AccountWideRead readAccountWideData(TradePersister persister) {
        try {
            log.debug("Fetching accountwide data");
            AccountWideData accountWideData = persister.loadAccountWideData();
            boolean didActuallySetDefaults = accountWideData.setDefaults();
            return new AccountWideRead(accountWideData, didActuallySetDefaults);
        }
        catch (Exception e) {
            log.warn("couldn't load accountwide data, setting defaults", e);
            AccountWideData accountWideData = new AccountWideData();
            accountWideData.setDefaults();
            return new AccountWideRead(accountWideData, true);
        }
    }

    /** Client thread: puts what {@link #readAccountWideData} returned in place. */
    void installAccountWideData(AccountWideRead read) {
        accountWideData = read.data;
        accountWideDataChanged = read.defaultsSet;
        if (plugin.getRecipeHandler().loadCustomRecipes(accountWideData)) {
            accountWideDataChanged = true;
        }
    }

    private void prepareAllAccountData(Map<String, AccountData> allAccountData) {
        for (String displayName : new ArrayList<>(allAccountData.keySet())) {
            AccountData accountData = allAccountData.get(displayName);
            try {
                accountData.startNewSession();
                accountData.prepareForUse(plugin);

                // Check if migration is needed and save immediately
                migrateIfNeeded(displayName, accountData);
            }
            catch (Exception e) {
                log.warn("Couldn't prepare account data for {}, setting default", displayName, e);
                AccountData newAccountData = new AccountData();
                newAccountData.startNewSession();
                try {
                    newAccountData.prepareForUse(plugin);
                }
                catch (Exception ex) {
                    //if this also threw it would propagate out of loadData() and abort plugin startup
                    log.warn("Couldn't prepare fresh account data for {} either; using it unprepared", displayName, ex);
                }
                allAccountData.put(displayName, newAccountData);
            }
        }
    }

    private void migrateIfNeeded(String displayName, AccountData accountData) throws IOException {
        if (!accountData.needsMigration()) {
            return;
        }
        log.info("Migrating account data for {} (version={}, trades={}, recipeFlips={})",
            displayName, accountData.getVersion(), accountData.getTrades().size(), accountData.getRecipeFlipGroups().size());
        plugin.tradePersister.createPreMigrationBackup(displayName);
        accountData.markMigrated();
        synchronized (saveLock) {
            markOwnWrite(displayName);
            plugin.tradePersister.writeToFile(displayName, accountData);
        }
        plugin.tradePersister.deletePreMigrationBackup(displayName);
        log.info("Migration complete for {}", displayName);
    }

    private Map<String, AccountData> fetchAllAccountData(TradePersister persister) {
        try {
            return persister.loadAllAccounts();
        }
        catch (Exception e) {
            log.warn("error propagated from tradePersister.loadAllAccounts() when fetching all account data, returning empty hashmap", e);
            return new HashMap<>();
        }
    }

    // Used by other components to set accountWideData on DataHandler
    public void loadAccountWideData() {
        installAccountWideData(readAccountWideData(plugin.tradePersister));
    }

    // Used by other components to set account data on DataHandler
    public void loadAccountData(String displayName) {
        log.info("loading data for {}", displayName);
        installAccount(displayName, readAccount(plugin.tradePersister, displayName));
    }

    /** Any thread (best off the client thread): one account's file as on disk, or its backup, for {@link #installAccount}. */
    AccountData readAccount(TradePersister persister, String displayName) {
        try {
            return persister.loadAccount(displayName);
        }
        catch (Exception e) {
            log.warn("couldn't load trades for {}", displayName, e);
            return new AccountData();
        }
    }

    /** Client thread (preparing uses the item manager): puts an account read by {@link #readAccount} in place. */
    void installAccount(String displayName, AccountData read) {
        putAccount(displayName, prepare(displayName, read));
    }

    private AccountData prepare(String displayName, AccountData accountData)
    {
        try {
            accountData.prepareForUse(plugin);

            // Check if migration is needed and save immediately
            migrateIfNeeded(displayName, accountData);
            return accountData;
        }
        catch (Exception e)
        {
            log.warn("couldn't load trades for {}", displayName, e);
            return new AccountData();
        }
    }

    // ------------------------------------------------------------------ the copy-on-write account map

    private void putAccount(String displayName, AccountData data) {
        synchronized (accountsLock) {
            Map<String, AccountData> next = new HashMap<>(accountSpecificData);
            next.put(displayName, data);
            accountSpecificData = Collections.unmodifiableMap(next);
        }
    }

    private void removeAccount(String displayName) {
        synchronized (accountsLock) {
            Map<String, AccountData> next = new HashMap<>(accountSpecificData);
            next.remove(displayName);
            accountSpecificData = Collections.unmodifiableMap(next);
        }
    }

    private void moveAccount(String oldName, String newName, AccountData data) {
        synchronized (accountsLock) {
            Map<String, AccountData> next = new HashMap<>(accountSpecificData);
            next.remove(oldName);
            next.put(newName, data);
            accountSpecificData = Collections.unmodifiableMap(next);
        }
    }

    private void publishAccounts(Map<String, AccountData> accounts) {
        synchronized (accountsLock) {
            accountSpecificData = Collections.unmodifiableMap(new HashMap<>(accounts));
        }
    }

    /** One file a save writes. The folder (its persister) is part of it: after a history switch the IO thread may still
     * write the folder that was left. */
    private static final class FileKey {
        final TradePersister persister;
        final String name;
        final boolean accountWide;

        FileKey(TradePersister persister, String name, boolean accountWide) {
            this.persister = persister;
            this.name = name;
            this.accountWide = accountWide;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof FileKey)) {
                return false;
            }
            FileKey other = (FileKey) o;
            return persister == other.persister && accountWide == other.accountWide && name.equals(other.name);
        }

        @Override
        public int hashCode() {
            return (System.identityHashCode(persister) * 31 + name.hashCode()) * 2 + (accountWide ? 1 : 0);
        }
    }
}
