# W4: Unresolved (review queue)

W4 finds sales whose profit can't be known yet, plus likely mistakes. For each one it proposes a fix that takes one
click to accept. It runs over the W2 engine (`LedgerEngine`) and fills the W5 sidebar seams.

Code: `com.flippingutilities.v2.unresolved`, and its sidebar adapter in `v2.ui.unresolved`. Tests:
`UnresolvedServiceTest` and `UnresolvedSidebarTest` (on the real engine, in memory). Real-data harness:
`RealDataUnresolvedTest` (`./gradlew unresolvedData`, see Measurements).
Renders: `./gradlew renderUnresolved -Pout=<dir>` (see Renders).

## Pieces

| Class | Role |
|---|---|
| `Det` | Detector names, order, thresholds, base confidence, bulk-sure list, kind mapping |
| `ItemFacts` | One account+item from `engine.itemHistory`: usable fills, what covers each sale (active legs), buy prefix sums, missing runs |
| `RecipeIndex` | W8 catalog lookups: decant first, then the **best coverage** recipe (recipe-detector-eval.md), preferring one whose integer batch fits the sale; turns a `CatalogRecipe` into a ledger `Template` |
| `Detectors` | The detectors, for one snapshot. `scanItem(account, item)` (phase 1) and `stale(claims)` (phase 2, from snapshot positions only) |
| `Guesses` | Builds the records an answer writes (decision, movement, dismissal, rule) and finishes them (ids, key, `madeAt`, origin, pinned) |
| `Suggestion`, `Choice` | A finding: stable `SuggestionRecord`, what we saw, the guess and the other answers, each with its records and rule |
| `UnresolvedService` | The facade the plugin and the sidebar use: owns the three executors, wires the pieces below, keeps the public API and value types (`View`, `Applied`, `SureBatch`, `Plan`, ...) and the chat hook (`forSale`) |
| `ScanCoordinator` | Phase 1 and 2 on the `flipping-unresolved` thread: the full pass with the pass cache (`CacheRun`), incremental passes, rescans after an answer, lean rows' full forms (`full`, `rescanned`), the `Detectors` factory and the per account+item signatures |
| `GuessVerifier` | Engine checks of sure guesses (`Checked`, cached by check id and fingerprint), the lazy backlog checker, broken-order removal previews (`removalCache`), the preview judgements (`problem`, `losesPairs`, `clean`) |
| `SuggestionStore` | The published `View` (`publish`, `hide`, the dismissal `Filter`), suggestion lists by scope, the "new" badge |
| `AnswerService` | One answer: `plan`, `preview`, `ruleEffect`, `accept`, `undo`, `undoResolved`; the all-or-nothing `runAll` (taken back, last first, on a failure) |
| `FollowedAnswers` | Gives what an order sells after its answer the same answer, and takes those back with it |
| `BulkAnswers` | Many answers: sure batches (`checkSure`, `sureBatch` ahead of the click, `acceptSure`), `bulk`/`checkBulk`/`bulkAsync`, grouping by engine component, background progress |
| `ResolvedHistory` | "Your answers": the answers of the last 30 days by key, described in words; before them, however old, every choice that isn't in effect (`LedgerSnapshot.getNotApplied`: its trades are hidden, missing or used elsewhere), also edits made on an item's page |
| `UnresolvedSidebar` (`v2.ui.unresolved`) | The W5 seams: `UnresolvedSource`, `actions(delegate)`, `ledger(delegate)` (Profit tile + History inline fix), `missingBuyHint()` |

### Threading

- Each piece's class comment says which thread owns its fields. `UnresolvedService` creates and shuts down the three
  executors (`flipping-unresolved`, `-bulk`, `-check`) and hands them to the pieces.
- Scans run on the `flipping-unresolved` thread (min priority). They read the published `LedgerSnapshot` and load item
  histories through `engine.itemHistory`, so every load is one small task on the ledger thread. They never hold the
  ledger thread for a whole pass.
- **A full pass reads items together** (`ItemLoads`): a closed month costs nearly the same to read for one item as for
  sixty. The pass says which items it scans next, and `engine.itemHistories` reads up to 64 of them, 4,000 lines at most
  (2 to 3 MB; counted in the month index before reading), one month per task on the ledger thread. When the ledger
  changes between two of those tasks, the batch is dropped, the item is read alone, and the next batch is smaller. Nothing
  depends on the batches: an item that isn't in one is read when it is asked for.
