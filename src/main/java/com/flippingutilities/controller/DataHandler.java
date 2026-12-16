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

import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.AccountWideData;
import com.flippingutilities.model.BackupCheckpoints;
import lombok.extern.slf4j.Slf4j;

import java.time.Instant;
import com.flippingutilities.v2.selfcheck.SelfCheckMetrics;
import java.util.*;

/**
 * Responsible for loading data from disk, handling any operations to access/change data during the plugin's life, and storing
 * data to disk.
 */
@Slf4j
public class DataHandler {
    FlippingPlugin plugin;
    private AccountWideData accountWideData;
    private BackupCheckpoints backupCheckpoints;
    private Map<String, AccountData> accountSpecificData = new HashMap<>();
    private boolean accountWideDataChanged = false;
    //written from the client thread, saved from the periodic save on the executor too (see FlippingPlugin.startV1Saves)
    private final Set<String> accountsWithUnsavedChanges = java.util.concurrent.ConcurrentHashMap.newKeySet();
    public String thisClientLastStored;
    /**
     * Accounts whose v1 file 2.0 writes (W3: upgraded, dual-written until confirmed, then left as it is). 1.x never
     * saves them: its copy would drop what only 2.0 recorded. See {@link #handOver} / {@link #giveBack}.
     */
    private final Set<String> ownedBy2 = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Serializes 1.x saves with the hand-over, so no 1.x save lands after 2.0 took a file. */
    private final Object saveLock = new Object();
    /** Files 2.0 is about to write (name → until when): the directory watcher must not reload them. */
    private final Map<String, Long> writesBy2 = new java.util.concurrent.ConcurrentHashMap<>();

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
        accountSpecificData.put(displayName, accountData);
    }

    public void deleteAccount(String displayName) {
        log.info("deleting account: {}", displayName);
        accountSpecificData.remove(displayName);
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
        accountSpecificData.remove(oldName);
        accountSpecificData.put(newName, data);
        accountsWithUnsavedChanges.remove(oldName);
        storeAccountData(newName);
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
        ownedBy2.add(newName);
        accountSpecificData.remove(oldName);
        accountSpecificData.put(newName, data);
        accountsWithUnsavedChanges.remove(oldName);
        return true;
    }

    /**
     * {@code moved}: 2.0 moved the file to the new name and writes it there. Otherwise the old file stays 2.0's
     * (untouched) and 1.x saves its copy under the new name, so nothing is lost either way.
     */
    public void renameDone(String oldName, String newName, boolean moved) {
        synchronized (saveLock) {
            ownedBy2.remove(oldName);
            if (!moved) {
                ownedBy2.remove(newName);
                accountsWithUnsavedChanges.add(newName);
            }
        }
    }

    /**
     * 2.0 takes an account's v1 file over: what 1.x changed and hasn't saved yet is saved first (2.0 re-imports it),
     * then 1.x stops writing the file. Any thread; blocking.
     */
    public void handOver(String displayName) {
        synchronized (saveLock) {
            if (accountSpecificData.containsKey(displayName) && accountsWithUnsavedChanges.remove(displayName)) {
                storeAccountData(displayName);
            }
            ownedBy2.add(displayName);
        }
    }

    /**
     * 1.x writes the file again. {@code saveOwnCopy}: 1.x's loaded copy is the newest (a failed upgrade, 2.0 never
     * wrote the file), so it is saved; otherwise the caller reloads the file 2.0 wrote before anything saves it.
     */
    public void giveBack(String displayName, boolean saveOwnCopy) {
        synchronized (saveLock) {
            ownedBy2.remove(displayName);
            if (saveOwnCopy) {
                accountsWithUnsavedChanges.add(displayName);
            }
            else {
                accountsWithUnsavedChanges.remove(displayName);
            }
        }
    }

    /** Every file goes back to 1.x without a save (2.0 stopped; the loaded copies are reloaded or discarded). */
    public void giveBackAll() {
        synchronized (saveLock) {
            for (String name : ownedBy2) {
                accountsWithUnsavedChanges.remove(name);
            }
            ownedBy2.clear();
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
        writesBy2.put(displayName, System.currentTimeMillis() + 30_000);
    }

    /** True (once) when a directory event for this file is 2.0's own write. */
    public boolean wasWrittenBy2(String displayName) {
        Long until = writesBy2.remove(displayName);
        return until != null && until >= System.currentTimeMillis();
    }

    public Collection<AccountData> getAllAccountData() {
        accountsWithUnsavedChanges.addAll(accountSpecificData.keySet());
        return accountSpecificData.values();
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
     * The live map of loaded accounts, for the osrs.cloud sync. Only use it on the client thread.
     */
    public Map<String, AccountData> accountsForSync() {
        return accountSpecificData;
    }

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

    public void storeData() {
        log.debug("storing data");
        if (accountsWithUnsavedChanges.size() > 0) {
            log.debug("accounts with unsaved changes are {}. Saving them.", accountsWithUnsavedChanges);
            //each name is removed before its save, so a change marked while saving is saved next time, not lost
            for (String accountName : new ArrayList<>(accountsWithUnsavedChanges)) {
                synchronized (saveLock) {
                    if (!accountsWithUnsavedChanges.remove(accountName) || ownedBy2.contains(accountName)) {
                        //2.0 writes this file (its dual-write carries the same offers)
                        continue;
                    }
                    plugin.getSelfCheckMetrics().time(SelfCheckMetrics.V1_SAVE, () -> storeAccountData(accountName));
                }
            }
        }

        if (accountWideDataChanged) {
            log.debug("accountwide data changed, saving it.");
            storeData("accountwide", accountWideData);
            accountWideDataChanged = false;
        }
    }

    public void loadData() {
        log.debug("Loading data on startup");
        backupCheckpoints = plugin.tradePersister.fetchBackupCheckpoints();
        accountWideData = fetchAccountWideData();
        if (plugin.getRecipeHandler().loadCustomRecipes(accountWideData)) {
            accountWideDataChanged = true;
        }
        accountSpecificData = fetchAndPrepareAllAccountData();
        backupAllAccountData();
    }
    
    private void backupAllAccountData() {
        log.debug("backing up account data");
        boolean backupCheckpointsChanged = false;
        for (String displayName : accountSpecificData.keySet()) {
            AccountData accountData = accountSpecificData.get(displayName);
            //the data could be empty because there was an exception when loading it (such as in fetchAccountData)
            //or perhaps there are legitimately no trades because it is a new file or the user reset their history. In
            //any of these cases, we shouldn't back it up as its useless to backup an empty AccountData and, even worse, 
            //we may overwrite a previous backup with nothing.

            if (!accountData.getTrades().isEmpty() && backupCheckpoints.shouldBackup(displayName, accountData.getLastStoredAt())) {
                try { 
                    plugin.tradePersister.writeToFile(displayName + ".backup", accountData);
                    backupCheckpoints.getAccountToBackupTime().put(displayName, accountData.getLastStoredAt());
                    backupCheckpointsChanged = true;
                }
                catch (Exception e) {
                    log.warn("Couldn't backup account data for {} due to {}", displayName, e);
                }
            }
            else {
                log.debug("Not backing up data for {} as it's empty or it hasn't changed since last backup", displayName);
            }
        }
        if (backupCheckpointsChanged) {
            storeData("backupCheckpoints.special", backupCheckpoints);
        }
    }

    private AccountWideData fetchAccountWideData() {
        try {
            log.debug("Fetching accountwide data");
            AccountWideData accountWideData = plugin.tradePersister.loadAccountWideData();
            boolean didActuallySetDefaults = accountWideData.setDefaults();
            accountWideDataChanged = didActuallySetDefaults;
            return accountWideData;
        }
        catch (Exception e) {
            log.warn("couldn't load accountwide data, setting defaults", e);
            AccountWideData accountWideData = new AccountWideData();
            accountWideData.setDefaults();
            accountWideDataChanged = true;
            return accountWideData;
        }
    }

    private Map<String, AccountData> fetchAndPrepareAllAccountData()
    {
        Map<String, AccountData> accounts = fetchAllAccountData();
        prepareAllAccountData(accounts);
        return accounts;
    }

    private void prepareAllAccountData(Map<String, AccountData> allAccountData) {
        for (String displayName : allAccountData.keySet()) {
            AccountData accountData = allAccountData.get(displayName);
            try {
                accountData.startNewSession();
                accountData.prepareForUse(plugin);
                
                // Check if migration is needed and save immediately
                if (accountData.needsMigration()) {
                    log.info("Migrating account data for {} (version={}, trades={}, recipeFlips={})", 
                        displayName, accountData.getVersion(), accountData.getTrades().size(), accountData.getRecipeFlipGroups().size());
                    plugin.tradePersister.createPreMigrationBackup(displayName);
                    accountData.markMigrated();
                    plugin.tradePersister.writeToFile(displayName, accountData);
                    plugin.tradePersister.deletePreMigrationBackup(displayName);
                    log.info("Migration complete for {}", displayName);
                }
            }
            catch (Exception e) {
                log.warn("Couldn't prepare account data for {} due to {}, setting default", displayName, e);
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

    private Map<String, AccountData> fetchAllAccountData() {
        try {
            return plugin.tradePersister.loadAllAccounts();
        }
        catch (Exception e) {
            log.warn("error propagated from tradePersister.loadAllAccounts() when fetching all account data, returning empty hashmap", e);
            return new HashMap<>();
        }
    }

    // Used by other components to set accountWideData on DataHandler
    public void loadAccountWideData() {
        accountWideData = fetchAccountWideData();
        if (plugin.getRecipeHandler().loadCustomRecipes(accountWideData)) {
            accountWideDataChanged = true;
        }
    }
    
    // Used by other components to set account data on DataHandler
    public void loadAccountData(String displayName) {
        log.info("loading data for {}", displayName);
        accountSpecificData.put(displayName, fetchAccountData(displayName));
    }

    private AccountData fetchAccountData(String displayName)
    {
        try {
            AccountData accountData = plugin.tradePersister.loadAccount(displayName);
            accountData.prepareForUse(plugin);
            
            // Check if migration is needed and save immediately
            if (accountData.needsMigration()) {
                log.info("Migrating account data for {} (version={}, trades={}, recipeFlips={})", 
                    displayName, accountData.getVersion(), accountData.getTrades().size(), accountData.getRecipeFlipGroups().size());
                plugin.tradePersister.createPreMigrationBackup(displayName);
                accountData.markMigrated();
                plugin.tradePersister.writeToFile(displayName, accountData);
                plugin.tradePersister.deletePreMigrationBackup(displayName);
                log.info("Migration complete for {}", displayName);
            }
            
            return accountData;
        }
        catch (Exception e)
        {
            log.warn("couldn't load trades for {}, e = " + e, displayName);
            return new AccountData();
        }
    }

    private void storeAccountData(String displayName)
    {
        try
        {
            AccountData data = accountSpecificData.get(displayName);
            if (data == null)
            {
                log.debug("for an unknown reason the data associated with {} has been set to null. Storing" +
                        "an empty AccountData object instead.", displayName);
                data = new AccountData();
            }
            thisClientLastStored = displayName;
            data.setLastStoredAt(Instant.now());
            plugin.tradePersister.writeToFile(displayName, data);
        }
        catch (Exception e)
        {
            log.warn("couldn't store trades, error = " + e);
        }
    }

    private void storeData(String fileName, Object data) {
        try {
            plugin.tradePersister.writeToFile(fileName, data);
        }
        catch (Exception e) {
            log.warn("couldn't store data to {} bc of {}",fileName, e);
        }
    }
}
