# Settings, osrs.cloud, Backup and data; the self-check

Where everything a player can set is, and what each page promises. Render the pages with `./gradlew renderSettings -Pout=<dir>`.

Every option has **one** place:

| Where | What |
|---|---|
| Settings (the gear in the sidebar's header), `SettingsScreen` | the list of the places below, links, what the colours mean, the version |
| RuneLite's settings of the plugin ("In-game options"), `FlippingConfig` | what the plugin shows in the game, chat and notifications, the charts, the clock |
| osrs.cloud (the cloud button in the header), `CloudScreen` | the sign-in, how the sync does, a switch for each thing that is sent |
| Backup and data, `DataScreen` | per account: backup, restore, spreadsheet, delete, bring back, the 1.x file |
| Offer hotkeys, Custom recipes | their own pages, saved with the profile's options (`accountwide.json`) |

## RuneLite config

Keys never change; sections and names may. Hidden keys are set on a sidebar page or are state.

| Section | Settings (key) |
|---|---|
| GE slots | Status icon (`slotStatusEnabled`), Profit and time (`slotFooterEnabled`), Coloured borders (`slotBordersEnabled`), Idle after (`tradeStagnationTime`), Re-price button (`repriceEnabled`), Price chart on hover (`quickLookupEnabled`) |
| Offer screen | Price and quantity chips (`offerStripEnabled`), Undercut by gp / % (`undercutGp`, `undercutPercent`), Profit target (`targetMarginPercent`), Price chart (`offerPageChartEnabled`) |
| Charts and clock | Time range (`priceGraphTimestep`), Fit to prices (`priceGraphFitToData`), Your prices on the chart (`chartLinesEnabled`), 12-hour clock (`twelveHourFormat`) |
| Also in the game | Session box (`sessionHudEnabled`), GE search results (`geSearchLineEnabled`), Floating profit (`floatingProfitEnabled`) |
| Chat messages | Each flip (`chatFlipLines`), GE limit resets (`chatLimitResetLines`), Offer goes idle (`chatIdleLines`) |
| Notifications | Offer completed (`notifyOfferCompleted`), Outbid or undercut (`notifyOutbid`), Offer goes idle (`notifySlotIdle`) |
| hidden, on the osrs.cloud page | `syncTrades`, `shareLiveSlots`, `pricesFromOsrsCloud`, `selfCheckReport` |
| hidden, development and state | the site's address, `sidebarState`, `configVersion` |

- **12-hour clock** is 1.x's setting, on by default as it was there. Every time of day goes through `utilities.ClockTime`: charts
  in the game and in the sidebar, the sidebar's lists, the sign-in code. Lengths of time ("2h14") don't change.
- **"In-game options" opens RuneLite's page** by posting the event of an overlay's "Configure" menu entry
  (`FlippingPlugin.openPluginSettings`): plugins have no other way to it.
- `selfCheckReport` is `Beta builds only` (default) / `On` / `Off` in the profile and one switch on the page. RuneLite writes
  defaults to the profile on first run: a boolean that is on in a beta would stay on when a tester moves to the Hub build.

### Migration (`v2/settings/ConfigMigration`)

Runs first in `startUp`, once per profile (hidden `configVersion`), through `ConfigManager`:

- **Unsets** the betas' own keys and the leftovers older releases never cleaned up.
- **Leaves** the 1.x settings 2.0 doesn't read (`REMOVED_IN_2_0`): the Plugin Hub release reads them from the same profile.
- **Renames** `priceGraphEnabled` → `quickLookupEnabled`. The old value wins when the new key is unset or holds its default.
- **Splits** (`splitSlotSwitch`, once) 1.x's switch for the enhanced GE slots, which was in its login window and is kept with the
  profile's options: whoever had it off keeps the borders and the chart on hover off (the regular history folder decides). The switch itself stays for a 1.x client.

A test fails if a retired key is still declared, if a rename target is missing, or if a visible setting is outside
the planned sections. Rule for later changes: never rename or remove a key without an entry here and a version bump.

## osrs.cloud

`controller.CloudAccount` makes the page's snapshot (`CloudSnapshot`) from `OsrsCloudSession`, the sync and the settings.

- **What is sent stands next to the button that sends it**, with the Plugin Hub's words about third parties, so no dialog asks
  again. Nothing is sent before a sign-in, apart from the health report if it is on. Signing in turns "Sync trades" on,
  unless the player switched it off before (`syncTradesTurnedOff`): then the page says that it stays off.
- **States**: signed out (and why: the code ran out, refused on the site, no connection, the sign-in ran out, signed out in another
  window), asking for a code, the code to approve, then how the sync does: first sync later, syncing, synced, synced by the
  other RuneLite window, no connection, the site has a problem, the plugin is too old, off. `CloudWords` has one word for the header,
  one line for the page, and says that trades are safe on this computer when the sync isn't working.
- **No token is ever shown or logged** (`SecretsStayOutOfLogsTest`): not in an exception, not in a `toString`.
- **It is the only sign-in.** 1.x's token login for the Flopper bot is gone, and with it every call to `api.osrs.cloud`. The token
  1.x saved (`jwt` in `accountwide.json`) goes back into the file as it was read, for a player who returns to 1.x; nothing reads it.

## Backup and data

`DataScreen` over `DataSource` (`v2.runtime.LedgerDataSource`), of the account picked at the top or of all of them. All of it runs on the
sidebar's worker and the ledger thread, never on the Swing or client thread; the page says what it is doing, and one thing runs at a time.

| Action | Before | After |
|---|---|---|
| Back up | - | one file, one or all accounts |
| Restore | the file is read first; a card says whose it is, of when, and how many newer offers aren't in it | what was there, with what other windows still held, is an automatic backup, kept for 30 days; undo |
| Save spreadsheet | - | CSV of flips, offers or fills, of a period. One account's file has that account's sales, also those of units bought on another account, and not the other account's; the profit adds up to its Profit tab |
| Delete | a card names the account; blocked while it is logged in | moved to `accounts/.deleted`; undo, and "Bring back" later. A 1.x file that stays, or is held by another program, is never upgraded again |
| 1.x file | - | put back, or written with the 2.0 trades, for a player who goes back to 1.x |

- A backup of all accounts restores the picked one. A backup of an account that isn't open here is refused with the reason.
- With sync on, a restore can't take back what the site has: it adds the newer offers again, and a deleted account comes back in full at
  the next login. Both questions say so (sync.md, "An account with a new folder"; `MultiPcSyncTest.aRestoredBackupMeetsTheSite`).
- An account with a new history isn't replaced by "Bring back": the page says so, and the old history can still be restored.
- `DeletedAccountsTest` has a crash halfway, a file held open and a second client for these.

Periods (`DataPeriod`): All time, Today, This week (Monday start), This month, This year, Last year, Last 7 days,
Last 30 days, in the user's time zone. CSV: RFC 4180 quoting; text a spreadsheet would run as a formula is prefixed with `'`.

## GE history tab: add untracked trades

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

## Anonymous copy (W10)

"Copy for the developers" on the Backup and data page writes every account's 1.x file as anonymised JSONL (`AnonymisedHistoryExport`): a header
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
