# W2 engine: API, memory and latency

Status 2026-12-15, package `com.flippingutilities.v2.ledger`. The record schema is [records.md](records.md) (changes
made by W2 are in its §20). Equivalence with fifo_v2 is in [w2-equivalence.md](w2-equivalence.md).

## Shape

| class | role |
|---|---|
| `Ledger` | The matching engine on one set of books: reservations, then causal FIFO, the time-range rule, per-fill tax (`Tax`), pools, reverse flips (swap and undo), open shorts, recipe trees, produced, consumed and writeoff, groups, transfers, decisions and rules, pins, late data, legacy results. It is single-threaded and deterministic. `apply(account, line, arrivedAt)` returns the lines to journal. The class is a facade over its parts (below). |
| `LedgerEngine` | The facade. One ledger thread is the single writer. It handles the hot ledger, component ledgers, derived state, previews and reports, and publishes an immutable `LedgerSnapshot` after every command. The class holds the public API and the ledger thread; the work is done by its parts (below). |
| `LedgerStore` | The persistence interface W1 implements: journals per account, per-item loads, derived state. `InMemoryLedgerStore` is for tests. `FileTestStore` (test code) is the disk stand-in used for the memory budgets. |
| `LedgerSnapshot` / `LedgerPosition` | Positions per account and item: held qty by pool, cost, avg cost, heldSince, break-even after tax, value now, profit if sold, last sale, open lots. Also holdings by pool, session sales and totals, unresolved totals, suggestions, and the hot window's transactions. |
| `Preview` | What a choice does: added and removed transactions, profit delta, unresolved delta, lot deltas, and timings. |
| `PeriodTotals` | Totals of `[from, to)` from saved transactions only. Whole months come from the index, partial months from the transactions themselves. |
| `RecipeCatalog` | The W8 seam: a recipe template becomes a `recipe` decision tree. |
| `IdSource`, `PriceSource` | Transaction ids (random UUIDs in production) and the unit value used by produced items in `market` mode and by "value now". |

The parts of `Ledger` and `LedgerEngine` are package-private classes, one concern each. They are owned by the ledger thread and get what they use through their constructors. `LedgerState` and `EngineState` hold the state they share.

| `Ledger` part | role |
|---|---|
| `LedgerState` | Shared state: books, sources, transactions, decisions, policies, undo, stats. |
| `LotIndex` | Open lots per book and pool. |
| `DecisionIndex` | Effective decisions per source and target, rebuilt lazily after a change. |
| `Policies` | Pools, rules and trade flags for a source. |
| `Sources` | Source lookup, seeding, and compact stub books (`StubLots`) with their hydration. |
| `Reconciler` | Content keys of transactions and stored-id adoption. |
| `Transactions` | Transaction lifecycle: create, finish, activate, supersede, commit. |
| `LegacyFreeze` | Frozen v1 results and the lots they claim. |
| `Matcher`, `RecipeMatcher` | Matching at the frontier: causal FIFO, open shorts, recipe trees. |
| `Rematcher` | Recalculation: release, restore lots, reserve, replay, regroup. |
| `Reservations` | The units each decision holds in one recalculation, worked out only for the decisions it reaches. |
| `Choices` | Decisions and policies: validation, scope and change. |
| `Facts` | Fills, trades and movements. |
| `LedgerBatch`, `LedgerUndo` | `applyAll` (batches, quiet mode); what a recalculation changed, saved as it goes, to put a refused recipe or a batch back. |

