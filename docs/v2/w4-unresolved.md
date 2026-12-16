# W4: Unresolved (review queue)

W4 finds sales whose profit can't be known yet, plus likely mistakes. For each one it proposes a fix that takes one
click to accept. It runs over the W2 engine (`LedgerEngine`) and fills the W5 sidebar seams.

Code: `com.flippingutilities.v2.unresolved`. Tests: `UnresolvedServiceTest` and `UnresolvedSidebarTest` (on the real
engine, in memory). Real-data harness: `RealDataUnresolvedTest` (`./gradlew unresolvedData`, see Measurements).
Renders: `docs/v2/renders/w4/` (`./gradlew renderUnresolved`).

## Pieces

| Class | Role |
|---|---|
| `Det` | Detector names, order, thresholds, base confidence, bulk-sure list, kind mapping |
| `ItemFacts` | One account+item from `engine.itemHistory`: usable fills, what covers each sale (active legs), buy prefix sums, missing runs |
| `RecipeIndex` | W8 catalog lookups: decant first, then the **best coverage** recipe (recipe-detector-eval.md), preferring one whose integer batch fits the sale; turns a `CatalogRecipe` into a ledger `Template` |
| `Detectors` | The detectors, for one snapshot. `scanItem(account, item)` (phase 1) and `stale(claims)` (phase 2, from snapshot positions only) |
| `Guesses` | Builds the records an answer writes (decision, movement, dismissal, rule) and finishes them (ids, key, `madeAt`, origin, pinned) |
| `Suggestion`, `Choice` | A finding: stable `SuggestionRecord`, what we saw, the guess and the other answers, each with its records and rule |
| `UnresolvedService` | Owns the scan thread, the view, the answers (accept/dismiss/bulk/undo), "Resolved this month" and the chat hook |
| `UnresolvedSidebar` | The W5 seams: `UnresolvedSource`, `actions(delegate)`, `ledger(delegate)` (Profit tile + History inline fix), `missingBuyHint()` |

### Threading

- Scans run on the `flipping-unresolved` thread (min priority). They read the published `LedgerSnapshot` and load item
  histories through `engine.itemHistory`, so every load is one small task on the ledger thread. They never hold the
  ledger thread for a whole pass.