- `start()` runs a full pass. After that, each snapshot triggers an **incremental** pass. It compares a per account+item
  signature (index rows of the item plus its open lots) and rescans the items that changed, on every account (another
  account's lots change cross-account guesses), plus the items whose last scan **loaded** a changed item (a recipe
  product whose input was bought late, a decant's other doses). Each scan records the items it loaded; an item kept from
  the pass cache has no such record yet, so it is rescanned whenever one of its recipe inputs changes (the old, wider
  rule). Phase 2 then reruns only for the changed account+items and those whose claim totals changed; every hour (and
  when the clock goes back) it reruns for every lot, because its rows age (90 days held, limits, live prices) without
  any snapshot change.
- The view (`View`) is immutable and published with a volatile write, and the sidebar reads it from its worker thread.
  Answers go through `engine.previewAll/applyAll`, and the item is dropped from the view right away (the next pass confirms it).
- Bulk answers over `Options.backgroundBulk` (200) suggestions run on `flipping-unresolved-bulk` and report progress
  (`BulkProgress`), which the list and the Older screen show; with several running, the oldest one's. A failure part way
  reaches the caller's callback (`bulkAsync(..., (applied, failure) -> ...)`) with what was written before it, and the
  sidebar shows it for a minute instead of the toast.
- Engine checks of pre-2.0 backlog guesses run lazily (see "Lazy checks of backlog guesses"): in chunks of 8 on
  `flipping-unresolved`, queued behind the passes, while the Older screen is showing. Batch checks for the "Accept N sure
  guesses" and "Yes to the N sure guesses" labels run on `flipping-unresolved-check` (min priority).

### Detectors, in order

Each sale is claimed by the first detector that explains it, so later detectors skip it.

1. **broken** (`MISTAKE`): the same order counted twice. It catches exact duplicate signatures, and an import line matching
   a tracked order within 7 days. Guess: `delete_trade` the extra one (likely).
   It also asks about two records of orders just alike in one slot, from two PCs, that one order explains and that nothing proves to be
   one (`RecordedTwice`, sync.md "One order, two PCs"). The extra one is the one with fewer units: the other has them all. Nothing is
   asked about records that contradict each other, nor about those that get joined. "Both orders are real" ends the question for good.
   An item with such a row is scanned again at every change: another item's order in between makes them two.
2. **recipe / decant** (`MADE_FROM_PARTS`): a missing buy of a product whose inputs were bought in the 7 days before. It
   checks decants first (other doses covering at least half the doses sold), then the best coverage recipe (coverage at
   least 0.5, closest to 1, ties go to more inputs; a recipe whose integer batch fits in the sale wins first). Guess: a
   `recipe` decision from the catalog template: sure, or likely when the engine's FIFO would use stock older than the
   7-day window (see below).
   Where Flip stock has enough for only some of the batches, the guess is likely, says for how many units, and its figure is
   the profit of those (`Detectors.costOf`): what the ledger books, the rest being without a cost. It shows no figure when some of
   the ingredients were bought, sold on their own, used or kept between two parts of the sale: which units have a cost then depends on
   what was there at each part. Nor when some weren't bought (opening stock, made, from another account) or changed pools in a way
   `ItemFacts` doesn't follow (`unclearAt`): the ledger can take those. Units kept or invested before the sale don't count as there.
   When nothing at all was left before the sale, the ledger refuses the guess; the question stays, and says that it needs another
   answer. `OrdersInPartsTest.theFigureIsWhatTheAnswerBooks` compares the figures with the ledger over random sales.
   Parts that sold before any ingredient was bought aren't in the answer: they stay without a buy, a question of their own.
   A multi-output recipe (a set break, a dismantle) makes the sold item and the other outputs as co-products (records.md
   §6.3), splitting the batch cost by the outputs' latest wiki prices, rounded to 8 steps per doubling (`PriceBuckets`,
   within ±4.5%), or by units when one has no price; coins are `otherCost`. The rounding keeps a guess's estimate (and
   the pass cache) the same while prices move by a few percent. The batch is built by `v2/recipes/RecipeTemplates`,
   which the engine's recipe seam (`CatalogRecipes`) also uses.
   **Sure is engine-checked** (review B5): every sure recipe/decant guess is previewed through the engine. It stays
   sure only if the preview matches the estimate (±3%, at least 1,000 gp), pays the sale it was made for, creates no
   missing buy and no unknown profit; otherwise it drops to likely with the reason in "what we saw". A guess whose batch
   also pays other sales without a buy (a set's other pieces) is judged by the preview, not the estimate. Live guesses
   are checked during the scan; pre-2.0 backlog guesses are checked lazily and show "not checked yet" (likely) until then.
3. **cross-account** (`OTHER_ACCOUNT`): the selling account has no buy, but another account has free units bought in the 14
   days before, covering at least half the sale. Guess: a `transfer` of every lot it has free, oldest first, backdated to
   the sale (likely). The selling account claims the profit. Up to 3 other accounts with units are offered as "Bought on X".
4. **missing-buy** (`MISSING_BUY`), for everything still missing:
   - **Produced** (decision 4): if the item was never bought on any account and nothing is held, the sale is skipped and never
     shown (`produced sales skipped` below).
   - **Kept / Investments copy held**: move it to Flip for the sale (likely). Its rule is a SELL policy over `[FLIP, PERSONAL]`,
     "Sales of X also use your Kept ones".
   - **Rebought later** (within 7 days): `swap_reverse` (likely when the rebuy is still open and the item trades rarely, otherwise maybe).
   - **Bought on X** for each other account that has units (choice id `account:<id>`, a transfer).
   - Always offered: **I know what it cost** (an opening movement at sale−1 plus a marker answer under the key; the amount is
     for each one, at most `AnswerService.MAX_PRICE`), and **Not a flip, or not sure** (a dismissal, with a dismiss rule for "always").
5. **stale** (`LONG_HELD`): Flip-pool lots at least 30 days old, minus units other guesses already claim. One suggestion per
   account+item, anchored on the oldest lot. Choices: Investments, Kept, Used up (expense, CONSUMED rule), Sold or used elsewhere
   (close, reason `outside`, dated like used up), and Still flipping it
   (dismiss rule). The loss answer (Used up) isn't offered on a row or a group whose cost is more than
   its accounts' all-time profit (`Det.lossOutOfScale`; see w3-migration.md "Old stock at
   upgrade time"). The guess is Investments when cost ≥ 10M or the qty ≥ 2 GE
   limits, else Kept. Confidence: maybe.
6. **reverse** (`REVERSE`): a regular v2 flip paired with a buy at least 30 days older, with a rebuy 1h to 7d after the sale,
   on an item with at most 20 trades. Guess: `swap_reverse` (likely). The other answer is "It was a regular flip", which
   writes a dismiss rule. A sale the player already said the origin of ("It was one I kept") isn't asked about this way
   (`SuggestionStore.Filter`); taking that answer back lets the question return.

W2's own `rematch` suggestions (engine-raised, sure) are wrapped into the same view as `MISTAKE` rows.

Every suggestion has:

- a stable key `<detector>:<item>:<anchor trade ids, sorted>`;
- its guess as an engine decision (`SuggestionRecord.guess`);
- gp at stake and the guess's estimated profit delta (the detail preview is exact);
- a confidence (sure / likely / maybe);
- `createdBy` (`origin`): `MIGRATION` when the anchor fill is `Quality.LEGACY` (lots: order time ≤ the account's last legacy
  fill), else `LIVE`;
- "what we saw" in plain words, and a guess text that reads as a question with a "?" behind it ("One you kept").

### Answers

| Choice | Writes |
|---|---|
| guess / any choice | its records, pinned, origin `SUGGESTION`, key set; event decisions backdated to sale−1 |
| I know what it cost | `OPENING` movement (qty × gp at sale−1) + `ANSWER/NONE` marker with key and `m:<id>` ref. It is for the units sold so far; what the order sells after it gets the same cost each, in a movement of its own |
| Bought on X | transfers of that account's lots, oldest first, as many units as the sale needs |
| Not a flip, or not sure / It was a regular flip / Both orders are real / Still flipping it | `DISMISS/NONE` with the key |
| Always do this | also a `RULE` (pinned, origin `USER`); `applyTo` = `FUTURE` unless "also change the earlier ones" is ticked |
| Accept N sure guesses / Older bulk | unpinned, origin `BULK`, grouped by engine component (`LedgerEngine.components`: items tied by FIFO or choices) |

An answer that has a buy for only a part of a sale (3 of 5) books that part; the rest stays a question of its own.

A sale can be answered while its order is still in a slot. The answer holds for what the order sells after that: a recipe or decant by
itself (the engine makes the later parts), "I kept these", "Bought on X" and "I know what it cost" through `FollowedAnswers`. These name lots
or a cost, so each later part gets an answer of its own, with the question's own choice for its units. The end is that of the same answer
given once when the order is over (`FollowedAnswersTest.theSameAsOneAnswerAtTheEnd`), also with a purchase that arrives late.

- Followed are answers given while their order sold (`"fl":1` on the decision), the newest one of the sale. An answer of an older 2.0 build,
  or one given after the order ended, isn't.
- After each full pass, and also at a start for what 1.x or another PC sold meanwhile. The player sees nothing of it: the part isn't in the
  list or on the tab's dot, and there is no message. The [Flip] line of the finished sale waits up to 5 s for the last part's answer.
- The PC that writes the account does it. On the others the part waits for its answer for 10 minutes (`OTHER_PC_MS`), then it is a question
  there. Two PCs that both do it write the same records: the ids are `<first answer>.f<time of the part>`, in base 36, and `-1`, `-2`... for
  more records.
- The later answers have the first one's key: one row under "Your answers", and "Undo", there or in the message, takes all of them back. An
  answer that was taken back on another PC takes the later ones with it here (`takeBack`). A new answer is about all that is open then, and
  what sells after it follows the new one.
- With both PCs offline, one can follow an answer that the other takes back or changes. The later answers go when this PC hears of it, and a
  part that had the old answer is asked about, or follows the new one. Both PCs and the site end the same.
- What there isn't enough for (fewer units kept, or on X, than the order sells) waits as below.

What an answer can't be followed for isn't asked about at every part: it waits
(`SuggestionStore.waiting`) and is one question when the order ends, whoever saw it end (its trade is no longer in
`LedgerSnapshot.selling`). An order that sold nothing since last month began isn't waited for, so one whose end nobody sees is
asked about too.
The waiting units are in no profit: `UnresolvedSnapshot.notCounted` and `ProfitSnapshot.unresolvedNotCounted` include them, the
page says that they are asked about later, and it doesn't say "Nothing to review". Nothing about this is stored: it follows from the
answers and the orders' states, after a restart and on every PC. An answer that is undone makes it a question again at once.
When it is asked it counts as new (the dot on the tab), also when the player opened "To review" while it waited
(`SuggestionStore.notShown`). A question the player has seen isn't new again because it was hidden for a moment, while another buy was on
its way. That is known until RuneLite closes.

Every bulk answer is check-then-apply (review B5, N5):

- **Sure guesses** ("Yes to N sure recipes" on the list, "Yes to the N sure guesses" on the page of many): `checkSure`, then `acceptSure`. Each engine
  component's guesses are previewed together; a guess that changes another's effect (two products drawing on the same
  inputs) is left for "a look", greedily. So is one about a sale with a choice that isn't in effect at the moment. A guess's own check is reused from the lazy-check cache while its items are
  unchanged.
- **Every other bulk** ("Yes to our guesses", leave, Investments, Kept, Used up, Sold or used elsewhere, and any `bulk` call):
  `checkBulk` plans every answer, groups them by engine component and previews each group. A group is written whole when
  its preview is clean: no new unknown profit, and no sale loses paired units (a new or bigger missing buy, per fill).
  Otherwise its answers are added one at a time in sale order and each one that would make it dirty is left for a look.
  "Yes to our guesses" doesn't include recipe and decant guesses: they have their own, stricter answer.
- Each kept group is applied as one engine command, exactly the batch that was previewed. A group the ledger refuses at
  apply time (it changed in between) is not written at all, never half-written, and stays in the view. The toast reports
  what was written ("Answered 8 sales, 1 in part · profit +90.5M · 67 left") and what was refused; `Applied.previewed` is what
  the check previewed, `inPart` the sales that stay open for the rest of their units.

Undo reverts the decisions (`revertedAt`) and deletes the movements (`del`). One undo covers a whole bulk answer and is
atomic: if a write fails part way, what was undone is put back (`Guesses.restore`) and the toast says so. A single
answer with "always do this" (the answer, then its rule) and the undo in "Your answers" work the same way: the groups
written before a failure are taken back, last first, so a failed click leaves the ledger as it was. After a bulk
answer or an undo the affected items are scanned again. "Your answers" lists the answers of the last 30 days from
`LedgerSnapshot.answers`, a bulk answer as one row with its parts. Undo there also turns off the rule given with the answer.

Dismissals, "not a flip" markers and dismiss rules are filtered out of the view from the snapshot, so they persist
as decisions and survive restarts and sync.

### Sidebar (W5 seams)

- `UnresolvedSource.unresolved` gives the inbox: live suggestions only, kind order, then gp. `notCounted` is the sale value
  of missing-buy kinds. It also carries `newCount` (live suggestions newer than the last time the view was opened, persisted
  through `Options.lastSeen/saveLastSeen`), `olderCount`, `answered`, `sureWhat` ("recipes and decants"), `scanning`
  and `bulkProgress`.
- **"Yes to N sure recipes" shows the batch check** (review m1): `sureGuesses`, `sureProfit` and `sureNeedsLook` come from
  `UnresolvedService.sureBatch`, the same `checkSure` result the click applies, computed in the background and reused
  while every guess keeps its check on unchanged items. While it runs, the button is hidden and the status line says
  "Checking N sure guesses together…" (`sureChecking`); it never shows the count of sure rows.
- **High impact first**: the list shows the 5 biggest of each kind; the page of the kind has them all (`group`, up to
  1,000 rows). `Det.INBOX_*` is for the corpus reports only.
- `detail` gives the choices with the recommended one preselected; input choices are flagged.
- `preview` is engine-exact (`previewAll` on a copy). It has the profit and the day it lands on ("Profit on Fri 18 Dec +55.0M",
  as the Profit tab counts it), the units that stay without a buy, other sales it answers or takes a buy from, and what
  each kind of stock goes from and to. `UnresolvedFiguresTest.everyPreviewIsWhatTheLedgerDoes` applies every answer and
  compares.
- `detail` and `preview` check an unchecked backlog guess first (`UnresolvedService.checked`), so its page shows the
  engine's confidence and profit.
- `rule` returns the rule text, how many past sales it matches and the profit delta if they were changed too (a
  `FUTURE_AND_PAST` preview). For dismiss rules it's the other open suggestions it would hide. The page shows the text under
  "Always do this", and once ticked a second box for the earlier ones. Pinned rows are never touched by rules (engine).
- `group(key)` and `previewGroup` are the page of many alike: all of a kind in the list (`KIND|now`) or one age of the pre-2.0
  backlog (`KIND|0..2`), up to 1,000 rows, those with a guess first. Up to 200 the preview is the batch check of what the
  click writes; a larger group shows the detectors' estimate ("about").
- `older` gives the pre-2.0 backlog grouped by kind × age (under 90 days, 90 days to 1 year, over 1 year), with count, at
  cost, worth now, sure count and examples. Opening it starts the lazy checks; a group shows "checking N" until its guesses
  are checked, and its sure count and "Yes to the N sure guesses" are the batch check's numbers (what the click writes).
- `resolved` gives "Your answers" with undo.
- `actions(delegate)` supports `RESOLVE`: `acceptGuess`, `dismiss`, `acceptAllSure`, `applyChoice(…, always, alsoPast)`,
  `answerGroup`, `undoResolved`. Each returns a toast with undo. All other actions go to the delegate.
- `ledger(delegate)` fills the Profit tile (`showUnresolved`, count, not counted, new) and adds an **inline fix** to History
  rows of kind `MISSING_BUY` that match a suggestion (same item, account, sale time ±2 min): "One you kept? +73.0M" with
  "Yes" and "Something else…", or "Where did it come from?" without a guess.
- **Chat**: `missingBuyHint()` is a `MissingBuyHint` for `LiveLoop.setMissingBuyHint`. The `[Flip]` line of a sale with a
  missing buy becomes "… missing buy, guess: from Kept +73M, fix it in the sidebar" once the detectors have seen the sale.
  The first line after a sale usually has no hint yet, because the detectors run after the ledger.
- **A sale whose buy can still come** (`Options.buyMayCome`, w11-strip-spike.md "`BuysOnTheWay`") isn't in any list or count
  until it can't: `SuggestionStore.suggestions` leaves it out when it is read, so no scan has to run for it to come back.

## Lazy checks of backlog guesses

Checking a sure guess is an engine preview on a copy of the ledger: about 130 ms on the largest corpus file, where the
backlog has 831 recipe/decant guesses the detectors rate sure. Checking them all during the scan made the full pass
over 6× slower. Pre-2.0 guesses are listed and answered in bulk, rarely one by one, so they are checked only when
needed.

- **During the scan**, only live (2.0-era) sure guesses are checked (`GuessVerifier.verify`). Pre-2.0 ones keep the
  detector's output. `publish` applies the cached checks (`withCheck`). A guess without one is shown as **"not checked
  yet"**: confidence likely, `Suggestion.unchecked`, `UnresolvedRow.checking`. It is never sure, so it is in no sure
  count and no sure button, and "Yes to our guesses" never includes it.
- **When a screen needs them:**
  - **Older than 2.0 open** (`older()` calls `requestChecks(scope, false)` on every refresh): a background checker
    checks the backlog in chunks of 8 (`CHECK_CHUNK`), most at stake first, taking the other guesses of the same item
    along (one rescan serves them). Each chunk is a task on `flipping-unresolved` queued behind the passes, so a new
    snapshot is scanned before the next chunk. Each check is its own engine command, so live fills run in between. After
    each chunk the view is republished, and the sidebar's 1 s version poll refreshes the screen. It stops 5 s after the
    screen's last refresh (`WATCH_NS`), so it only runs while the backlog is on screen.
  - **A backlog detail or preview** (`checked(key)`): checked right away on the sidebar worker, then the view is
    republished.
  - **A bulk accept**: `checkSure` checks again before writing, as before (it reuses a cached check while its items
    are unchanged).
- **Counts while checks run.** A group shows "checking N" (cyan) and the screen says "Checking N guesses against your
  ledger; sure ones are added as they pass." Its sure count and "Yes to the N sure guesses" appear once
  every guess of the group has its own check and the group's batch check (`sureBatch`, the same `checkSure` the click
  applies) is done. So the button always shows what the click writes (review m1), and it grows as checks finish.