| `LedgerEngine` part | role |
|---|---|
| `EngineState` | Shared state: store, options, ledger thread, hot ledger, index, choices, hot window, settle state. |
| `ItemTags` | Items a record concerns (static). |
| `ComponentGraph` | Ties, clusters and components; which accounts are or were linked (`everLinked`). |
| `SyncRoles` | Sync v2 writer and follower accounts. |
| `SnapshotPublisher` | Snapshots, the open-lot cache and the hot window. |
| `PeriodReports` | `totals`: whole months from the index, cut months from the hot window or one read of the journal. |
| `Journal` | Journal writes and what was journaled. |
| `LiveTransactions` | The transactions of several journals that weren't voided, in whatever order the lines come. |
| `ComponentBuilder` | Component ledgers: gather, replay, repair, reseed, adopt. |
| `RebuildAnswers` | Choices made during a rebuild (`answerOnRebuild`). |
| `Rebuilds` | Whole-cluster rebuilds and the journal scan. |
| `RemoteSettler` | The sliced settle of pulled lines (`settleRemote`). |
| `EngineCommands` | Appends and component-path commands. |
| `PreparedGroups` | The ledger-thread and replay halves of `prepare` / `commit` (W4 bulk answers). |
| `EngineLoader` | Open, flush and follow. |

### How a command runs

- **In order (the live case).** The fact goes to the hot ledger's fast path. Its transactions are journaled right after it, the index is updated incrementally, and a new snapshot is published. No item history is loaded.
- **Needs a recalculation.** This covers late data, a decision, a policy, a trade's flags changing, a movement edit, and a legacy result on a stub book. The engine loads the affected items' full history with `loadItem`. That history spans the accounts of the group and transfer cluster, and the items tied together by decisions and multi-item legacy results. It replays the history on a fresh `Ledger` and maps the rebuilt transactions to the stored ids by content (`adoptStoredIds`; any divergence is journaled as a repair). Then it applies the command, journals the output, and re-seeds the hot ledger's books for those items from the component ledger.
- **Preview.** Same path, but the component ledger is thrown away, so a preview is exactly what an apply would journal (`LedgerEngineTest.previewIsWhatApplyJournals`).
- **Account-wide choices** (policies or rules without an item) run on every component of the cluster, one at a time.
- **Open.** Derived state (`lots.json.gz` open lots, the index, and the engine state) plus the hot window (2 arrival months) plus every choice. Lines journaled after the derived state was saved (after a crash, or lines from another device) refresh only their items. Another PC's lines go to the months they were recorded in, before the position the state was saved at: `lots.json.gz` keeps how far each month was (`ends`) and how many lines were dead, and a state that missed some is refused. Missing or stale derived state means a rebuild, one component at a time.

### Two accounts with the same trades

A player copied a 1.x file to another name: both accounts have its trades under the same ids. The hot ledger has one source per id, the
account's that was opened first.

- The open lots of the other one are kept next to it, per book (`Book.twins`): compact, in its stock and in its saved figures, never a source.
- Its trades and movements are calculated with the item's history (as "Needs a recalculation" above), read from its own journal, also for the
  items the two don't share. The first account's trades keep the fast path, as every other account's do. On an item with 5,800 orders one
  such calculation takes about half a second on the ledger thread.
- When the first one is deleted, the other one's lots are normal sources again: a delete opens the engine anew.
- The ledger keeps one line per trade id, so what an item was last bought or sold for can miss on one of the two when that was a shared trade.
- Until `ENGINE_VERSION` 7 the second one's lots were left out: it showed no stock, and lost it for good when the first one was deleted
  after something was recorded on it. A change of the version has every account's figures calculated from its journal at the next start:
  about 20 s for 180,000 orders, under 1 s for 8,000.
- Tests: `SameTradesTest` (each one as if it were alone), `MultiPcSyncTest.oneOfTwoWithTheSameFileIsDeleted`.

### Which journal has a transaction