- `start()` runs a full pass. After that, each snapshot triggers an **incremental** pass. It compares a per account+item
  signature (index rows of the item plus its open lots) and rescans only the items that changed, on every account (another
  account's lots change cross-account guesses). Then it reruns phase 2.
- The view (`View`) is immutable and published with a volatile write, and the sidebar reads it from its worker thread.
  Answers go through `engine.previewAll/applyAll`, and the item is dropped from the view right away (the next pass confirms it).
- Bulk answers over 200 suggestions run on `flipping-unresolved-bulk` and report progress (`BulkProgress`), which the list
  and the Older screen show.

### Detectors, in order

Each sale is claimed by the first detector that explains it, so later detectors skip it.

1. **broken** (`MISTAKE`): the same order counted twice. It catches exact duplicate signatures, and an import line matching
   a tracked order within 7 days. Guess: `delete_trade` the extra one (likely).
2. **recipe / decant** (`MADE_FROM_PARTS`): a missing buy of a product whose inputs were bought in the 7 days before. It
   checks decants first (other doses covering at least half the doses sold), then the best coverage recipe (coverage at
   least 0.5, closest to 1, ties go to more inputs; a recipe whose integer batch fits in the sale wins first). Guess: a
   `recipe` decision from the catalog template: sure, or likely when the engine's FIFO would use stock older than the
   7-day window (see below).
   A multi-output recipe (a set break, a dismantle) makes the sold item and the other outputs as co-products (records.md
   §6.3), splitting the batch cost by value (or by units without prices); coins are `otherCost`.
   **Sure is engine-checked** (review B5): after the scan, every sure recipe/decant guess is previewed through the
   engine. It stays sure only if the preview matches the estimate (±3%, at least 1,000 gp), pays the sale it was made
   for, creates no missing buy and no unknown profit; otherwise it drops to likely with the reason in "what we saw". A
   guess whose batch also pays other sales without a buy (a set's other pieces) is judged by the preview, not the estimate.
3. **cross-account** (`OTHER_ACCOUNT`): the selling account has no buy, but another account has free units bought in the 14
   days before, covering at least half the sale. Guess: a `transfer` from that account, backdated to the sale (likely). The
   selling account claims the profit.
4. **missing-buy** (`MISSING_BUY`), for everything still missing:
   - **Produced** (decision 4): if the item was never bought on any account and nothing is held, the sale is skipped and never
     shown (`produced sales skipped` below).
   - **Kept / Investments copy held**: move it to Flip for the sale (likely). Its rule is a SELL policy over `[FLIP, PERSONAL]`,
     "Sales of X also use your Kept ones".
   - **Rebought later** (within 7 days): `swap_reverse` (likely when the rebuy is still open and the item trades rarely, otherwise maybe).
   - Always offered: **From another account…** (transfer), **Enter what it cost…** (an opening movement at sale−1 plus a marker
     answer under the key), and **Leave unresolved** (a dismissal, with a dismiss rule for "always").
5. **stale** (`LONG_HELD`): Flip-pool lots at least 30 days old, minus units other guesses already claim. One suggestion per
   account+item, anchored on the oldest lot. Choices: Investments, Kept, Used up (expense, CONSUMED rule), Mark as gone
   (loss or just close), and Keep as Flip stock (dismiss rule). The guess is Investments when cost ≥ 10M or the qty ≥ 2 GE
   limits, else Kept. Confidence: maybe.
6. **reverse** (`REVERSE`): a regular v2 flip paired with a buy at least 30 days older, with a rebuy 1h to 7d after the sale,
   on an item with at most 20 trades. Guess: `swap_reverse` (likely). The other answer is "It was a regular flip", which
   writes a dismiss rule.

W2's own `rematch` suggestions (engine-raised, sure) are wrapped into the same view as `MISTAKE` rows.

Every suggestion has:

- a stable key `<detector>:<item>:<anchor trade ids, sorted>`;
- its guess as an engine decision (`SuggestionRecord.guess`);
- gp at stake and the guess's estimated profit delta (the detail preview is exact);
- a confidence (sure / likely / maybe);
- `createdBy` (`origin`): `MIGRATION` when the anchor fill is `Quality.LEGACY` (lots: order time ≤ the account's last legacy
  fill), else `LIVE`;
- "what we saw" in plain words with `{Kept}` markers.

### Answers

| Choice | Writes |
|---|---|
| guess / any choice | its records, pinned, origin `SUGGESTION`, key set; event decisions backdated to sale−1 |
| Enter what it cost… | `OPENING` movement (qty × gp at sale−1) + `ANSWER/NONE` marker with key and `m:<id>` ref |
| From another account… | transfers from the named account (by name) |
| Leave unresolved | `DISMISS/NONE` with the key |
| Always do this… | also a `RULE` (pinned, origin `USER`); `applyTo` = `FUTURE` unless "also change the earlier ones" is ticked |
| Accept N sure guesses / Older bulk | unpinned, origin `BULK`, grouped by engine component (`LedgerEngine.components`: items tied by FIFO or choices) |

Accepting sure guesses is two steps (`checkSure`, then `acceptSure`): each engine component's guesses are previewed
together; a guess that changes another's effect (two products drawing on the same inputs) is dropped to "need a look"
greedily, so what is written moves profit by exactly the previewed amount. Bulk answers apply one component per engine
command; a component that fails is reported, never half-written, and the result counts what was actually written.

Undo reverts the decisions (`revertedAt`) and deletes the movements (`del`). One undo covers a whole bulk answer and is
atomic: if a write fails part way, what was undone is put back (`Guesses.restore`) and the toast says so. After a bulk
answer or an undo the affected items are scanned again. "Resolved
this month" lists answers by key from `LedgerSnapshot.answers` and can undo each one.

Dismissals, "leave unresolved" markers and dismiss rules are filtered out of the view from the snapshot, so they persist
as decisions and survive restarts and sync.

### Sidebar (W5 seams)

- `UnresolvedSource.unresolved` gives the inbox: live suggestions only, kind order, then gp. `notCounted` is the sale value
  of missing-buy kinds. It also carries `newCount` (live suggestions newer than the last time the view was opened, persisted
  through `Options.lastSeen/saveLastSeen`), `olderCount`, `resolvedThisMonth`, `sureWhat` ("recipes and decants"), `scanning`
  and `bulkProgress`.
- **High impact first**: the list shows rows of at least 1M gp, or the top 10. "Show N smaller (X gp)" reveals the rest
  (`UnresolvedScreen.inbox`).
- `detail` gives the choices with the recommended one preselected; input choices are flagged.
- `preview` is engine-exact (`previewAll` on a copy). It shows this period's profit before→after (`engine.totals` plus the
  added/removed transactions closing in the period), earlier profit when it differs, Unresolved count before→after, not
  counted gp, and per-pool unit changes.
- `rule` returns the rule text, how many past sales it matches and the profit delta if they were changed too (a
  `FUTURE_AND_PAST` preview). For dismiss rules it's the other open suggestions it would hide. The detail page shows it
  under "Always do this…" with an opt-in "Also change the earlier ones" checkbox. Pinned rows are never touched by rules
  (engine).
- `older` gives the pre-2.0 backlog grouped by kind × age (under 90 days, 90 days to 1 year, over 1 year), with count, at
  cost, worth now, sure count, examples, and bulk answers: "Use each guess" plus the answers every row in the group shares
  (leave, Investments, Kept, Used up, Mark as gone). New screen: `UnresolvedOlderScreen`.
- `resolved` gives "Resolved this month" with undo. New screen: `UnresolvedResolvedScreen`.
- `actions(delegate)` supports `RESOLVE`: `acceptGuess`, `dismiss`, `acceptAllSure`, `applyChoice(…, always, alsoPast)`,
  `answerOlder`, `undoResolved`. Each returns a toast with undo. All other actions go to the delegate.
- `ledger(delegate)` fills the Profit tile (`showUnresolved`, count, not counted, new) and adds an **inline fix** to History
  rows of kind `MISSING_BUY` that match a suggestion (same item, account, sale time ±2 min, with a guess): "Missing buy.
  Guess: from {Kept}", Use guess / Other answers….
- **Chat**: `missingBuyHint()` is a `MissingBuyHint` for `LiveLoop.setMissingBuyHint`. The `[Flip]` line of a sale with a
  missing buy becomes "… missing buy, guess: from Kept +73M, fix it in the sidebar" once the detectors have seen the sale.
  The first line after a sale usually has no hint yet, because the detectors run after the ledger.

## Renders

`./gradlew renderUnresolved` renders 13 states at 225 and 242 px to `docs/v2/renders/w4/` (plus `sheet-*.png`). They
use a scripted demo profile (`UnresolvedDemo`: made-up trades on the sample accounts) run through the real engine,
detectors and `UnresolvedSidebar`; the rest of the sidebar comes from the W5 sample data. States: Profit tile, list
(high impact, then all), detail for a Kept missing buy (with "Always do this…" open), recipe, other account, long-held
and reverse, Older than 2.0, the accept-sure toast, Resolved this month, and the History inline fix.

## Measurements (4 corpus files)

`RealDataUnresolvedTest` loads the four real 1.x files into one profile through W2's loading (`TradePersister` →
`TradeMapper`). It uses anonymous account ids, largest first; lines older than the last 30 days get legacy quality, so the
last 30 days count as "live". Nothing from the files is committed; the harness prints aggregates only.

