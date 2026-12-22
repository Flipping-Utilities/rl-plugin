# W9 settings, Data screen and W10 self-check (plugin side)

What this stream changed, the seams other streams fill in, and how to build a beta. Plan: `scratch/v2-poc/PLAN.md`
W9 (A2, A6, B5) and W10; rework detail in `REWORK.md` A2/A6.

## RuneLite config (A2)

`FlippingConfig`, in this order. Keys did not change (sections are display only), except where listed under
"Migration".

| Section | Settings (key) |
|---|---|
| Slots | Idle after (`tradeStagnationTime`), Slot timers (`slotTimersEnabled`), Coloured slot borders (`slotBordersEnabled`), timer colours (`slotTimerBuyTextColor`, `slotTimerSellTextColor`) |
| Trade tab | Classic sidebar (`classicSidebar`, W5; hidden `sidebarState`), Detailed item rows (`verboseView`), Potential profit from remaining limit (`remainingGELimitProfit`), ROI colour range (`roiGradientMax`) |
| Profit | 12 hour times (`twelveHourFormat`), Flip calculation (`flipAlgorithm`; hidden `hybridCutoverAt`) |
| Charts | `quickLookupEnabled`, `offerPageChartEnabled`, `priceGraphTimestep`, `priceGraphFitToData` |
| Hotkeys & offer setup | W11: `offerStripEnabled`, `undercutGp`, `undercutPercent`, `targetMarginPercent` |
| In-game | W11: `slotStatusEnabled`, `slotFooterEnabled`, `repriceEnabled`, `sessionHudEnabled`, `floatingProfitEnabled`, `geSearchLineEnabled`, `chartLinesEnabled` |
| Notifications | W11: `chatFlipLines`, `chatIdleLines`, `chatLimitResetLines`, `notifyOfferCompleted`, `notifySlotIdle`, `notifyOutbid` |
| Recipes | `includeNotedItems`, `includeUntradeableItems`, `defaultRecipeSort`, `defaultRecipeSortDirection` |
| **Privacy & sync** | Sync trades with osrs.cloud (`syncTrades`), Prices from osrs.cloud (`pricesFromOsrsCloud`), Allow osrs.cloud requests without login (`allowOsrsCloudWithoutLogin`), Self-check report (`selfCheckReport`), Donate anonymised history (`donateHistory`), Share live GE slots with osrs.cloud (`shareLiveSlots`, on by default: it gates the existing slot push) |
| osrs.cloud (advanced), closed | `siteUrl`, `convexUrl` |

Privacy & sync is **all off by default**:

- `syncTrades` now defaults to off. Agreeing to the osrs.cloud login dialog ("Logging in will submit your GE trades…")
  turns it on, so logging in still syncs, and nothing is sent before that agreement. (The key was never in a Hub release.)
- `pricesFromOsrsCloud` is the papi consent: the item page's `MarketSourceSelector` (W5, wired in `SidebarV2`) uses papi
  only when logged in **and** this is on. W5 first used `OsrsCloudAccess.isAllowed()` as consent, which is true for
  anyone logged in.
- `selfCheckReport` is `Beta builds only` (default) / `On` / `Off`. Not a checkbox, because RuneLite writes defaults
  to the profile on first run: a boolean defaulting to "on in beta" would stay on when a tester moves to the Hub
  build. `Beta builds only` keeps meaning "only while this is a beta build".
- `donateHistory` uploads nothing yet: the setting records consent, and testers send the file from
  Data > Export my history. See open questions.

### Removed

- Auto-Save section: `autoSaveEnabled`, `autoSaveInterval`, `showAutoSaveDisplay`, and the countdown in the Stats
  tab. 2.0 journals append on every event. Until the W1 journal takes over the 1.x file, the 1.x files are saved
  every 5 minutes for everyone (`FlippingPlugin.V1_SAVE_INTERVAL_MINUTES`, only accounts with changes, off the client
  thread), so the crash protection 1.x made opt-in is now always on.
- `marginCheckLoss` (already gone from the interface; its saved value is now cleaned up).
- Margin-check card sections: "price check buy/sell price" and "margin check profit each" (`Section.RETIRED_LABELS`),
  and the insta-buy/sell tracking behind them in `FlippingItem`. Saved card layouts drop those labels on load
  (`AccountWideData.setDefaults`).

### Migration (`v2/settings/ConfigMigration`)

Runs first in `startUp`, once per profile (hidden `configVersion`, now 1), through `ConfigManager`:

- **Unsets** the 2.0 removals above and the leftovers older releases never cleaned up (found in the `FlippingConfig`
  history on master): `autoFreezeMargin`, `outOfDateWarning`, `storeTradeHistory`, `favoriteSearchCode`,
  `multiAccTracking`, `showTax`, `subInfoFont`, `test`, `wikiAutoRefresh`, `dataSource`, `storageType`,
  `sqliteMaintenance`.