What follows from a command is written into the journal of the account it was applied to, also when it is another account's: after
"Bought on Main", the flip of Alt's sale and what it replaced are in Main's journal. So a transaction and its void can be in
different journals (with sync, each goes into its own account's journal: [sync.md](sync.md), "Linked accounts"), and when the accounts are no longer linked (the answer taken back, the group split), those lines stay where they
are. Whoever reads an account's transactions from journals has to:

- read every journal of `LedgerEngine.journalsOf(account)`: the accounts it is or ever was linked with, also over a third one;
- take only the account's own (`x.acct`; converted 1.x lines don't name it: the journal's), and every void (`LiveTransactions`).

The item page, the detectors, period totals, the spreadsheet, the question about trades removed from the 1.x file and sync's check
of the saved results all do (`AcrossAccountsTest`: after random answers, undos, transfers, rebuilds, restores and deletions, they
agree on units and profit). An account whose folder goes or comes back (delete, bring back, restore, "Calculate again") takes some
of the others' lines with it: those accounts are recalculated. Each saved state says which linked accounts were here (`with` in the
engine state), and opening recalculates an account when that changed: after a delete and a bring back, when RuneLite died before that
calculation, and in a second client. A restore and "Calculate again" don't open everything: `V2Runtime.calculateLinked` does it there.
An account whose folder is moved aside for a moment, or that has none, isn't read, and nothing is written for it
(`LedgerStore.isAway`, `isHere`): a choice of it is refused (an answer taken back after the delete), and units that were moved to it
are in nobody's stock until it is here (`LinkedAccountGoneTest`).

### Guarantees tested

- **The engine journals exactly what one plain `Ledger` holding everything derives** (`LedgerEngineTest`, 30 random seeds each). Paths covered:
  - in order;
  - reopen from derived state;
  - crash before the derived state was saved;
  - rebuild without derived state;
  - late data within 24 h with frequent reopens (726 component recalculations);
  - late data beyond 24 h, then accepting the suggestions.
- **Every shared fixture through the engine** (`EngineFixturesTest`, 36 cases): once in one session, and once reopening after every line, so every decision runs on stub books. This covers swaps and undo, awaiting re-buy, pools, recipe trees, groups, produced items, writeoffs, rules applied to the past, legacy fills and transfers.
- **Decisions across reopens** (`EngineDecisionsTest`): swap to reverse and undo (restores the original pairing exactly), an open short partially closed by later buys in the hot ledger, a recipe from the catalog seam and its undo, positions and break-even.
- **Hybrid freeze** (`HybridFreezeTest`): legacy results stay as journaled, units they don't use carry into live matching, a rematch never touches them, numbers-only results count in reports, and moving the cutover recalculates.
- **`checkInvariants()`** runs after every line in the fixtures and after every step in the decision and hybrid tests.

### Correctness rules (v2.0 review, `EngineReviewRegressionTest`)

- **Choices are atomic.** A choice that is refused, or a wide (account-wide) command that fails on one component, journals
  nothing: the choice lines are journaled last, and a failure rolls the touched items back by rebuild (B3, M17).
- **A recipe is strict only at its own line.** A recipe decision the books can't fund is refused when it is applied, and
  again when its own journal line is replayed. In any later recalculation (late data took its inputs) it degrades: the
  unfunded part becomes a missing buy and the recipe's profit is never silently dropped.
- **Sub-ranges of a tree scale** (M15): a recipe node that uses part of a batch scales its children and co-products.
  When a later choice has some units of the sale, the recipe takes only its share of the purchases it names, and the others are in stock again
  (`RecipeMatcher.explicitLotCaps`, `aChoiceAboutSomeUnitsFreesTheirPurchases`).
- **Each transaction keeps its own item** after a reopen (M16), so multi-item transactions report per item.
- **The late-data watermark (`Book.consumedTo`) is never lowered**, so a rebuild can't re-open consumed units.
- **Rematch is reversible** (M18): what a rematch dropped is remembered (`droppedBy`) and its undo restores it exactly.
- **Frozen v1 results survive rebuilds** (L1): a component rebuild claims the inputs of frozen legacy results before the
  arrival-order replay (`claimLegacy`), so creating an account group no longer voids them, and repair never voids one.
  Legacy results pulled from another device are applied and journaled (L2).
- **A recalculation looks only at what it reaches, with the same result** (`RecalculationTest`). An upgrade that
  recalculates imports one decision per 1.x recipe flip (2,000 to 3,000 on the corpus) and recalculates after each, so work
  over the whole ledger per recalculation added up to a third of the upgrade. Two shortcuts, both compared with doing all of it:
  - `Reservations` works out the decisions replayed, plus the earlier ones they share a buy with (directly or through
    others): only those decide which units are left.
  - Restoring lots skips a source whose units are all used, or whose free units are already in their base pool.