```
LEDGER_DATA_DIR=…/scratch/v2-poc/data LEDGER_CACHE_DIR=…/scratch/v2-poc/analysis/cache ./gradlew unresolvedData
```

**Runtime** (one JVM, inline engine, file store):

| | |
|---|---|
| Full pass, all 4 accounts | **16.2 s** for 3,015 account+items (4,018 item loads, 14.8 s of it loading); suggestions retained ~50 MB |
| Incremental pass after one day of the largest account (50 lines) | **0.9–1.7 s** |
| Engine check of sure guesses (review B5, `RealDataSureTest`) | largest account: 553 checked (300 stay sure), full pass 16 s → 54 s; others 3.2 s, 0.2 s, 15 ms |
| Accept the sure guesses, largest account's inbox (11) | batch check 18.5 s: 2 accepted, 9 need a look; written +26.5M = preview; rebuild 0 repairs; undo exact |
| "Use each sure guess" over each backlog | largest: 121 of 279, +6.02M = preview, 8,316 fewer missing units, apply 57 s, undo 69 s exact; acc2: 37 of 232, +7.06M; acc3: 22 of 29, −914K. No new unknown profit, 0 repairs |

Loading dominates. On the plugin's real store the loads are memory-mapped segment reads. The pass runs once per start,
off the ledger thread at min priority. After that, only changed items are rescanned.