- **Renames** `priceGraphEnabled` → `quickLookupEnabled`. That rename happened in a004b289 without a migration, so
  people who had turned the quick-look chart off got it back. The old value wins when the new key is unset or holds
  its default (RuneLite stored the default on first run); a value chosen under the new name is kept.

A test fails if a retired key is still declared, if a rename target is missing, or if a visible setting is outside
the planned sections. Rule for later changes: never rename or remove a key without an entry here and a version bump.

## Data screen (A2 / A6 / B5)

`v2/data/ui/DataScreen`, a 225 px panel per account. It replaces the 1.x `SettingsPanel` (deleted; it was no longer
reachable). The classic sidebar opens it from the gear in the header, which is now one row: profile button, account
selector, gear. The GitHub / Twitter / Discord row moved to Data > About. The 2.0 sidebar opens the same panel in a window from
About > "Data, export and backup…" (`SidebarHost.openData`). W5's About screen keeps the community links there.

Renders (offscreen, `DataScreenRenderTest` / `DataScreenPreview`):
[this build](renders/w9/01-data-today.png), [with W1–W3](renders/w9/02-data-v2.png),
[group preview + toast](renders/w9/03-data-group-preview-and-toast.png).

| Section | What | Backed by today | Seam |
|---|---|---|---|
| Upgrade to 2.0 | state, one-line detail, "Looks right, switch to 2.0" while the upgrade waits (the sidebar card's same action), Redo setup… | "Not upgraded yet", button disabled | W3: `DataModel.migration`, `confirmUpgrade` (`V2Runtime.confirm`), `redoSetup` |
| Old file | 1.x file name, in use / kept up to date until you confirm / no longer written since… | "in use, the only copy" + last save | W1: `DataModel.v1File` (dual-write state) |
| Account group | one group per account; changing it shows a previewed recalculation with Apply / Cancel | disabled: "Groups come with the 2.0 storage" | W2: `groups`, `previewGroupChange`, `applyGroupChange` |
| Standing rules | list with Turn off; reverting past changes happens in Changes | empty state | W2: `rules`, `turnOffRule` |
| Export & backup | CSV (trades / fills / transactions × period), Back up… / Restore…, a pointer to the GE History tab, Export my history… | CSV over the 1.x files (`V1HistoryCsv`: trades and flips; fills disabled), backup disabled | W1: `DataModel.csv()` over records, `backup`, `restore` |
| Delete account | the only confirm dialog: Export first… / Delete / Cancel; blocked for the logged-in account | `FlippingPlugin.deleteAccount` | W1: delete the journal folder too |
| About | version + channel, Discord, GitHub, Twitter, website | — | — |

Each section is a folding card whose header shows its status ("Upgrade to 2.0 · review and confirm", "Account group ·
Mains (2)"). Only sections that need attention (an upgrade to confirm or set up, a failed one, a pending group change)
start open, so the screen reads as a summary first. A pending group change shows the chosen group in the combo with a
"Not applied yet" preview. A disabled delete button is grey like any disabled button (the reason is its tooltip and
the line under it), not red. Card sub-headings are near-white and key labels grey; links are light underlined text.

Rules followed: no confirm dialogs except delete; results show in the sidebar's toast, pinned to the bottom; all file
work runs on the plugin executor; accounts are keyed by account hash when known (`Account.key`), with the RSN shown.
Vocabulary: no lot / pool / rematch in the copy.

Periods (`DataPeriod`): All time, Today, This week (Monday start), This month, This year, Last year, Last 7 days,
Last 30 days, in the user's time zone.

CSV columns. Trades: `time_utc, account, item_id, item, side, state, quantity, price_each, total_gp, trade_id`.
Transactions (1.x flips until W2): `time_utc, account, item_id, item, quantity, buy_each, sell_each_after_tax,
tax_each, profit_gp, open`. RFC 4180 quoting; text a spreadsheet would run as a formula is prefixed with `'`.

### GE history tab: add untracked trades

`GeHistoryDedup` + `GeHistoryImport`. The tab shows the last completed offers without times, so an entry is matched on
item, side, quantity filled and pre-tax price each, as a **multiset** against the account's 40 most recent finished
trades: three identical entries and two tracked trades leave exactly one untracked. Untracked entries come ticked,
tracked ones are marked "Already in your history". Adding re-runs the match against the store as it is right then and
writes min(ticked, untracked) per distinct entry, so a double click or a second import adds nothing.
W1 seam: `GeHistoryImport.recentTracked` / `add` (today `FlippingPlugin.addSelectedGeTabOffers`); imported trades
should be written with origin "imported".

Known limit: an identical trade older than the window can't hide a new one, but an identical one inside the window
can, and the user can't force it. Acceptable for a 20-entry tab; revisit if testers hit it.

## Self-check report (W10)

`v2/selfcheck`. Contract: prices.osrs.cloud `docs/plugin-selfcheck.md` (schema 1, `POST {siteUrl}/api/plugin/v1/selfcheck`).

- **Install id**: random UUID in `.runelite/flipping/selfcheck.special.json` (older builds: `selfcheck.json`, moved once, since 1.x read it as an account), made on first use. Not a config key, because
  RuneLite syncs config between computers. Never derived from an account.
- **When**: checked every 15 min (first after 10), sent when a day has passed since the last report; plus 30 s after
  a corruption event (`SelfCheckReporter.onCorruption()`), at most once an hour. A failed report is dropped, not
  retried; storage counts stay pending until a report is accepted. (The site doc suggests hourly + at shutdown; the
  plan asks for daily + on corruption, which is what's implemented.)
- **Gate**: `selfCheckReport` × build channel (see below). Off = nothing is sent and counters are discarded.
- **Content**: plugin version, channel, game (`osrs` / `osrs-hc`), RuneLite and Java versions, OS family, uptime,
  account count, invariant counts, timings (count, p50, p95, max), heap, storage deltas. No names, hashes, items,
  prices or trades: there's no field for them, and every name goes through the site's metric-name pattern
  (`SelfCheckMetrics.NAME`), anything else is dropped.
- **Seams**:
  - W2: `SelfCheckMetrics.invariant(name, passed)` / `invariants(name, passed, failed)`; timings `ledger.replay`,
    `ledger.preview` via `timing()` / `time()`.
  - W1: timings `ledger.load`, `store.save`; `StorageCounters` (mapping from `StorageHealth.Event` in its javadoc) via
    `SelfCheckReporter.setStorage`, and `onCorruption()` on each corruption event.
  - Recorded today: `v1.load` (startup load) and `v1.save` (each account file save).
- Tests check the payload against a Java mirror of the site's zod schema (`SelfCheckSchema`, stricter: unknown fields
  fail), the daily cadence, the hourly corruption cap, delta bookkeeping and that names never leak.

## Build channel

`v2/settings/BuildInfo` reads `com/flippingutilities/build-info.properties`. The file is committed with literal values
(`version=<same as build.gradle>`, `channel=release`) because the Plugin Hub packager replaces build.gradle
(`build=standard` in runelite-plugin.properties), so `processResources` never runs there. A Gradle build only
overrides the two lines: version from build.gradle, channel from `-Pchannel` (empty = from the version suffix).
`BuildInfoResourceTest` fails if the file holds a placeholder or a version that differs from build.gradle and
runelite-plugin.properties.

| Build | Command | Channel |
|---|---|---|
| Plugin Hub | (Hub packager, no flags, committed file) | `release` |
| Local / CI jar | `./gradlew jar` | `release` (version without suffix) |
| Beta for testers (sideloaded jar) | `./gradlew jar -Pchannel=beta` | `beta` |
| Version suffix | `version = '2.0.0-beta.3'` in build.gradle | `beta` (`-dev` / `SNAPSHOT` → `dev`) |
| IDE run without Gradle resources | — | `release` (the committed file) |

`-Pchannel` wins over the suffix. A placeholder that somehow survived still reads as `dev`, which keeps the self-check
off by default.

## Export my history (W10)

Data > Export my history… writes every account's 1.x file as anonymised JSONL (`AnonymisedHistoryExport`): a header
line, one line per item (`{"kind":"item","account":"account-1","item":{…}}`), one line per account with the other
top-level fields. The file is streamed and kept as written (both time encodings, old field names, duplicates: what
the converter must survive). Removed: account names (file name → `account-N`; `fB`, sync outbox, slot timers), free
text notes (`n`), and the account hash (`accountId` → a random id per account, new on every export).

## Fuzzed v1 generator (W10, test utility)

`src/test/.../v2/fixtures/V1FuzzGenerator.generate(seed, trades)` → an odd but loadable 1.x account file and the
count of each quirk injected: both `Instant` encodings, missing uuids, duplicate offers, GE-history double imports,
two snapshots of one trade, stuck orders, 2020 field names (`qSLQ`, `vSQ`, `vFO`, `mCBP`…, `sH`), missing
`tradeStartedAt` / `fB`, offline fills and floored prices. Every file loads with the 1.x model (tested), so W1/W3 can
assert their converter on the same input 1.x reads.

## Open questions

1. History donation: the setting exists, but there is no upload endpoint. Upload the anonymised export to
   prices.osrs.cloud when `donateHistory` is on, or keep it manual (testers send the file)?
2. The self-check cadence differs from the site doc (daily vs hourly + shutdown). Fine as is, or update the doc?
3. `syncTrades` default off + turned on by the login consent: OK, or should the login dialog offer sync and papi as
   two separate choices (B4 "offered together once")?
4. Groups setup creates no groups yet (the combo lists existing ones). Should creating a group live in Data, or in
   the W5 account selector?