- **Cache.** One entry per guess, keyed by key + estimate + unpaired units (one sale can get two suggestions under one
  key). It holds the preview's profit and missing-units change and what keeps it from being sure. It depends on every
  item of the guess's engine components (`LedgerEngine.components`), on every account: it is used while their
  per-item signatures (the index rows and open lots that incremental passes compare) are what they were in the snapshot
  the check was made against. That snapshot is never newer than what the preview ran on, so a trade that lands meanwhile
  only causes another check. A catalog change (`rescan`) clears the cache; a full pass drops entries of guesses that are gone and saves the
  rest in the pass cache (see "Lean backlog rows and the pass cache").
- **The inbox stays eager.** Live sure guesses are few: on the corpus, 15 on the largest file's 30-day inbox and 2 on
  the others, and a busy day adds a handful (see "Inbox per typical day"). The inbox's "Accept N sure guesses" is on the
  Unresolved screen's first page, so it should be right as soon as the screen opens. Checking 15 guesses costs about 2 s
  of the pass, in the background.

**Measured** (`RealDataSureTest`, largest file, 179,429 orders, same machine, inline engine). The before column is
`v2/main` at 22e961ad with eager checks; its recipe catalog (osrs-datasets) raises 855 sure guesses on this file, 831 of
them pre-2.0:

