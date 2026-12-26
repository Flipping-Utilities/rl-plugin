# W3 migration and runtime integration

Status: ready for review (branch `v2/w3-integration`, PR #139).

## 1. The legacy baseline ("v1" in previews)

**"v1" = what the released 1.x Stats header showed for "All".** It is computed by `v2.migration.V1Baseline`, a copy
of the released arithmetic (Plugin Hub pin `56660b28` = source `7cf3c31`; master computes the same numbers):

```
per item:      offers = the item's history with recipe-consumed units removed (partial-offer adjusted view)
               N      = min(units bought, units sold)
               profit = value of the first N sold units − value of the first N bought units
                        (list order, whole-gp v1 prices, sells after tax)
+ per recipe flip:     Σ consumed sell units × post-tax price − Σ consumed buy units × price − coin cost
```

It is not a FIFO match: it ignores time order between buys and sells, so it isn't causal (that is what 2.0 fixes).

### Why the PoC harnesses disagreed (65.5B vs 20.5B on Novitas)

Measured by running the **released plugin's own code** (a throwaway checkout of `7cf3c31`, `TradePersister.loadAccount`
on a copy of each file, then `StatsPanel.updateCumulativeDisplays`'s loop with the "All" interval), and again on master:

| account | header (what users saw) | items part | recipe flips | items without the recipe adjustment | Σ flip rows |
|---|---:|---:|---:|---:|---:|
| Novitas | **25,542,626,410** | 20,534,306,316 | 5,008,320,094 | 65,479,671,905 | 20,534,452,806 |
| TakinaInoue | **1,621,772,465** | 200,859,748 | 1,420,912,717 | 217,242,481 | 200,858,593 |
| Pak hem | **0** | 0 | 0 | 0 | 0 |
| A big flip | **594,710,597** | 515,023,089 | 79,687,508 | 613,308,407 | 515,023,023 |

- The **ledger harness's 65.5B** ran `HistoryManager.getFlips` on the raw offers: it never removed the units that
  recipe flips consumed, so every recipe input and output was also counted as a plain flip (65,479,671,905 here; the
  harness's 65,481,187,895 differs only by its rounding through `TradeMapper`).
- The **analysis's 20.5B** is the items part of the header (header and flip rows do agree within 0.1%), but it left
  out the recipe flips, which the header adds on top: +5.0B on Novitas, and 88% of TakinaInoue's number.
- Neither is what users saw. `V1BaselineCorpusTest` pins the four numbers above (skipped when the corpus isn't
  next to the checkout).

## 2. How 2.0 runs inside the plugin

2.0 always runs and records every account. The 1.x sidebar and everything only it used are gone (see "1.x retired" below).

| piece | class | thread |
|---|---|---|
| lifecycle, hooks | `controller.V2Integration` | client thread (copies, queues, returns) |
| runtime per history folder (regular / `hc`) | `v2.runtime.V2Runtime` | ledger thread (engine + every storage call), `flipping-migration` thread (conversions, previews) |
| one upgraded account | `v2.runtime.AccountRuntime` (fill coalescer, v1 import and escape hatch, writer lease) | ledger thread |
| sidebar history + edits | `v2.runtime.LedgerSidebarSource` (ledger for upgraded accounts, the 1.x adapter for the rest) | sidebar worker → ledger thread |
| GE events of the logged-in account | `v2.live.GeOfferTracker` (screening, trade ids, slots, session; `session.json`) | client thread |
| live surfaces (slot overlay, chips, HUD, Trade tab) | `v2.live.LedgerLiveProvider` (ledger + tracker, keyed by account hash) | live provider thread |
| setup window | `v2.ui.MigrationWizard` | EDT (reads the status map only) |
| Backup and data page | `v2.runtime.LedgerDataSource` | sidebar worker → ledger thread |
| recipes for the engine | `v2.runtime.CatalogRecipes` (catalog + custom, `rid`/`cv` in the decision's extra keys) | any |
| sync v2 seam | `v2.runtime.LedgerSync` + `controller.SyncV2Wiring` (on with "Sync trades" and a sign-in, `docs/v2/sync.md`) | osrs.cloud sync thread → ledger thread |

Lifecycle: start after the 1.x data loads (and again on a history-folder switch, once the previous runtime stopped);
`onLogin(hash, name)` opens or upgrades the account; the GE slots are read 3 s later for `reconcileLogin` (skipped when
every slot looks empty while trades are active); every GE snapshot the tracker keeps goes to `observe` with the
trade id it gave (offline offers span the last time the account was watched → login, and never start before the order
was placed); fills are flushed every minute when due, months sealed daily; while logged in, `lastSeenAt` is saved
every minute (the bound for offline fills after an exit without logout). The v1 file is never written on a timer (frozen).

**Stopping** never blocks a UI thread: `V2Integration.stopAsync` saves on its own thread, bounded
(`V2Runtime.close(timeout)`); the client's exit waits for it (`ClientShutdown.waitFor`); a JVM shutdown hook does the
same if the plugin's shutdown never runs (removed by a normal close; a second close waits for the first). Disabling
the plugin still waits (bounded) so a re-enable never overlaps the old runtime.

**Write failures** (review M5) are logged, counted in the self-check (`storage.write`, the storage `failed` counter)
and shown in the sidebar ("Couldn't save"); the trade stays buffered and is retried until it goes through (there is
no fallback to 1.x any more).

### Several clients

One client writes the profile; every client records the account logged in there through its inbox; the others
follow the journals live; a choice made anywhere moves the writer role there first. Design, flows, costs and limits:
[multi-client.md](multi-client.md). This replaces the per-account leases of review B1, which left followers' sidebars
stale and refused their choices.

### 1.x retired (WP1)

2.0 ships whole: 1.x's UI, storage and sync no longer record anything.

- **First start.** Every v1 file no account claims upgrades in the background without asking
  (`V2Runtime.scanFiles` → upgrade queue), the logged-in account's first (`nextUpgrade`). The mode is
  `MigrationPolicy.defaultMode`: recalculate when the history is small (under 2,000 orders) or the dry run's all-time
  gap is under 10%, keep the past (hybrid) otherwise. A file without an account id goes to the one character
  RuneLite knows by its name, or waits for that account's login (its numbers are computed already; sync.md, "Every account of
  this computer"). The hardcore folder is its own runtime, started at the first hardcore login.
- **Frozen v1 file.** The upgrade freezes the file (`V1Sync.freeze`: `migration.state = confirmed`, `frozenAt`): 2.0
  never writes it on its own, and earlier 2.0 betas, which gate their dual-write on `state != confirmed`, stop
  writing it too. Accounts an earlier beta upgraded are frozen at the first start of this build. What a 1.x client
  (Plugin Hub release, an earlier beta's Classic mode) saves into the file is still imported within 2 s, and trades
  missing from such a save are held, never deleted (see below). The first such import shows a one-time notice
  (`Notice.Kind.ONE_X_SAVED`) offering the escape hatch.
- **Compressed later.** 90 days after the user confirmed the upgrade the file is replaced by a compressed copy, which reviews and rebuilds
  read; the 1.x file card then offers "Restore the 1.x file" ([storage.md](storage.md), "The 1.x file, compressed").
- **Escape hatch.** "Write my 2.0 trades into it" (Backup and data, the 1.x file; the one-time notice) →
  `V2Runtime.writeV1Copy(hash | null)` → `V1Sync.writeNow(createIfMissing)`: imports what 1.x saved first, then
  writes 2.0's trades (creating the file for an account 2.0 started). Refused while another 2.0 client plays the
  account, or a newer build writes it. The warning says to close old-version clients first: one still running keeps
  its own copy and overwrites the file at its next save.
- **Failed upgrade.** The account opens an empty history anyway (`failOpen`: state `failed`, the v1 link kept, no
  catch-up), so its offers are recorded from now on. Retry rebuilds it from the file, carrying what it recorded.
- **Brand-new accounts** (no v1 file): an empty history, confirmed at once (`openNew`, status key `#<hash>`).
- **Offers while an account isn't open** (upgrading, rebuilding, a follower whose writer upgrades it, read-only in an
  older build): kept in `accounts/.pending/<hash>/<clientId>.json` (`PreAccountStore`), recorded exactly once when
  the account's player takes its lease (its own file is adopted, others' are claimed by a rename, folded, deleted). The
  writer folds files a client left for an account nobody plays (`foldOthersWaiting`, every 2 s). A crash between
  folding and deleting folds again: the coalescer's identity rules record nothing twice. Folders starting with `.`
  are never accounts.
- **Sales from before the upgrade, with 1.x's figures.** They stay as 1.x had them. One that 1.x had no purchase for isn't in the totals'
  "without a cost", and "To review" doesn't ask about it (`KeptSales`). When a purchase from
  before the upgrade is deleted, in 1.x or in 2.0, the 1.x result made with it goes, and its sales count like any later sale: they are matched
  with what is in stock from before them, and "To review" asks about the rest. The same goes for the other sales of that item that 1.x had
  no purchase for.
- **A deleted trade that is brought back.** Its 1.x flips don't return: the sales are matched the 2.0 way, which gives what 1.x had unless the
  item had other purchases then. For a recipe flip nothing would say what was made of what. So "Bring it back" also makes a choice, as if the
  player had said it in 2.0: this sale was made from these purchases (`Recipes1x`, from the ended result's units; a cost in coins is kept).
  The profit is what 1.x had.
  - When several trades of a flip were deleted, the last one that comes back makes the choice. Units with a recipe choice of the player's
    keep that one, and the rest get this one.
  - The choice takes its units, also those 2.0 sold meanwhile: "To review" asks about that sale.
  - Stock the upgrade had closed as older than 2.0 gets a choice that closes it again, for the units nobody used since. A rebuild in "The
    2.0 way" leaves that one out, as it closes nothing of 1.x's.
  - Undo takes the choices back with the trade.
  - Two PCs that upgraded signed out both closed that stock. When a trade of it was deleted before the site got either line, the second
    PC keeps its own, ended (`LedgerSync.reconcile`), and can say it too.
  - The choice needs the ended result. A PC that never had it (new, or without this account until then) only brings the trade back, and so
    does taking the mark off in the site's editor. The trades are matched as usual then.
  - A rebuild makes the 1.x result again from the file, and it ends at once: its trade is still deleted, or the choice stands for it.
    That goes for these choices only (`Edits.standsForOne`). Any other choice about units of a 1.x result still has no place while 1.x's
    results are kept ("Review and rebuild").
  - Taken apart ("Not a recipe"), it stays apart, also after a rebuild.
- **Review and rebuild.** "Compare with 1.x" (or the Backup and data page's) recomputes the wizard's numbers from the
  frozen file (`V2Runtime.review`, status `REVIEW`); Apply calls `rebuild(hash, mode, carry, oldStock)`, which replaces
  1.x-era Redo: a backup, the folder moved aside (`<hash>.rebuild-<ms>`, gone once the rebuild finished and that backup
  read back in full: storage.md, "Copies 2.0 removes"), the file converted again
  with the original cutover (1.x's results are those of that moment, whatever the file got since: sync.md, "What 1.x did after the
  upgrade"), then 2.0's facts since the cutover carried (trades, fills, movements; of an order the file
  has part of, the parts it lacks, each with its own time, arrival and number, `V2Runtime.missingParts`) and its choices put into the new journal as they were (`CarriedChoices`: decisions,
  policies; groups once they ship), with their own times, as the last of two choices counts, and the items of what they name.
  Orders of the file that 2.0 heard of late keep that arrival once osrs.cloud has the account (sync.md, "A rebuild keeps when 2.0 heard of
  an order"), in the wizard's numbers too; the window says how many wait for "Late trades: recalculate?".
  `LedgerEngine.carryChoices` recalculates those items once. A choice that doesn't fit the history (one about units 1.x's own
  results used, once those are kept) stays in the journal without effect, and counts again after a rebuild it does fit. The log
  has a warning for each, and the player gets their number as a notice until it is dismissed; the same ones aren't told again
  (`choicesLostAre`). An error other than that, such as a full disk, stops the rebuild and puts the old history back.
  What the upgrade decided by itself (1.x's recipes, the pool of ticked units) is made again from the file, unless the player changed it
  since: a recipe taken apart stays apart, found by its sale, as ids follow the file's order. The answer about old stock given in
  the wizard stays too, unless this rebuild has another one. The
  sync section is kept, to be reconciled again, and the PC asks for the account's lease (`LedgerEngine.askForWriter`): what it
  carried over may not be on the site yet. A rebuild interrupted by a crash is put back at the next start
  (`recoverAside`), like a restore. Applying a review also confirms ("Looks right").
  Before the folder moves, fills a crashed client still buffered are journaled. The live tracker's `session.json` (slots, GE
  limits, session) comes along, as it does when a backup is restored. The 1.x file counts as holding what was converted from it,
  not what is carried over, so the next 1.x save isn't taken to have removed 2.0's own trades.
- **GE buy limits** of an upgraded account count what 2.0 recorded, never the 1.x copy (it starts from the frozen file,
  so after a restart it lacks every later buy). `RecentBuys` (ledger thread) reads the last two days from the
  journal at the account's first login here, then takes each line journaled or followed, and the fills the coalescer
  still buffers; `BuyWindow` finds the running 4-hour window, and `LedgerLiveProvider` puts it in the live snapshot.
  Buys of unknown time (offline, 1.x) count as used. After a restart one fill record can span the reset (it covers up
  to an hour): it counts wholly in the new window.
- **What is left of 1.x** is a file format: `model/` (the account file) and `db.TradePersister` (writes one). Only what
  reads or writes 1.x files may use them (`v2.storage.v1`, `v2.migration`, `AnonymisedHistoryExport`, `V1Recipes`;
  `No1xDependencyTest`), so starting the plugin loads no 1.x account. What 2.0 has no use for (slot timers, the sync v1
  outbox, the GE limit window) is kept as the file has it when the escape hatch writes it.
- **Start.** `FolderOpener` reads the profile options and the recipe catalog on the plugin's IO thread, then 2.0 starts on
  the client thread: the first upgrade needs the catalog (it keeps the parts of recipes it knows). A login and its offers
  that come before that wait in `GeRecorder`.
- **Renamed account** (same hash, new RSN): 2.0 moves the frozen file byte for byte and relinks
  (`V2Runtime.renamed`, at the login: the linked file has another name). A rename 1.x made while 2.0 wasn't running is attached at start (the file records the account
  id) or at login (`attachUnclaimed`, by name). A capitalisation-only change names one file on Windows/macOS: nothing
  moves, the link follows the new name (`V1Files.sameFile`).
- **Other plugin versions on the profile**: [multi-client.md](multi-client.md#other-plugin-versions-on-the-profile).
- **Trades 1.x removed** from the file (or an empty/older file): held, never deleted by the re-import; the sidebar
  offers "Keep them" or "Review...": the held trades with the transactions they count in, deleted trade by trade after
  a backup (review m3).
- **1.x's ids.** The Plugin Hub release gives every snapshot of an order a new id, and an order it found in its slot has one of
  its own. What is one order: storage.md, "The same order?".

## 3. The upgrade

All v1 files in the background, one at a time, with progress (offers converted / total):

| history | path |
|---|---|
| file without an account id | the account RuneLite knows by that name, when there is exactly one; else it waits for that account's login (journals are keyed by account hash). When the account is open here already (it was renamed), the file is imported in front of what that login shows (`AccountRuntime.fileAtLogin`), or an open order in both counts twice |
| under 2,000 orders | recalculated silently → the card "Your 1.x history is here", with 1.x's total next to 2.0's when they differ |
| 2,000+ orders | dry run on a throwaway copy (`accounts/.preview`); gap under 10% → recalculated silently, like a small one; otherwise kept (hybrid) silently. "Compare with 1.x" opens the window later |
| broken file | "X's 1.x file didn't load. The file is still there, unchanged." · Try again · Get help (copies the details); the account records from an empty history meanwhile |

The window ("Compare with 1.x", or the Data screen's "Review…") is one page: how the past counts (**The 2.0 way**
recalculates, **As 1.x showed it** is the hybrid, **Start at zero** counts from the upgrade on), each with its all-time
total and a mark on the one that counts now; 1.x next to 2.0 (All time, Last 90 days, Last 30 days, Flips, the
difference); the biggest differences; and, when the past isn't recalculated, "Which of these do you still have?" with what
was ticked before (see "What the player still has"; untouched items go to To review, From before 2.0). "Leave it as it is" and closing the window change nothing
(`V2Runtime.cancelReview`, also while the numbers are still being computed); Apply rebuilds the account (see "Review and
rebuild" above). For an account osrs.cloud has, the window shows only the way that counts now and that osrs.cloud keeps it
(`MigrationStatus.onSite`, set when the window's figures are published and sync runs, and when the account gets there while the window is
open); only what is left of the old stock can be answered,
in every one of the three ways. Offers that arrive during a conversion or rebuild wait in `.pending`.

**What the player still has.** 1.x's list of what was never sold is mostly wrong, so "As 1.x showed it" and "Start at zero" close all of it,
unless the player ticks it. That can be said, changed and taken back at any time, also when osrs.cloud has the account: Data screen,
"Compare with 1.x". The window shows what was ticked before, and Apply is off until something differs. Apply makes the account again, and changes only the
items that were ticked or unticked there.
- **The note.** Per purchase, one choice says which units are still there (`Edits.isStillHeld`: an EDIT without an operation, origin
  `migration`, id `sh-…` of account, purchase and first unit). It changes no figure by itself. Without it, that units are open would only
  show in what isn't closed, and another PC that closes the same old stock couldn't know. A tick taken back reverts the note, and what it had
  opened is closed.
- **Ticked later, open from then on.** A replay leaves the units reserved until the time the player said so (`LegacyFreeze.claimHeld`,
  `releaseHeld`). Then the sales since the upgrade that had no purchase take them, oldest first, and To review doesn't ask about those
  any more. A sale that has a purchase already keeps it.
- **Taken back**: only what is open then is closed again. What a sale took stays with that sale.
- **A closing has a new id** when its units changed or it ended (`MigrationBuild.Closings`: `lc-…`, `lc-….1`, …), as osrs.cloud keeps
  what an id stood for. Two PCs: [sync.md](sync.md), "What the player still has".

**Old stock at upgrade time** (W4, `OldStock`): with "The 2.0 way" chosen, the window has one optional row
when at least 10 items were bought over a year ago and never sold (by the recalculation). The row is "Bought over a year
ago, never sold" with **Keep as stock / Sold or used elsewhere / Used up / Decide later**, and Decide later is the
default. A history that was recalculated at the upgrade shows it once the window is opened. The other two ways
don't show it, because their list of what you still have covers old buys. The answer is the Unresolved sidebar's own answer for each item's
long-held row: the same lots and the same suggestion key, with origin `migration`.

- **Keep as stock** writes a dismissal per item.
- **Sold or used elsewhere** writes a `close` write-off per lot (reason `outside`, no profit change), dated like used
  up. It is the long-held row's "Sold or used elsewhere: just close it". It takes out of stock the buys whose sale or use
  the plugin never saw (a recipe it didn't record, another client, a trade outside the GE) without inventing a loss.
- **Used up** writes a `consumed` loss write-off per lot. That loss is dated at the item's last 1.x trade (its last
  sale or newest buy), so it lands in the past and the preview's recent periods stay as they are; only All time moves.
  Dating each lot at its own buy time would recalculate the item's history once per lot (21 s for 199 items on
  TakinaInoue). Dated at the last trade, nothing comes after it. The Unresolved "Older than 2.0" bulk "Used up" dates
  pre-2.0 lots the same way, so both paths agree. Answers on 2.0-era lots stay dated when answered.
- **Used up isn't offered when the loss is out of scale** (`Det.lossOutOfScale`): when the group cost more than the
  recalculated all-time profit (and over 10M, so a small group on an account that made little can still be used up).
  The row says why in one line: "Used up isn't offered: they cost 2.25T, more than the all-time profit (29.29B). Most
  were likely sold or used without the plugin seeing it." The runtime applies the same rule
  (`V2Runtime.oldStockPlan`): an answer that still asks for used up is taken as Decide later. The reasoning: a loss
  larger than everything the account ever made isn't a loss it had. Those buys were sold or used where the plugin
  didn't see them (the 2.78T below), and booking them as a loss would turn a profitable history negative.
- **Recipe parts stay out of the group** (`OldStock.reserved`). For every product the dry run sold without a buy, the
  catalog's recipes making it name their inputs. The most any one recipe needs of each input is kept, summed over the
  products, oldest units first (as the Unresolved recipe guesses take them). Those units aren't in the group: they
  wait in Unresolved, whose recipe guesses link them to those sales, and whose long-held rows already leave out the
  units those guesses claim. The row counts them: "Not in it: N recipe parts (M items, cost X) of things you sold
  without a buy. Unresolved links them to those sales." The dry run passes the kept units along with the answer
  (`OldStock.Plan`), so the conversion answers exactly the group the wizard showed. The catalog comes from the host
  (`Host.recipeCatalog`, the plugin's recipe handler).

Decide later stays the default (owner's call). Sold or used elsewhere is the answer I'd pick for a long history: it
changes no profit, and the rows it clears are the ones whose sale 1.x never recorded.

The answer is written during the first derivation, on each component's ledger right after the derivation replays it
(`LedgerEngine.answerOnRebuild`). The component's positions (open lots in snapshot order, last fact) are built from that
ledger. `OldStock` picks the group's items among them, and the choices are applied exactly as a commit of them on that
component would apply them. The component's state then goes into the engine with the answer in. The lines (the
choices, then what they derived) are journaled once every component is derived (`finishRebuildAnswer`), before the
repartition, which files the derived write-offs under their months. The group's size is only known at the end. When
it is under `MIN_ITEMS`, the answered components are derived again from the journal, which doesn't hold the answer, and
nothing is journaled. The saved derived state holds the answer, so the runtime's engine adopts it (no second
derivation, 0 repairs).

This costs no read or replay of its own. Before, a second throwaway engine read back and replayed every answered
component after the repartition. On Novitas (the largest history, 1,411 items, 23,342 lots) that was about one more
derivation: 35 to 59 s for Used up, 17 s for Keep. Now Used up takes 4.6 s, 3.6 s of it the ledger applying the 23,342
write-offs (the same work the old path did), and Keep 0.7 s. That is measured by the engine from the first component
answered to the last line journaled. The lines are journaled in one append per account: one append per component cost
3.7 s (Used up) and 10 s (Keep) more, in syncs. In an A/B run of the two paths (before the single append) the whole
upgrade went from 67 s to 37 s (Used up) and from 50 s to 31 s (Keep). TakinaInoue (199 items) went from 3.2 s to
about 1 s (Used up) and from 1.4 s to 0.5 s (Keep). The A/B run on Novitas gave the same result for both paths, for each answer: the same
positions, the same 30-day totals over the whole history, and the same journal lines (ids and the upgrade time aside). `MigrationCorpusTest`
caps the answer at 10 s on every corpus file (`OLD_STOCK_CAP_MS`), and `OldStockTest.aSmallGroupIsTakenBack` covers the
take-back. A grouped account skips it (logged); groups are off in 2.0. Renders: `./gradlew renderMigration`.

**The Novitas loss (Used up) was 2.78T** against a recalculated all time of 29.3B. It is not a valuation bug. All 23,342
lots are real 1.x buys (fill refs of the file's own trades: no stub, movement, or engine-made lot, and every cost is
known). `value()` is each lot's share of what its offer spent. No lot is counted twice. Only 1 lot is over 10 times
its item's GE limit, and the 425 lots bought at over 10 times today's price cost 1.89B in all. 97 % of the cost was
bought 1 to 3 years ago. The account bought 9.34T and sold 7.44T over its history, so 1.x holds about 1.9T more buys than
sales, and also 2.63M units sold without a buy (794B of proceeds). The group is what 1.x never saw sold. 16 items make
98.5 % of it (2.74T), all recipe inputs: the three damaged Torva pieces (2.11T), the Elysian and Arcane sigils (368B),
Bandos chestplate and tassets (119B), the Enhanced crystal weapon seed, Craw's bow (u), Primordial crystal, Venator
shard, Imbued heart and Ahrim's "0" pieces.

**Why the recipe matching didn't link them** (measured on Novitas, an Unresolved full pass on the recalculated account):

- **Not the catalog.** Catalog v3 has every recipe involved: the Torva repairs (with components, chestplates or
  tassets), the sigil shields (blessed spirit shield + sigil, Abbot Langley, from a spirit shield), Webweaver bow (u),
  Ahrim's repair, Bow of Faerdhinen and Blade of Saeldor from the crystal seed, Primordial boots, Venator bow.
- **The detector fires.** It raises 6,414 recipe guesses, e.g. 868 rows (2,222 units) of Webweaver bow (u), 834 rows of
  Ahrim's robetop, 818 rows of Arcane spirit shield, 297 rows of Primordial boots, 702 rows of Venator bow. Of the
  product units sold without a buy that held old parts could make, 7,055 had a part bought within the 7-day window,
  624 within 30 days, 1,758 within 180 days and 810 earlier. So neither the window nor the age is the main cause.
- **The Unresolved long-held rows already leave those parts out**: they subtract the units the recipe guesses claim.
  The Elysian sigil, Craw's bow, Primordial crystal, Venator shard, crystal seed and Imbued heart have no long-held row
  at all, and the Arcane sigil keeps 116 of 985. **The wizard didn't**: `OldStock` took every old lot from the
  positions, without the recipe claims. That is the bug, now fixed (recipe parts stay out, above): 389 items and 0.53T
  leave the Novitas group.
- **The damaged Torva and Bandos pieces can't be linked**: their products sold almost nothing without a buy (3 Torva
  platebodies, 6 platelegs, 3 full helms and 104 Bandosian components, against ~8,300 damaged pieces and ~5,300 Bandos
  pieces held). They were sold or used where the plugin didn't see them. Sold or used elsewhere is the answer for them.
- **Why the guesses are still answered one by one**: every one of those recipe guesses is "likely", because the
  engine's recipe takes the oldest free parts (FIFO), older than the buys of the week before the sale. A bulk "make
  each from the parts you held" was tried on the backlog (check-then-apply, `UnresolvedService.bulk`). On Novitas's
  41-row "90 days to 1 year" recipe group it wrote 37 and changed profit by **−5.84B in 179 s**, because the oldest
  parts are the expensive ones (bought at the top, the same buys 1.x never saw used). On the 6,929-row group it would
  take hours. Not shipped. The real fix is W2's open item: a recipe decision that pins the window's buys as explicit
  lots, so a guess uses the parts bought for that sale and stays sure.

**New numbers** (the wizard's row on the recalculated account; `MigrationCorpusTest` prints it):

| account | all time (recalc) | group | cost | Used up | recipe parts left out |
|---|---:|---:|---:|---|---:|
| Novitas | 29.29B | 1,234 items (was 1,411) | 2.25T (was 2.78T) | not offered | 389 items, 0.53T |
| TakinaInoue | 1.62B | 176 items (was 199) | 1.27B (was 2.63B) | offered (under the all time) | 44 items, 1.32B |
| A big flip | 0.60B | 87 items (was 100) | 1.67B (was 1.78B) | not offered | 18 items, 0.10B |

Sold or used elsewhere leaves each all time where it is (pinned by `MigrationCorpusTest` on every file).

The Unresolved long-held group uses the same rule. Its "All used up" and "Mark all as gone: count as a loss" answers
are left out when the group's loss is more than its accounts' all-time profit, with the same one-line reason on the
group (`UnresolvedGroup.note`). A single row's detail drops them the same way (its "what we saw" says why), and the actions
refuse them (`UnresolvedSidebar.lossRefused`). On Novitas that removes both loss answers from the 1,339-row "over 1
year" group (2.28T) and from every big row (the damaged Torva platebody row alone is 893B). The group and each row also
offer "Sold or used elsewhere: just close it" (bulk: "All sold or used elsewhere: just close").

**Backups** (Backup and data page): "Back up…" writes the account's journal (`BackupService`); "Restore…" reads the whole file
first and shows what it holds before replacing the account (the old folder is kept aside and an automatic backup is
taken; the frozen v1 file isn't imported again, so trades made after the backup stay in the folder kept aside).
Automatic backups (`accounts/.backups/`, last 2 per reason): the v1 file before its upgrade, before a rebuild, a
restore, and applying deletions. "Export first…" before a delete saves a full backup.

**osrs.cloud trade sync**: sync v2 only (`docs/v2/sync.md`); the 1.x protocol (sync v1) is gone from the plugin.

2.1 auto-switch: `Host.autoSwitch()` upgrades every account in hybrid without the window. Off.

### A file under an old name

1.x names a file after the player and doesn't write whose it is. After a rename nobody logs in under that name again, so the
file waits. `V2Runtime.claimable()` lists such files (name, offers, first year and 1.x's all-time profit, each null until it is
read). Files that belong to another account, `accountwide.json`, backups and "(earlier)" files are never in it.

- **`claim(file, hash[, name])`** gives the file to an account. It needn't be logged in, nor known on this computer. The file
  becomes its original and the normal rebuild runs. Everything the account has stays: 2.0's trades, those of a file 1.x started
  under the new name, those the site sent. An account that took one over refuses a second one.
  So does one whose trades another account has already (a second PC pulled them for that one; the file itself says nothing).
- **The figures** in `MigrationStatus` (`v1AllTime`, `v2AllTime`) stay those of the file it took over, alone; `both` has the two files'
  together (`migration.both`).
- **The way the past counts** stays when osrs.cloud has the account, and when the user picked it (`migration.auto` is false).
  Otherwise the recommended one is taken, by the figures of both files together.
- **Both files count.** The account's own file is 1.x's history too: as 1.x showed it, the past is what 1.x made of the one file plus
  what it made of the other, up to the account's upgrade. That is so after every rebuild, so a compressed copy of the own file is kept
  at the claim (`own`), and `Claims.history` reads both. 1.x goes on in the file itself; what it adds is imported as ever.
  - An offer that is in both files counts once (the player copied the file to the new name, or the order ran during the rename): by its
    id, or by what it holds when old versions wrote none. An item with such an offer has one list then, the own file's offers first, and
    1.x's result of it is that of the list. Every other item is the sum of its two lists. A recipe flip in both counts once.
  - What an upgrade made of the own file keeps its ids. The old stock of the other file is closed by records of its own.
  - The own file can lack trades 2.0 has from it (1.x started it anew, or offers were removed there and 2.0 still asks about them, or
    keeps them), be damaged, open in another program, or gone. Then the copy with most of those trades is used (`ownHistory`): 2.0's
    own ones, which the upgrade made, and 1.x's `.backup.json`. What 1.x added to the file after such a copy is in the journal and is
    carried over. Trades that were removed in 2.0 too aren't missing, nor is one that was removed in 1.x and brought back in 2.0.
  - Without a copy that has them all, 1.x's results can't be made again, and the claim is refused before anything changed. For a file
    that lacks trades it says how many, and what helps ("Add my 2.0 trades to it", or first the question about removed trades). For
    one that is gone or damaged it says where it has to be put back. An account that is recalculated doesn't need a file that is gone
    or damaged, and stays so: the claim remembers it (`withoutOwn`), and another way is refused while nothing says what 1.x made of
    the own file. An account osrs.cloud has
    gets its results back from there.
  - The copy a claim kept can be lost later. Then the account's file, 2.0's other copies of it or 1.x's `.backup.json` are read
    (`historySince`), and a new copy is kept. Only one that is surely this account's own and as complete (`V1Sync.isOwnCopy`): with the
    claimed file it has every trade that came from the two, none with fewer units than recorded; one of these the claimed file doesn't
    have; and it doesn't name another account, as another one can have the name by now. Else only the 2.0 way and "Start at zero" are
    left (for an account osrs.cloud has, its results come back from there).
    That copy can be older than the file was: a recipe flip made in 1.x after the upgrade is missing from it, and is left out in "The 2.0
    way". Its trades are there, from 2.0.
  - An order that both files have under different ids, with 4 of 10 units in the own file and all 10 in the other, counts 4 of them
    twice: a purchase only shows as 4 more units held, 1.x's results are right. It takes a file that was copied to the new name
    while the order ran, and 1.x going on with the old one.
- **What the player still had** (ticked in the window after the account's own upgrade) stays open ("What the player still has"). Nothing of the claimed file
  stays open: nobody was asked.
- **Its file.** An account without a 1.x file gets this one, renamed to the account's name when no other file has it. An account
  with a file of its own keeps it: a compressed copy of the claimed one stands in (`.1x/`), as if 1.x had started its file since,
  and the claimed file stays where it is. While the claim stands, an offer the user removes in 1.x isn't asked about then: what the
  account's file lacks isn't taken for removed when a copy stands in.
- **A rebuild or a review that can't be done** says why in the sidebar (`Notice.Kind.NOT_CALCULATED`), until it is dismissed or the
  next one works. The review stays open, so another way can be picked.
- **One step decides.** Before it, everything is prepared beside the account: the compressed copy is made and compared with the
  file, a backup is written and read back (`before-claim`; without one the claim is refused), the account's folder is moved aside
  (`<hash>.before-claim-<ms>`) and the new one is built. The step is saving the new folder's state without `Migrator.PENDING`. Any
  failure or crash before it leaves the account, the file and the offer as they were. After it nothing brings the old history back: what
  is left (the file's name, the clean-up) is done again at the next start when it fails. `ClaimStepsTest` makes every step fail,
  and stops at every step.
- **Nobody else is offered the file** while the account has it: not after 1.x saved it again without changes, nor while the claim runs
  (`V1Files.Candidate.takenBy`; the claim has the file's size and time), nor when it has open offers only. An account that logs in
  under its name meanwhile gets nothing of it. A file somebody else starts under that name later is theirs.
- **An order open in 1.x's last look** is one order (`V1OpenOrders`): when 2.0 went on with it, when the player copied the file to the new
  name and 1.x went on in the copy, and when a 1.x client still open under the old name saves the file once more. An order that started
  exactly when 1.x says is the same one, also when 1.x has fewer units of it, unless the file has that one as well: 1.x gives an offer it
  first sees at a login the start of the one before it in the slot. Else it is the first in that slot after the last look. An order that
  was running when 1.x first saw it has no start: a file with only such orders is the account's when all of them are in it, as far or
  further, and none of them got a start.
- **Orders another account of this profile has** are left out of it (`heldElsewhere`, saved as `claim.leftOut`): they would count twice
  here, and osrs.cloud keeps a trade under one account. `leftOutOfClaim(hash)` says how many. When it is every order of the file,
  nobody can claim it, and the message says who has them.
- **On the screen.** The player adds a history, or takes it out again, in one place: Backup and data > "1.x history of an old name"
  (`Nav.openOldName(accountId)`; the osrs.cloud page has "Renamed?" beside the files it can't send). Taking it out says first how many trades go and stay, and how many of the player's answers go
  (`unclaimPreview`). One that was taken out is last in the account's list, and says so (`Claimable.getNotOf()`). 2.0 never claims by itself. The first-start card of an account names the old name, also when the
  player had pressed "Got it" before the claim: that was about another history. `takenOver(hash)` gives the file and the old name.
  A file whose name another account here has now goes to that one at its login. The others can still add it, because one of them may
  have had the name first and nothing in the file tells: it is last in their list and says whose name it is. For a damaged file the
  question says which backup to rename first. While a history is added, the page and the Trade tab say so.
- **What the way back needs** is kept from the first claim on, and goes along when the account is deleted: the claim in `account.json`
  (`claim`: `file`, `at`, `original`, `was`, `copy`, `own`, `recalculated`), the folder from before (`was`), the backup `before-claim`,
  and the file byte for byte as it was (`original`: `.1x/claimed-<hash>-<ms>.json.gz`). That copy gets its name right before the claim is
  saved. A crash in between leaves one nothing names, which does no harm.
- **By hand**, for support, with RuneLite closed on every PC (`ClaimTest.putBackByHand`): move `accounts/<hash>` out of the way, rename
  `accounts/<hash>.before-claim-<ms>` to `<hash>`, delete `accounts/.1x/<hash>.json.gz`, and give the 1.x file its old name back if it
  got the account's, or unpack `original` under it when 1.x saved over the file. Every other folder of the account (`<hash>.rebuild-<ms>`,
  `<hash>.before-restore-<ms>` and so on) goes out of the way too: without a `before-claim` folder, for an account that had nothing here,
  the newest of them would be taken for its history. The file waits again then, also when the account was deleted and brought back
  since. Trades recorded since the claim are in the folder that was moved away. What osrs.cloud has of the file stays there under the
  account, and comes back with the next pull: with sync on this helps only before the first upload.

  Known limits, each about an order that was open then, whose first units count twice after the claim: the PC's clock was set back between
  1.x's last save and 2.0's first login; or 1.x noted no start for it, and went on with it under the old name after the player had copied
  the file to the new one. Nothing says that it is the same order.
- **A restore** changes the history, not whose file it is: a backup made since the claim can be restored, and the claim stays. One
  from before it is refused with a sentence, and nothing changes: the file would only be imported into it again. So is one with a
  claimed file in it that the account gave back since.

### Giving a claimed file back

`V2Runtime.unclaim(hash)` takes the file's trades out of an account again, at any time, also after they reached osrs.cloud. It works for
a claim any 2.0 made. `unclaimPreview(hash)` says how many trades go and stay, and how many of the player's choices are about those
that go.

- **What goes and what stays** (`GivenBack`). The file's trades go. What the account had before the claim stays, also when it is in the
  file too, and so does everything recorded since. An order of the file that got more units in 2.0 stays whole: `LeftOut.KEPT` has its
  id, so a later claim of the file by another account leaves it out.
- **It is a rebuild** without the file's trades, in the way the account was upgraded before the claim: from the copy the claim kept of the
  account's own 1.x file (`claim.own`; the file itself after a claim that kept none), else an empty history plus what 2.0 recorded. When
  the copy is gone the undo is refused, and nothing changes. The same single step decides as for a claim, and the same holds before and
  after it. Before it, the account's history is backed up (`before-unclaim`, required) and its folder moved aside
  (`<hash>.before-unclaim-<ms>`). `UnclaimStepsTest` makes every step fail, and stops at every step.
- **To put the claim back by hand**, with RuneLite closed on every PC: move `accounts/<hash>` out of the way, rename
  `<hash>.before-unclaim-<ms>` to `<hash>`, and move the `own-*` file in it (the claim's copy, which goes along once the file is given
  back) to `accounts/.1x`. With sync on this helps only before the undo was uploaded.
- **The file** gets its old name back and is what it was, byte for byte: moved back, or written from `original` when something saved over
  it. This is done after the deciding step and tried again every minute and at every start (`settleGivenBack`). It is offered again
  then. `Claimable.notOf` names the accounts that gave it back; they can still claim it.
- **The player's choices** about trades that go end. Those of another account, linked to this one, that are about such units have no
  effect any more; that account is calculated again and its player told (`CHOICES_LOST`).
- **What the player still has** is noted per purchase: the notes about the file's purchases go with them, those about the account's own stay,
  so that stock is open as before the claim (`whatWasStillHeldStays`, `whatIsStillThereWhenAFileIsGivenBack`).
- **Accounts stay linked** after a transfer between them is taken back. When the other one gets the file, the trades are in both
  journals, and only the copy that isn't given back counts (`ComponentBuilder.withoutGivenBack`).
- **A rebuild later** leaves the given back trades out, whatever name their file lies under then, and doesn't take them for orders the
  upgrade had and 1.x removed since (`Rebuild.leftOut`). A trade that the account's own file has too (1.x copied the history at a
  rename) is the account's (`aTradeBothFilesHaveStaysTheAccounts`).
- **An own file that couldn't be read at the claim** (`claim.withoutOwn`) isn't read at the undo either: what the account had from it is
  in the folder from before the claim.
- **A restore of a backup** from before the claim takes along what osrs.cloud hasn't heard of the undo yet (`GivenBack.owed`). Without
  it the next pull would bring the trades back, with nothing here that knows where they came from.
- **Other PCs and osrs.cloud** hear it from one trade line per trade with `gb` ([sync.md](sync.md), "Trades given back").
- **Two PCs that took the file over for the same account.** The second one had the trades from osrs.cloud before its own claim, so there they
  are what the account had, and they stay. Another PC sent them, and nothing here says whether that was a claim or the account's own file
  there. The card says that another computer added them first and that they have to be taken out there too (`Claims.Back.sentBefore`).
  Which computer it was isn't known: osrs.cloud doesn't say who sent a trade.
- **What it can't do yet, or at all, it says**: an account that is being calculated again right now is asked for once that is done, and a
  damaged copy of the file isn't worth another try.
- **A login under the file's name** on a PC where another account has all of its trades from osrs.cloud (it took the file over elsewhere)
  doesn't bring the file in: the site would refuse the trades, and this PC alone would count them twice. The account starts with its own
  history, the file waits, and the notice `HISTORY_ELSEWHERE` says who has it and where to take it out. Once the trades are given back the
  file comes in by itself at the next look at the login (`whoseHistory`, `aLoginUnderTheNameOfAHistoryAnotherAccountHas`). An account
  with a copy of the file here isn't meant by this: those trades are looked at one by one (sync.md, "Every account of this computer").

Known limits: when two PCs took the file over for the same account and the first one is gone, its trades can't be taken out any more. A file
1.x went on with after the claim has trades nobody else has, so a login under its name brings it in whole; osrs.cloud keeps the shared ones
under the other account. A note edited on another PC later than the undo keeps that trade in the account. The preview doesn't see units a
running client hasn't recorded yet. An order of the file that ended in 2.0 without more units goes back with the file.

### A damaged 1.x file

A power cut can leave the 1.x file cut off or full of zeros. 1.x starts from its own `<name>.backup.json` then, and 2.0 does the
same (`V1BackupFile.insteadOf`): when the file can be read byte by byte but isn't a 1.x file any more, and its backup is one.

- The backup becomes the copy that stands in (`.1x/<hash>.json.gz`, storage.md "The 1.x file, compressed"), as if 1.x had
  started the damaged file since. So nothing the file lacks counts as deleted, a rebuild reads the backup, and what 1.x saves into the
  file later is imported. Both files stay where they are.
- The review says "Its backup from <date> was loaded instead" (`migration.fromBackup`): what 1.x recorded after that date was only in the
  damaged file.
- Put back whole later, the file is imported within a minute, also with the size and time it had (storage.md, "A file that was imported").
- No backup, or a damaged one: the upgrade fails and says so, as before. A file another program holds open isn't damaged: it is tried again.
- A damaged file under an old name can't be claimed as it is. The message says which file to rename.

## 4. Keeping the sidebar fast on a converted account

The upgrade used to journal the account's whole past in the upgrade month (27 MB plain on Novitas). Transactions are now
filed under the months of their facts right after the conversion (`Repartition`, perf-followup.md §2). The engine sums
whole months from its index and partial months in its 2-month hot window from memory. A partial month older than that
reads the arrival months from that month up to today, skipping those whose index shows they can't settle it: ~1 s on a
recalculated Novitas, several seconds on keep past. Since the journal keeps columns a cut old month takes about 0.1 s.

- **Every period starts and ends exactly** ("This year" at the player's midnight, not UTC's). The part before the hot window is
  kept until an old month changes (`OldTotals`, by `LedgerSnapshot.getOldVersions`), so a refresh doesn't read it again.
- **The chart's steps add up to the period** (`ProfitBars`): minutes up to 8 hours, hours up to 2 days, days up to 62, months up
  to 5 years, then years. Months before the hot window meet at midnight UTC, as the index has them: a sale made in the hours
  between that and the player's midnight counts under the month next to its own. The total is exact.
- Measured on Novitas (`ProfitSpeedTest`, ~180,000 offers): 130 ms at most the first time, 90 ms at a refresh. A trade being
  recorded waits as long at most; the game's own thread never does.

## 5. Acceptance

Every command uses `JAVA_HOME=jdk-11` and `./gradlew test`. The corpus tests skip when `scratch/v2-poc/data` isn't next to
the checkout, which is the case in CI.

| check | test | result |
|---|---|---|
| Corpus: 4 real files × recalc / hybrid / fresh. Invariants: a plain ledger replaying the whole journal, a rebuild from the journal alone gives the engine's numbers, nothing invalid, v1 file byte-identical with the same mtime, hybrid keeps v1's all-time exactly | `MigrationCorpusTest.everyFileEveryMode` | pass |
| Recalculated totals and missing buys pinned per corpus account (Novitas 29,288,833,245, Takina 1,615,119,202, A big flip 596,996,323, Pak hem 0); each 1.x recipe flip imported on its exact buys | `MigrationCorpusTest` (`RECALC`), `RecipeImportTest`, `ExplicitLotsTest` | pass |
| A failed post-conversion repartition keeps the converted journal; Retry and the next start set an unfinished upgrade aside; leftover `.repartitioned-`/`.building-` folders recovered (review recheck N3) | `UpgradeRecoveryTest`, `RepartitionRecoveryTest`, `UnfinishedUpgradeRuntimeTest` | pass |
| The account's folder is there again in the middle of a swap (first upgrade, rebuild, restore; once or every time; a crash between the renames; a second client looking or recording at that moment): the history stays whole, never empty | `FolderSwapTest` | pass |
| Fuzz: 24 generated 1.x files (duplicates, partial offers, cancels, recipe flips, stale data) × 3 modes, same invariants | `MigrationCorpusTest.fuzzFilesEveryMode` | pass |
| 1.x baseline = the released Stats header (Novitas 25,542,626,410; TakinaInoue 1,621,772,465; A big flip 594,710,597; Pak hem 0) | `V1BaselineCorpusTest` | pass |
| Small account: no wizard, then What's new, then the banner | `V2RuntimeTest.smallAccountUpgradesWithoutTheWizard`, client | pass |
| Large account with a large gap: kept (hybrid) without asking; its review rebuilds it | `V2RuntimeTest.largeGapUpgradesKeepingThePastAndItsReviewRebuildsIt`, `MigrationWizardTest` | pass |
| Live offers reach the journal; the v1 file only through the escape hatch; round trip to 1.x and back | `V2RuntimeTest.liveOffersReachTheJournalAndTheEscapeHatchAndSurviveARoundTrip`, `EscapeHatchRoundTripTest` | pass |
| WP1 first start: every file, the logged-in one first; no-id files wait for login; failed → empty history, Retry rebuilds; earlier betas' accounts frozen; hardcore untouched; review rebuilds | `FirstStartUpgradeTest` | pass |
| WP1 offers while an account isn't open (upgrade, follower, rebuild), folded once even twice over | `OffersDuringUpgradeTest` | pass |
| WP1 rebuild carries 2.0's facts and choices, idempotent across rebuilds | `RebuildCarriesFactsTest`, `ChoicesStayTest` | pass |
| Orders open in 1.x at the upgrade or after a visit there, with nothing filled or part-filled, that end before 2.0 looks or after; the same item again in the slot; 1.x opened once more; a rebuild | `OpenIn1xTest`, `SwitchingClientsTest`, `RandomPlayTest` | pass |
| WP1 a 2.0 client next to the Plugin Hub release; renames 1.x made while 2.0 was away | `OneClientIsOneXTest`, `RenamedWhileAwayTest` | pass |
| No v1 file write outside the escape hatch (every multi-client test) | `MultiClientFixture.assertV1FilesUntouched` | pass |
| Broken file: nothing touched, Retry works | `brokenFileFailsWithoutTouchingAnythingAndRetryWorks`, client | pass |
| Nothing but the 1.x file readers uses the 1.x model; 2.0 starts after the options and the catalog are read | `No1xDependencyTest`, `FolderOpenerTest` | pass |
| Restart: an open order under a new id isn't counted twice | `anOpenOrderSeenUnderANewIdAfterARestartIsNotCountedTwice` | pass |
| Unresolved: an upgrade puts its backlog in "Older than 2.0" (Pak hem: inbox 0, older 8); no suggestions or chat hint once 2.0 stops | `UnresolvedWiringTest` | pass |
| Memory: Novitas under `-Xmx384m`, retained after open | `MigrationMemoryTest` | 29.4 MB recalc, 15.6 MB hybrid |
| Memory, whole path (upgrade, login, W4 first pass, sidebar), Novitas under `-Xmx384m` | `IntegratedMemoryTest` | 49.7 MB recalc (ceiling 55), 27.1 MB hybrid (budget 30; 30.2 MB once under a parallel full suite) |
| Threads: Novitas from start through the automatic upgrade, login, Review, the setup window, Apply (a rebuild) and 300 observe rounds | `ThreadBudgetTest` | see below |

`ThreadBudgetTest`, Novitas hybrid, measured with no client running:

| call | worst |
|---|---:|
| client thread: observe | 10.3 ms |
| client thread: upgraded, statusOf, version | 0.1 ms |
| client thread: start, login, login slots, logout | 3.1 ms |
| EDT: setup window, choose, preview step | 7.8 ms |
| EDT: carry-in step, 1,328 items (paged 20 at a time) | 5.2 ms |
| EDT: tick, show more | 12.7 ms |
| EDT: poll | 1.8 ms |
| worker: Profit ALL / THIS_YEAR / LAST_30D / THIS_WEEK | 50 / 7 / 10 / 3 ms |
| cold JVM: first Swing layout / first carry step (not held to a frame) | 477 / 22 ms |

### Client runs

The client ran on a throwaway home (`-PrlHome`), seeded with copies of the corpus with account ids appended. It stayed
logged out the whole time. The v1 files kept their original mtime through every session and shutdown, and a restart
reopened the journals without converting again. Screenshots of that run are in [`renders/w3/`](renders/w3/) (the first-start card and the window look different now: `./gradlew renderUpgrade`, `renderMigration`):

| file | shows |
|---|---|
| `w3-01` | small account (A big flip): What's new and the banner, 594M → 569M |
| `w3-02` | Profit all time from the ledger |
| `w3-03`–`w3-09` | large account (Novitas): setup card, choose, preview (recalc and keep past), carry-in with nothing ticked, page end, one ticked |
| `w3-10`, `w3-11` | building progress, then the ledger ready after a hybrid upgrade (25.5B kept, 54 Rosewood saplings carried in) |
| `w3-12` | broken file: "Couldn't finish" with Retry and Copy details |
| `w3-13` | Data screen with the upgrade and Redo |

## 6. Wired vs stubbed

Wired:

- the ledger lifecycle and the GE pipeline (observe, login reconcile, flushes, sealing);
- `CatalogRecipes` for the engine;
- `LedgerSidebarSource` (history, profit, item page, edits);
- `LedgerLiveProvider` and the GE tracker for the W11 snapshot (w11-strip-spike.md, "Live pipeline");
- the Backup and data page (`LedgerDataSource`);
- W10 counters, through the self-check storage counters and `failedOpens`;
- W4 Unresolved, through `controller.UnresolvedWiring`:
  - per-runtime service;
  - delegating ledger, actions and Unresolved sources;
  - the [Flip] chat hint;
  - recipe catalog changes rescan.

Stubbed or off:

- **2.1 auto-switch** (`Host.autoSwitch`) is off.
- **W4 prices** use `PriceSource.NONE`, so the backlog "value now" is empty. Buy limits come from the live snapshot, because the
  item manager needs the client thread. W4's last-seen time is stored in config (`unresolvedLastSeen`).

## 7. Changes to other blocks

Each change is minimal and has a test:

- **`FlippingPlugin`:** lifecycle hooks; self-check storage counters.
- **Sidebar and live (`SidebarV2`, `LiveLoop`, `V1Sync`):** runtime sources, the Unresolved wiring, the missing-buy hint, the V1Sync relink.
- **W1 storage (`AccountStore`):** a per-file item index of the plain month (`PlainIdx`), so recalculations don't decode
  that month again for every item.
- **W2 engine (`LedgerEngine`):**
  - `submit` / `onLedgerThread`, merged with W4's `answers()`;
  - a converted journal's first derivation is logged at debug, not as a repair;
  - `itemHistory` stamps the account on converted lines that have none (`withAccount`), so W4 sees them as legacy.
- **Wizard UI (`MigrationWizard`):** test hooks; carry-in paged 20 at a time.
- **Profit chart (now `ProfitChart`):** month tooltip for monthly bars.
- **Build (`build.gradle`):** `-PrlHome` for a throwaway client home.

## 8. Open questions

**Storage and engine (W1/W2):**

- **Fixed in the perf follow-up** (perf-followup.md): the upgrade month no longer holds the whole past; a new trade
  costs 13–26 ms on the ledger thread (was ~58 ms when completed); the sidebar drops results read for another account.
- **A recalculated Novitas retains 48 MB** after the W4 first pass, over the 30 MB budget (keep past: 25.8 MB). The
  rest is ~23k open lots in the engine and ~9k backlog suggestions (perf-followup.md §1).
- **Custom ranges far back on keep past** take seconds: legacy results are filed after their last fact, so many months
  hold old `closedAt`.
- **Duplicate ids:** the engine's totals would double-count if two records shared an id. Migration now makes legacy ids unique.
- **Sync follower:** the adopt gap is still open (W7 notes).

**Sidebar:**

- **Monthly bars use UTC months.** Daily bars are local.

**Migration product decisions:**

- **Recommended mode** (WP1): upgrades pick hybrid for a large history with a gap of 10% or more, but the setup
  window's own recommendation (`MigrationWizard.recommendRecalc`) still suggests recalculating for a large gap. Align
  the two (WP2).
- **Hybrid cutover** is the upgrade time (`acct.fz`). Recipe decisions the engine refuses are counted (`skippedChoices`), and
  listed as not in effect under "Your answers".
- **What the upgrade writes is older than what the player says in 2.0**, also when another PC upgrades its copy of the file weeks later: a
  recipe is dated by its trades (the last of them), and an answer about old stock doesn't count on units with a choice of the
  player's own (`Edits.yields`).
- **Novitas recalc gap** (resolved, [recalc-gap.md](recalc-gap.md)): recalc gave 4.08B all time against v1's 25.5B
  because 1.x recipe flips were imported as decisions whose ingredients came from the oldest FIFO lots (the recipe part
  went from v1's +5.01B to −20.17B). Each flip is now imported on the buys v1 recorded: recalc gives 29.29B (recipes
  +5.00B, flips +24.29B). What is left is the rule difference between 1.x and 2.0 on plain flips (causal FIFO, sales
  without a buy left out), +3.75B on Novitas, which still opens the setup window (gap over 10%). TakinaInoue is now
  within 0.4% and upgrades silently.
- **"All accounts"** mixes upgraded accounts with 1.x ones. Unresolved counts only cover upgraded accounts.

**Edge cases not covered yet:**

- A rename while the file is locked by another client. Several clients are tested in one JVM (`TwoClientsTest`,
  `TenClientsTest`), not across machines.
- `build.lock` files are left in `accounts/`.