**Raised per detector** (before dismissals): recipe 9,130 · decant 2,509 · missing-buy 2,466 · stale 1,741 ·
cross-account 35 · broken 27 · reverse 7. Produced sales skipped: 555.

**Open suggestions per account** (backlog = pre-2.0, inbox = last 30 days):

| account | detector | backlog | backlog at stake | inbox | inbox at stake | sure | likely | maybe | no guess |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|
| acc1 (179k orders) | broken | 5 | 992M | 0 | 0 | 0 | 5 | 0 | 0 |
| | cross-account | 12 | 117M | 1 | 14.0M | 0 | 13 | 0 | 0 |
| | decant | 563 | 1.98B | 0 | 0 | 148 | 415 | 0 | 0 |
| | missing-buy | 1,789 | 99.6B | 23 | 235M | 0 | 1 | 135 | 1,676 |
| | recipe | 8,167 | 1,183B | 102 | 27.7B | 905 | 7,364 | 0 | 0 |
| | reverse | 5 | 118M | 2 | 22.5K | 0 | 7 | 0 | 0 |
| | stale | 1,338 | 2,246B | 26 | 2.24B | 0 | 0 | 1,364 | 0 |
| acc2 (7.9k) | broken | 11 | 728K | 6 | 30.2M | 0 | 17 | 0 | 0 |
| | cross-account | 20 | 88.6M | 0 | 0 | 0 | 20 | 0 | 0 |
| | decant | 1,801 | 11.8B | 134 | 612M | 244 | 1,691 | 0 | 0 |
| | missing-buy | 284 | 1.00B | 69 | 131M | 0 | 0 | 7 | 346 |
| | recipe | 564 | 20.6B | 238 | 2.05B | 22 | 780 | 0 | 0 |
| | rematch (W2) | 0 | 0 | 18 | 0 | 18 | 0 | 0 | 0 |
| | stale | 215 | 2.57B | 59 | 693M | 0 | 0 | 274 | 0 |
| acc3 (1.5k) | broken | 4 | 195M | 0 | 0 | 0 | 4 | 0 | 0 |
| | cross-account | 2 | 5.05M | 0 | 0 | 0 | 2 | 0 | 0 |
| | decant | 2 | 83.3K | 0 | 0 | 2 | 0 | 0 | 0 |
| | missing-buy | 93 | 732M | 0 | 0 | 0 | 0 | 1 | 92 |
| | recipe | 42 | 69.1M | 0 | 0 | 38 | 4 | 0 | 0 |
| | rematch (W2) | 0 | 0 | 43 | 0 | 43 | 0 | 0 | 0 |
| | stale | 97 | 1.93B | 0 | 0 | 0 | 0 | 97 | 0 |
| acc4 (276) | broken | 1 | 144M | 0 | 0 | 0 | 1 | 0 | 0 |
| | missing-buy | 133 | 7.56B | 75 | 3.19B | 0 | 0 | 0 | 208 |
| | rematch (W2) | 0 | 0 | 2 | 0 | 2 | 0 | 0 | 0 |
| | stale | 3 | 2.90B | 4 | 2.14B | 0 | 0 | 7 | 0 |

**Inbox per typical day** (new live suggestions per active day, all kinds; in brackets, the ones of at least 1M gp):

| account | median | p90 | max | backlog |
|---|---:|---:|---:|---:|
| acc1 | 5 (4) | 11 | 12 (12) | 11,879 |
| acc2 | 14 (8) | 49 | 55 (46) | 2,895 |
| acc3 | 0 (0) | 0 | 43 (0) | 240 |
| acc4 | 0 (0) | 9 | 24 (19) | 137 |

On a busy recipe/decant account (acc2), most of the daily inbox is decants and recipes, and the sure ones go in one
click with "Accept N sure guesses". acc3's 43-row day is W2's one-time rematch. The backlog sits behind "Older than 2.0" and is
answered by group.

**Recipe precision**, against sales linked to recorded 1.x recipe flips, scored like `detector_eval.py`:

| account | labeled sales | suggestion raised | strict precision | lenient precision |
|---|---:|---:|---:|---:|
| acc1 | 36 | 33 (91.7%) | 100.0% | 100.0% |
| acc3 | 2,172 | 1,869 (86.0%) | 94.8% | 99.5% |
| acc4 | 2,702 | 2,619 (96.9%) | 99.7% | 99.9% |
| all | 4,910 | 4,521 (92.1%) | **97.7%** | 99.7% |