| | before (eager) | after (lazy) |
|---|---:|---:|
| Full pass | 147.3 s | **23.4 s** |
| Engine checks in the pass | 855 (300 sure, 555 likely) | 15 live (12 sure, 3 likely) |
| First backlog page (20 guesses, most at stake) | in the pass | 8.0 s |
| Rest of the backlog (811 guesses) | in the pass | 105 s, in chunks of 8 while the screen is open |
| "Yes to the sure guesses", whole backlog: batch check | 62.6 s | 22.8 s (one-guess checks reused) |
| … what it writes | 121 of 279, +6.02M | 120 of 278, +33.2M |
| … apply / undo | 72.7 s / 80.1 s | 17.2 s / 17.5 s, exact, rebuild 0 repairs |
| Inbox "Accept N sure guesses": batch check | 25.2 s | 10.2 s: 2 of 11, +26.5M (same) |

The other files: full pass 4.1 s → 0.74 s, 0.24 s → 0.18 s, 20 ms; their whole backlog checks in 3.8 s (257 guesses)
and 0.1 s (39). Before the catalog change (`v2/main` 5e799ffc, 553 sure guesses) the same comparison was 60.8 s → 25.0 s.
Other builds were running on the machine, so absolute times are noisy (±20% across runs); the ratio held.