- **`components(account, items)`** returns the engine components (union-find over FIFO and choice ties) used by the
  Unresolved batch checks.

## Memory and latency (CI: `MemoryBudgetTest`)

Synthetic account with the rank curve of the largest real file: 2,069 items, 179,393 orders, top item 6,363 orders, median item 4, spread over 3 years. It is journaled through the engine with a reopen every month, on a disk store (79 MB journal), so the heap holds only what the engine keeps.

| budget (records.md §16) | measured | how |
|---|---|---|
| Novitas-size, retained after login ≤ 30 MB | **10.9 MB** (3,067 open lots, 3,763 hot-window transactions); login 180–230 ms | heap after GC, before vs after `open()` |
| Novitas-size, peak during a full replay ≤ 80 MB | **fits in `-Xmx80m`**: full rebuild in 13–15.5 s (2,069 components, 0 repairs) | child JVM with a hard heap limit |
| Novitas-size login under a hard limit | fits in `-Xmx40m` (2.1 s) | child JVM |
| median account (~8k orders, 120 items) retained ≤ 5 MB | **0.5 MB** | heap after GC |

**Real files through the engine facade** (opt-in `ledgerData`, read-only, aggregates only; journaled day by day
with a reopen every month on the disk test store):

| account | orders | journal == one ledger | login retained | preview on the largest item | full rebuild from disk |
|---|---:|---|---|---|---|
| acc1 (Novitas) | 179,429 | yes | **21.3 MB** (26,171 open lots), 254 ms | **5,793-order item: median 573–602 ms** (load 180–280, replay 155–185, apply+diff 115–125) | 11.8–12.9 s, 2,066 components, 0 repairs |
| acc2 | 7,920 | yes | **3.9 MB** (3,799 open lots) | 452-order item: 20 ms | 0.8 s |
| acc3 | 1,493 | yes | 0.5 MB | 275-order item: 27 ms (484 transactions changed) | 0.3 s |
| acc4 | 276 | yes | 0.1 MB | (no buy on its largest item) | <0.2 s |

The real Novitas file has far more open lots than the synthetic one (26k: its v1 history leaves many buys
unmatched), which is what the 21.3 MB is made of; it stays under the 30 MB budget. Open lots are the next thing to
compact if the budget gets tight (one object per lot today).

For comparison, one `Ledger` holding the whole real Novitas file takes 137.8 MB. A full replay of the real file in one ledger takes 3.6 s; a per-component rebuild from disk takes about 4× that, mostly loading.

**Preview latency on the largest item** (6,363 orders, 15,124 journal lines): median 456–536 ms. It breaks down as:

| step | time |
|---|---|
| load (test disk store: one seek per line plus a JSON parse) | ~240 ms |
| replay | ~140 ms |
| apply and diff (deleting its first buy re-matches the whole item) | ~80–115 ms |

The apply of the same decision takes the same time, plus the journal write. W1's store decides the load part. Small items take a few ms.

**Hot path:** 358,786 in-order commands while writing the synthetic account (no component builds). The fill rate is the one measured in w2-equivalence.md (about 20 µs per fill in one ledger).

## Notes for the other workstreams

**W1 (storage).** Implement `LedgerStore`, called from the ledger thread only.
- `loadItem` must return every line whose `StoredRecord.items` contains the item, all months, in position order. It is the hot path of every recalculation and preview, so per-item offsets matter most.
- `loadHot(fromMonth)` returns the months from `fromMonth` on, plus every `acct`, `pol` and `d` line of older months.
- `DerivedState.engineState` is an opaque string: store it verbatim. `OpenLot.orderTime` was added.
- Positions only need to be increasing per account.
- Accounts without a journal of their own (a transfer target, a group member) still get `saveDerived` and `loadDerived` calls, unless `isHere` says that this PC doesn't have them (deleted, never here): a folder made for them would be in the way of the real one. Such an account isn't open; its first line here rebuilds it with the accounts it is linked with, so units moved to it are there (`EngineCommands.doAppend`). `accounts()` may omit them; the engine finds them through transfers and groups.
- Profile lines (`grp`) go through `appendProfile`.