The target was ≥ 85%. Recipe and decant are the only detectors allowed in "Accept N sure guesses" (≥ 90%). There are 7,092
unlabeled recipe/decant suggestions (765B of sales); the top recipes are Elysian/Arcane spirit shields, Webweaver bow,
Bow of faerdhinen, Venator bow and Primordial boots, which is consistent with a big-item recipe flipper.

### Recipe guesses and old stock (found on the real data)

On the first run, accepting the largest account's 108 "sure" recipe guesses changed profit by **−14.4B**. The detector
had estimated roughly zero. One-by-one previews showed two causes:

1. **The engine's recipe nodes take FIFO lots.** A recipe without explicit lots takes the *oldest* free Flip-stock units of
   each input that exist at the sale, not the buys the detector saw in the 7 days before. acc1 holds 2.2T of 1.x lots
   that never sold, so a Torva platebody repair used damaged plates bought months earlier at ~400M each, not the ~220M ones
   bought that week.
2. **Integer batches bigger than the sale.** "Repairing Torva platebody with Bandos chestplates" integerizes to 3 damaged + 2
   chestplates → 3 platebodies. The 2 extra crafted plates then paired other missing platebody sales at the same
   inflated cost.

Fixes in W4:

- The estimate now uses what FIFO would take (`ItemFacts.fifoAt`).
- When that reaches lots older than the 7-day window, the guess drops from sure to **likely**: it leaves "Accept N sure
  guesses", and "what we saw" says older stock would be used first, so sort out the long-held lots first.
- Among recipes with enough coverage, one whose whole batch fits in the sale wins (`RecipeIndex.detect`).

Precision didn't drop (97.7% strict). The largest account's sure inbox went from 108 to 5 guesses, worth +181M.
Accounts with clean stock keep most of their guesses sure (acc3: 38 of 42).

Open for W2: a recipe decision could pin the window's buys as explicit lots. Today `refs` reserve a whole fill, so a
partial use isn't possible. That would let these guesses stay sure even on accounts with old stock.

## Deviations and open questions

- **Not wired into the plugin yet.** The plugin still builds the sidebar from `V1SidebarSource`, and nothing creates a
  `LedgerEngine` until W1/W3 land. Wiring is this, where the engine is created:
  ```java
  UnresolvedService svc = new UnresolvedService(engine, options); svc.start();
  UnresolvedSidebar u = new UnresolvedSidebar(svc, engine, sidebarOptions);
  sources.unresolved(u).ledger(u.ledger(ledger)).actions(u.actions(actions)).version(() -> v + u.version());
  liveLoop.setMissingBuyHint(u.missingBuyHint());
  ```
  `lastSeen` / `saveLastSeen` should be persisted in the profile settings (W9).
- **Multi-lot answers write several decisions that share one key** (one move per lot for long-held, one recipe per missing
  run). `SuggestionRecord.guess` holds the first. Undo and "Resolved this month" group them by key.
- **"Always do this…" for recipes, cross-account and reverse.** The rule model has no policy for "always make X from Y",
  "always transfer from Z" or "always reverse", and the validator needs a policy or `dismiss`. So these choices offer only
  the "leave unresolved" variant (a dismiss rule). Owner: W2/W8, if wanted.
- **Suggestion records (`sug`) are not persisted.** The view is recomputed at start (16 s on the corpus, in the
  background). Only answers persist. `SuggestionRecord` stays the wire shape for sync if needed later.
- **Produced items**: the rule is "never bought on any account and nothing held" → skipped. A user-set PRODUCED policy (W2
  rule) takes over from it once set.
- **Stale stake on acc1 (2.2T at cost)** is the cost of every Flip-pool lot older than 30 days on a 179k-order account
  (1.x left many buys unsold or sold off-tracker). It is grouped by age in the backlog, and "Over 1 year → Mark all as gone:
  just close" clears it with no profit change.
- **Stuck or partial trades** (not complete) are skipped by the detectors until they finish.
- W2 engine changes made here: `LedgerSnapshot.activity` and `answers`, `previewAll/applyAll` (several records in one
  engine command), and a fix for voids of deleted movements (they were indexed with no items, so `itemHistory` kept the tx active).