The backlog batch writes one guess fewer and +27M more than before: the dropped guess took units that another sale had
paired, so that sale lost its buy and its profit left the total. A guess that unpairs another sale is now never sure
(`problem` → `losesPairs`) and the batch never keeps one, so it is left for a look.

Older numbers in this document (16.2 s full pass, 54 s) were measured on another run of the same machine; the before
column above is the same run as the after column.

### Every bulk button on the real files (review N5)

`RealDataBulkTest` loads each corpus file as its own profile, checks the whole backlog, then clicks every bulk button
the sidebar offers: the inbox's "Accept N sure guesses" and, for each "Older than 2.0" group, every answer it lists
("Yes to the sure guesses", "Yes to our guesses", leave, Investments, Kept, Used up, Sold or used elsewhere…). It undoes each one before
the next. For each click it asserts that nothing was refused, that what was written equals the check's preview and the
ledger's profit change, that there are no new missing units and no new unknown profit, and that undo restores the exact
ledger state.

With decisions batched in the engine (below), every click passes on all 4 files with no group skipped: 101 clicks,
including acc1's 1,062-row and acc3's 95-row "long-held over 1 year" groups (7 answers each). Some numbers (from the
run before batching, except the long-held rows):

| | rows | written | left for a look | written = preview | check + apply | undo |
|---|---:|---:|---:|---|---:|---:|
| acc1 inbox "Accept N sure guesses" | 11 | 2 | 9 | +26.5M | 18.5 s | 2.2 s |
| acc1 missing buy > 1 year, "Yes to our guesses" | 1,404 (128 with a guess) | 14 | 114 | +9.38M | 32.0 s | 1.5 s |
| acc1 made from parts > 1 year, "Yes to the sure guesses" | 7,937 (263 sure) | 113 | 150 | +27.2M | 24.5 s | 23.3 s |
| acc1 made from parts > 1 year, leave | 7,937 | 7,937 | 0 | 0 | 69.0 s (835 s on 7,532 rows before the per-item rescan) | 48.3 s |
| acc1 long-held 90 d–1 y, each answer | 201 | 201 | 0 | 0 / −28.0B (used up, gone) | 47–59 s (55–228 s before) | 41–51 s (55–247 s before) |
| acc1 long-held > 1 year, each answer | 1,062 | 1,062 | 0 | 0 / −2,180B (used up, gone) | 12–24 s (169–381 s before the fast bulk answers below) | 11–24 s (159–347 s) |
| acc3 long-held > 1 year, each answer | 95 | 95 | 0 | 0 / −1.93B (used up, gone) | 0.8–1.1 s | 0.8–1.0 s |
| acc2 made from parts, "Yes to the sure guesses" | 1,648 (230 sure) | 35 | 195 | +6.96M | 0.7 s | 0.7 s |
| acc3 made from parts > 1 year, "Yes to the sure guesses" | 44 (29 sure) | 22 | 7 | −914K | 85 ms | 105 ms |

