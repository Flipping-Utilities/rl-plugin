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
 * Responsible for loading data from disk and handling any operations to access/change data during the plugin's life.
 * <p>
 * <b>Account files are read-only here (2.0, WP1).</b> 2.0 records every account in its own history, and the 1.x files
 * ({@code <name>.json}) are frozen at the upgrade: 1.x never writes, renames or deletes one (only 2.0's "write my 2.0
 * trades into the 1.x file" escape hatch does). The copies loaded here still feed the classic panels and the live
 * overlays, and keep changing in memory from the offer pipeline, but they are never saved: what they show can be
 * older than 2.0's history (a stale view is acceptable for the classic UI). Only the accountwide file (settings,
 * recipes) is saved.
 * <p>
 * Threads: the loaded accounts are changed on the client thread. Every other thread (sidebar readers, sync, the EDT)
 * reads them through an immutable map that is replaced on each change ({@link #accountsForSync}), so iterating it never
 * races an account being added or reloaded. The accountwide save copies the data on the client thread and writes the
 * copy on the plugin's IO thread ({@link #storeDataLater}).
 */
@Slf4j
public class DataHandler {
    /** Write markers older than this are stale: the write's directory event came and went. */
    private static final long WRITE_MARKER_MS = 30_000;
    private static final String ACCOUNT_WIDE_FILE = "accountwide";

    FlippingPlugin plugin;
    private volatile AccountWideData accountWideData;
    private BackupCheckpoints backupCheckpoints;
    /** Copy-on-write: replaced, never changed in place (see {@link #putAccount}). */
    private volatile Map<String, AccountData> accountSpecificData = Collections.emptyMap();
    private final Object accountsLock = new Object();
    private volatile boolean accountWideDataChanged = false;
    /**
     * Files this client just wrote (name → until when): the directory watcher doesn't reload its own writes (the
     * accountwide file; account files are never written here).
     */
    private final Map<String, Long> ownWrites = new ConcurrentHashMap<>();
    /** Serializes the accountwide writes. Held while writing. */
    private final Object saveLock = new Object();
    /** Guards {@link #pendingWrites}. Never held while writing or serializing. */
    private final Object stateLock = new Object();
    /** Copies taken on the client thread that the IO thread hasn't written yet. Guarded by stateLock. */
    private final Map<FileKey, Object> pendingWrites = new HashMap<>();
    /** Set while another history folder is being read: nothing of the folder being left is saved meanwhile. */
    private volatile boolean savesHeld;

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

    /**
     * Forgets an account's loaded copy. Its file stays: it is frozen (2.0 keeps it linked to the account's history);
     * removing an account's history is done in 2.0's Data screen.
     */
    public void deleteAccount(String displayName) {
        log.info("removing {} from the loaded accounts (its file stays as it is)", displayName);
        removeAccount(displayName);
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
     * Moves an account's loaded copy to a new display name, used when an account changed its RSN. The file isn't
     * touched here: 2.0 moves it with the account's history (V2Runtime.renamed).
     */
    public void renameAccount(String oldName, String newName) {
        AccountData data = accountSpecificData.get(oldName);
        if (data == null || accountSpecificData.containsKey(newName)) {
            return;
        }
        log.info("account {} was renamed to {}, moving its loaded copy", oldName, newName);
        data.getTrades().forEach(item -> {
            item.setFlippedBy(newName);
            item.getHistory().setOfferMadeBy(newName);
        });
        moveAccount(oldName, newName, data);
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
        return accountSpecificData.values();
    }

    public Collection<AccountData> viewAllAccountData() {
        return accountSpecificData.values();
    }

    /** An account's loaded copy, to change in memory (never saved: see the class comment). */
    public AccountData getAccountData(String displayName) {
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

    /** Only the accountwide data is saved; account copies stay in memory (see the class comment). */
    public void markDataAsHavingChanged(String displayName) {
        if (displayName.equals(FlippingPlugin.ACCOUNT_WIDE)) {
            accountWideDataChanged = true;
        }
    }

    // ------------------------------------------------------------------ saving

    /**
     * The regular save (client thread): the accountwide data, when it changed, is copied now and written on the
     * plugin's IO thread. A failed write marks it changed again, so the next save retries it. Without the IO thread
     * (stopped, or in tests) it saves at once instead. Account files are never written.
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
     * Saves the accountwide data now, on the calling thread (shutdown, an explicit save). A copy queued by
     * {@link #storeDataLater} and not written yet is written first.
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
                queued = new LinkedHashMap<>(pendingWrites);
                pendingWrites.clear();
            }
            queued.forEach(this::write);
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

    /** IO thread: writes a copy queued by {@link #storeDataLater}, unless a synchronous save did. */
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

    /** Under saveLock. A failure is logged and marks the data changed again (if it is still this folder's). */
    private void write(FileKey key, Object data) {
        if (!key.accountWide) {
            throw new IllegalStateException("1.x never writes an account file (" + key.name + ".json)");
        }
        boolean current = key.persister == plugin.tradePersister;
        if (current) {
            markOwnWrite(key.name);
        }
        try {
            key.persister.writeToFile(key.name, data);
        }
        catch (IOException | RuntimeException e) {
            log.warn("couldn't save {}.json; it is saved again at the next save", key.name, e);
            if (current) {
                ownWrites.remove(key.name);
                accountWideDataChanged = true;
            }
        }
    }

    private void markOwnWrite(String fileName) {
        ownWrites.put(fileName, System.currentTimeMillis() + WRITE_MARKER_MS);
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
            savesHeld = false;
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

                // an older format is brought up to date in memory (the file stays frozen)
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

    /** An older file format is brought up to date in memory only: the file itself stays as it is (frozen). */
    private void migrateIfNeeded(String displayName, AccountData accountData) {
        if (!accountData.needsMigration()) {
            return;
        }
        log.info("Migrating the loaded copy of {} (version={}, trades={}, recipeFlips={}); its file stays as it is",
            displayName, accountData.getVersion(), accountData.getTrades().size(), accountData.getRecipeFlipGroups().size());
        accountData.markMigrated();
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

            // an older format is brought up to date in memory (the file stays frozen)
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