**W3 (migration).**
- Journal the converted facts, then the legacy results (`x` with `m: legacy`, `pv: legacy@1`, legs whenever possible), and set `acct.fz` for a hybrid, all through `LedgerEngine.append`. Legacy results must come before live matching uses their units; otherwise they are refused.
- Numbers-only results are allowed (they count in reports under item 0).
- Recalc and fresh are plain appends without `fz`. "Fresh + carry-in" is a movement in.
- Removing or moving `fz` later is a full recalculation of the account. Run it as a background job: the engine rebuilds the cluster.

**W4 / W5 (UI).**
- Read `LedgerSnapshot` (volatile, O(1)) and listen with `addListener`; listeners run on the ledger thread.
- `preview(account, choice, items…)` then `apply(...)`. Pass the items the choice concerns: without them, a choice whose refs are no longer in the hot ledger is treated as account-wide, which is slow but correct.
- `previewInSteps(...)` is `previewAll` for a caller that can wait (never the client thread or Swing's). It reads the journal a month per step of the ledger thread and recalculates on the caller's thread, so live trades go first even when an item has 100,000 lines. When a trade changes the same items meanwhile it starts over; the third time it is done in one step.
- `totals(from, to, accounts)` for periods; `totals(spans, accounts)` for a period and its chart bars (one read for all).
- `itemHistory(account, item)` for the item view. `itemHistories(account, items)` gives the same for several items at once, for whoever goes through an account; it blocks its caller, so never on the client thread or Swing's.
- Suggestions come from `snapshot().getSuggestions()`. Accepting one is `apply` of its `guess` (with `id`, `madeAt` and `origin` set).

**W7 (sync).**
- `appendRemote(account, lines)` applies another device's facts and choices with their original arrival time. It re-derives transactions locally and adopts the remote id whenever the content matches, so both journals converge without id conflicts.
- Pull before matching on login: call `appendRemote` before `append` of the login's fills.
- `Ledger.signature(x)` is the content key. Ids, `cr`, `sup`, `pv`, `n` and `ext` don't count.

**W8 (recipes).** Implement `RecipeCatalog` over the catalog.
- `RecipeCatalog.decision(...)` builds the FIFO-node tree for a product sale. It rounds batches up, and the extra product units become a root leftover craft lot.
- Fractional quantities and by-products are scaled or split by the adapter.
- Units left over of a batch, and its co-products, are lots of their own (`<decision>...`). A choice about such a lot (keep, write
  off, move to another account) stays when the recipe is made anew, and applies as soon as the lot is there
  (`Rematcher.keepForChoices`). One moved to another account for a sale from before the recipe covers that sale.
  `RecipeLotChoicesTest`.

**W11 (live loop).** Implement `LiveSnapshotProvider` over `LedgerEngine`:
- `current()` builds from `snapshot()`.
- `Position` maps field by field from `LedgerPosition` (`heldQty`, `costTotal`, `heldSince`, `breakEven`, `profitIfSoldNow`, `lastSale`, `openLots`).
- `onSalesFinished` comes from the difference between two snapshots' `sessionSales`.
- Slots and market prices stay W11's. GE limits count the buys 2.0 recorded (`v2.live.BuyWindow`, see w3-migration.md).

I left the adapter out of this PR because `live.*` is not on v2/main yet.

## Not done / limits

- **merch_next progress across items.** A component ledger only sees its own items, so a `merch_next` policy that spans items and is recalculated mid-history counts only that component's sales. The hot ledger carries the running total forward correctly.
- **Movement edits whose original line is outside the hot window and in order.** These are treated as new facts. Late edits (the usual case) are recalculated properly.
- **The hot fast path (about 20 µs per fill) has not been optimized.** It is far below the live rate.