"Yes to our guesses" now holds back a guess whose group preview would unpair a sale or add unknown profit. Before, the
same button wrote the sure recipe guesses through the unchecked path: +43.6M against +4.45M shown, plus 10
unknown-profit sales.

**Batched decisions (the largest long-held group used to not finish).** acc1's "long-held over 1 year" group (1,062
rows): before, "Yes to our guesses" got through check and apply, but its undo was still running when the run was stopped
after 2 h 10 min. `Ledger.onDecision` recalculated the item for every decision of a batch, and each recalculation looked
up every decision of the profile per lot (pool tags, rules, trade flags): decisions × lots × decisions per batch, and
every later batch on that component replayed them all. Now:

- `Ledger.applyAll` applies a batch with the same result as one line at a time. Runs of new, re-applied or undone
  write-offs, transfers and moves on units no other decision targets share one recalculation from the run's earliest
  key, when each line's books are quiet between its key and the run's. After the recalculation the run is verified
  (every other transaction and pool change re-made as it was, each write-off or transfer made exactly its own
  transaction, no transfer or craft re-made); otherwise the ledger is put back from a snapshot of the books it touched
  and the lines are applied one by one. The engine applies a command's choices with it, and a journal replay applies a
  command's run of choices with it again.
- Decision lookups go through an index kept up to date as decisions are stored (journal order, checked against a
  rebuild by `checkInvariants`); `publish` folds only new choices into the answers.
- `BatchEquivalenceTest`: random histories and batches, batched vs one by one (and after undo), plus engine batches
  re-derived by a full rebuild and a reopen. `BatchDecisionsPerfTest`: 1,000 decisions on one item, preview / apply /
  undo in ~0.15 s each, three clicks in a row.

What is left per click is per engine command, not per decision: a bulk answer is one command per item component, and
each command publishes a snapshot that sorts every hot transaction of the profile (`LedgerEngine.publish`, ~70% of the
samples on the 1,062-row group), and replays the item's journal, which keeps every earlier click's decisions and their
reverts: on the 1,062-row group the 7 answers took 181, 197, 253, 292, 316, 322 and 572 s (check + apply, in click
order). The long-held numbers above were measured while another real-data run shared the machine. Both costs are gone
since: see "Fast bulk answers" below.

### Fast bulk answers (check once, write in slices)

The largest long-held group used to take minutes per click. acc1's "long-held over 1 year" group has 1,062 rows. Each
answer used to take 3 to 6 minutes, and so did its undo. Now each takes 12 to 24 s. The table shows every answer as
the real-data run clicks them, each one undone before the next:

| answer | before: check + apply | before: undo | now: check + apply | now: undo |
|---|---:|---:|---:|---:|
| Yes to our guesses | 2 min 49 s | 2 min 39 s | 14.9 s | 14.9 s |
| Investments | 2 min 58 s | 2 min 49 s | 16.2 s | 15.3 s |
| Kept | 3 min 29 s | 3 min 30 s | 17.2 s | 15.8 s |
| Used up | 4 min 2 s | 5 min 47 s | 19.7 s | 18.5 s |
| Mark as gone: count as a loss | 5 min 55 s | 5 min 37 s | 20.5 s | 21.0 s |
| Mark as gone: just close it | 6 min 21 s | 5 min 28 s | 23.5 s | 23.5 s |
| Keep it as Flip stock | 5 min 31 s | 3 min 15 s | 12.1 s | 11.2 s |

Every click still writes exactly what it previewed. No answer is refused, no units go missing, no profit becomes unknown,
and every undo restores the exact ledger. "Before" is v2/main at af457158, measured on the same machine.

Each answer here is slower than the one before it. The test answers and then undoes all seven on the same 1,062 items,
so every round leaves its decisions and their reverts in those items' history, and the next round replays them. A
first answer on the group is the 15 s case. The last two loss answers stay 1 to 4 s over 20 s in this back-to-back run.
The final real-data run (`unresolvedData`, with "Used up" dated at each item's last 1.x trade) ran while other work
held the machine at ~85 % CPU. It took 17.0 s for the first answer, 37.9 s for the last loss answer and 13.8 s for
"Keep it as Flip stock". Every row was again exact, with 0 repairs. The table above is the quieter run.

With the old-stock UX change (v2/old-stock-ux), acc1's over-1-year group (2.28T) no longer lists the two loss answers
(out of scale) and lists "All sold or used elsewhere: just close". Measured alone (`LEDGER_FILES=1
LEDGER_BULK_ONLY='LONG_HELD|2'`) while other software held the machine at ~68 % CPU: guess 21.8 s, Investments 23.5 s,
Kept 27.0 s, sold or used elsewhere 28.0 s, gone (close) 32.2 s, keep as stock 16.6 s, every one exact. v2/main measured
right after under the same load: guess 22.6 s, Investments 23.9 s, Kept 24.7 s, Used up 28.5 s. The new answer costs what
the others do; the higher numbers are the load.

Where the time went, and what changed:

- **Snapshots after each item (77 % of a click).** A bulk answer recalculated one component (usually one item) at a
  time. After each one, the engine invalidated the whole profile's open-lot cache and its sorted list of recent
  transactions, then published. Now a recalculation marks only its own items' lots as changed. Recent transactions stay
  sorted as they come and go, a recalculated item's books and recent transactions are found through per-item indexes,
  and a long write publishes at most every 0.5 s (or 4 times the last snapshot's cost) and at its end.
- **Checked twice.** The click's check recalculated every group, then the apply recalculated every group again. Now
  `LedgerEngine.prepare` keeps each group's recalculated component, and `commit` writes it as it is when nothing changed
  since. Per-component change counters tell. Anything that did change (a trade on that item, a transfer linking an
  account) is recalculated and checked again: written only when it has the same effect as what the check showed, else
  left for a look ("changed since it was checked"). After 3 rounds it falls back to one locked check-and-write per group.
- **Trades wait for at most one slice.** The ledger thread only reads a slice of groups' journal lines (about 40 ms) and
  writes a slice of prepared groups at a time. The replay and the choices run on the caller's thread. A trade arriving
  during a long answer is journaled and in the snapshot after at most one slice. `BulkWhileTradingTest`: a 20,000-trade
  item whose single recalculation takes ~0.7–0.9 s, answered with 120 other items while trades arrive every few ms. The
  worst trade waited 116–161 ms (budget 250 ms), every trade was journaled, and the end state equals doing it all in
  sequence. Durability is unchanged: a trade counts once its journal line is appended and fsync'd.
- **Bounded by a rebuild.** Each group's component is recalculated once (adopted by the write). A batch of groups reads
  its items' journal lines in one pass over the months, as a rebuild does (`readTogether`, 16 groups at a time), instead
  of one pass per item. An unindexed month is scanned once per batch, not once per item. So a bulk answer reads and
  replays at most what a rebuild of those items would, plus one write per group.
- **Smaller costs that grew with the profile.** Account clustering and item components now look only at the choices that
  tie accounts or items, and gathering a component reads its items' choices through an index. A rebuilt component no
  longer forces the whole stub-lot index to be rebuilt. A replay matches identical stored transactions directly, encoding
  only the rest. Groups of dismissals only ("Still flipping it", "Not a flip, or not sure") change nothing a ledger derives,
  so they are journaled without a recalculation.

Equality: `PreparedGroupsTest` (random histories, 30 seeds) checks that prepared groups equal one command per group and
one line at a time, after the answer and after its undo, and that a rebuild and a reopen give 0 repairs. It also checks
that facts arriving between the check and the write are taken in (a group is written exactly when its effect didn't
change, and the end state equals the facts first, then the written groups).

## Lean backlog rows and the pass cache

A large history has thousands of pre-2.0 suggestions, and before this the first pass ran on every login: 44–48 s of
background work on a recalculated Novitas. Two changes make it cheaper.

**Lean rows** (`Suggestion.lean`). A pre-2.0 suggestion that isn't a broken order is kept as a compact row: key,
numbers, the short guess text, choice ids with their profit changes, and the claims it makes. Texts, rules and records
are not kept (their text getters throw instead of returning null). The list, groups, counts and bulk labels read only
these fields, so nothing on screen changes. A detail,
a preview or an answer needs the rest: `full` rescans the item (one load) and finds the row again. The rebuilt
suggestion is kept for the current snapshot, so a detail, its preview and the answer rescan only once. Rows of the 2.0
era and broken-order rows keep their full form. Choice ids and inputs are shared (`ChoiceSpec`), and strings are
interned per pass.

**The pass cache** (`PassCache`, file `unresolved-cache.bin` in each account's folder). It stores phase 1's result per
account+item, so a start only rescans what changed:

- **What is kept:** the lean rows, the claims they make, the item's pre-2.0 cut-off, and which names, account names
  and (rounded) prices the scan read. Rows keep no "worth now": the backlog reads it live (`UnresolvedService.worthNow`). Items with 2.0-era rows or broken-order rows are never kept; they are scanned every start.
- **Engine previews** are kept separately: broken-order removals (`PassCache.Removal`) and the checks of sure guesses
  (`PassCache.Check`, the same cache as "Lazy checks of backlog guesses", so live checks and backlog checks done before
  the last pass survive a restart). Each one is valid while every item of its engine components has the signature it
  had, on every account. Rescanning such an item costs one load; the previews can cost far more (see below).
- **A kept result is used** only if all of these still match:
  - the format, the detector version (`Det.VERSION`), the recipe catalog, the accounts, the account groups and the
    time zone;
  - no journal line about the item, or about an input of a recipe that makes it, since the cache was written. The
    journals are append-only, so the check reads only the lines after each month's last recorded position. A choice
    line with no item (a standing rule) means everything is scanned again;
  - the item's signature in the snapshot (index rows and open lots of the item and its recipe inputs, on every account);
  - the names and rounded prices the scan read.
- **Anything else is a scan:** a mismatch, an unreadable file, or an exception. Deleting the file is always safe.
- **Several clients:** only the profile's writer writes the file. Followers read it and recompute whatever doesn't
  match.

Tests: `UnresolvedPassCacheTest` (each input above invalidates the result, and the cached view equals a fresh scan)
and `RealDataPassCacheTest` (on each corpus file: cached == fresh, before and after new trades).

**Why the first pass went from 22 s to 54 s.** It was in this package. Review M25 added an engine preview of every
broken-order removal (58fc890e, after b8078958). On Novitas there is one such row, on a Torva part, and its engine
component holds 7 items. That single preview takes 25–27 s on the ledger thread (`Ledger.onDecision` → `rematch` →
`buildComponent`), which is more than half of the pass. Its cost is in the engine (`v2/perf-engine`). Here it is now
paid once and then kept in the pass cache.

**Before / after, recalculated Novitas** (`IntegratedProbe`, the same child JVM with -Xmx384m, runs alternated
new/old/new/old on the same machine; base = `v2/main` 2601b667):

| | v2/main (run 1 · run 2) | this branch (run 1 · run 2) |
|---|---:|---:|
| Heap kept after W4's first pass (9,412 suggestions) | 48.6 · 48.6 MB | **36.8 · 36.8 MB** |
| What the first pass adds | +14.9 MB | **+3.1 MB** |
| Retained after login, W4 and the sidebar | 48.5 MB | **36.9 MB** |
| First pass, no cache yet | 47.8 · 47.8 s | 43.7 · 47.0 s (of which 26.7 · 27.0 s is the one removal preview) |
| First pass on the next start | 47–48 s, every start | **0.57 · 0.51 s**: 2,061 of 2,062 account+items from the cache, 1 load, no preview, same view |
| Cache file read / write | – | ~0.14 s / ~0.15 s |

Keep past on Novitas (`IntegratedMemoryTest`): the first pass adds 2.5 MB, and the next start takes 0.47 s (1,780 of
1,781 from the cache).

After the merge of the engine's batch decisions (`v2/batch-decisions`, 25ec08a0), the first pass without a cache
takes 19.6 s on a recalculated Novitas (one run, in `IntegratedMemoryTest`). The next start still takes 0.48 s.

**On the four corpus files with 30 days of 2.0-era trades** (`RealDataPassCacheTest`, each file its own profile,
inline engine). Items with live rows are scanned on every start; their engine checks come from the cache:

| | account+items | first start | next start | from the cache | after 2 new trades: cached / fresh |
|---|---:|---:|---:|---:|---:|
| acc1 (179k orders) | 2,066 | 24.7 s | **2.0 s** (15.8 s before the checks were kept) | 2,043 | 2.0 s / 23.6 s |
| acc2 (7.9k) | 620 | 0.79 s | 0.27 s | 583 | 0.32 s / 0.69 s |
| acc3 (1.5k) | 317 | 0.18 s | 15 ms | 313 | 15 ms / 0.18 s |
| acc4 (276) | 12 | 19 ms | 6 ms | 11 | 8 ms / 15 ms |

Every next start and every start after new trades shows exactly what a fresh scan shows.

## Renders

`./gradlew renderUnresolved -Pout=<dir> [-Ponly=01-list]` renders every state of the pages at 242 and 225 px, 2x, at the real
heights (`-fold` is the small client). They use a scripted demo profile (`UnresolvedDemo`: made-up trades on the sample
accounts) run through the real engine, detectors and `UnresolvedSidebar`; the rest of the sidebar comes from the W5 sample data.

`./gradlew renderMigration` renders the window behind "Compare with 1.x" with each choice and each old-stock answer, on synthetic
numbers, into `build/renders/migration`.

## Measurements (4 corpus files)

`RealDataUnresolvedTest` loads the four real 1.x files into one profile through W2's loading (`In1x` →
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
| Engine check of sure guesses (review B5, `RealDataSureTest`) | live guesses in the pass, backlog lazily (see "Lazy checks of backlog guesses"): largest account full pass 23.4 s with 15 checks (was 147.3 s with 855); first backlog page 8.0 s, the other 811 in 105 s; others 0.74 s, 0.18 s, 25 ms |
| Accept the sure guesses, largest account's inbox (11) | batch check 10.2 s: 2 accepted, 9 need a look; written +26.5M = preview; rebuild 0 repairs; undo exact |
| "Yes to the sure guesses" over each backlog | largest: 120 of 278, +33.2M = preview, 8,314 fewer missing units, check 22.8 s, apply 17.2 s, undo 17.5 s exact; acc2: 37 of 232, +7.06M; acc3: 22 of 29, −914K. No new unknown profit, 0 repairs |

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

A bulk "make each from the parts you held" (every pre-2.0 recipe guess that isn't sure, through the bulk check) was
measured and not shipped: on acc1's 41-row "90 days to 1 year" recipe group it wrote 37 rows for **−5.84B in 179 s**
(FIFO takes the oldest, most expensive parts), and the 6,929-row group would take hours. Details in w3-migration.md
("Why the recipe matching didn't link them"). It waits for the explicit-lots change above.

## Upgrade window layout

The window (`MigrationWizard`) opens at the sidebar's height and scrolls: one page, no steps (w3-migration.md, "The upgrade"). Its choices and
the old-stock answers are radio rows with their consequence, the same pattern as the decision screen. When "Used up" isn't offered it stays
visible, disabled, with the reason. What you still have uses the sidebar's names (Flip stock / Investments / Kept) and "Unknown item #id"
when the client has no name. "Leave it as it is" and "Apply" are in a bar pinned to the bottom edge.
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
  run). `SuggestionRecord.guess` holds the first. Undo and "Your answers" group them by key.
- **"Always do this…" for recipes, cross-account and reverse.** The rule model has no policy for "always make X from Y",
  "always transfer from Z" or "always reverse", and the validator needs a policy or `dismiss`. So these choices offer only
  the "not a flip" variant (a dismiss rule). Owner: W2/W8, if wanted.
- **Suggestion records (`sug`) are not persisted.** The view is recomputed at start, mostly from the disposable
  pass cache (see "Lean backlog rows and the pass cache"). Only answers persist. `SuggestionRecord` stays the wire shape for sync if needed later.
- **Produced items**: the rule is "never bought on any account and nothing held" → skipped. A user-set PRODUCED policy (W2
  rule) takes over from it once set.
- **Stale stake on acc1 (2.2T at cost)** is the cost of every Flip-pool lot older than 30 days on a 179k-order account
  (1.x left many buys unsold or sold off-tracker). It is grouped by age in the backlog, and "Over 1 year → All sold or used
  elsewhere: just close" (or "Mark all as gone: just close") clears it with no profit change. Its loss answers aren't
  offered there: 2.28T is more than the account's all-time profit.
- **Stuck or partial trades** (not complete) are skipped by the detectors until they finish.
- W2 engine changes made here: `LedgerSnapshot.activity` and `answers`, `previewAll/applyAll` (several records in one
  engine command), and a fix for voids of deleted movements (they were indexed with no items, so `itemHistory` kept the tx active).
