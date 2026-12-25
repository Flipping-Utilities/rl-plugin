# v2.0 performance follow-up

This follows up on the W3 integration (w3-migration.md §8). It covers memory, the upgrade month, the ledger-thread cost of
a new trade, and stale sidebar numbers after a restart.

## How it was measured

`IntegratedProbe` (test sources) runs Novitas, the largest corpus history (47 MB of 1.x JSON, ~179k orders), through
`V2Runtime` in a child JVM with `-Xmx384m`. Each run does:

1. Start, the setup window's choice applied, the upgrade.
2. Login and login slots.
3. W4's first pass (as `UnresolvedWiring` binds it).
4. The sidebar's Profit tab ("All") and the top item's page (item 566).

"Retained" is the heap after four GCs with all of that still reachable. Then:

- 40 trades × placed / partial fill / completed, timed around `AccountRuntime.observe` on the ledger thread.
- Item page (all, last 30 days) and two custom ranges.

Machine: Windows desktop, JDK 11, OS file cache warm. Other builds were running on the machine, so timings vary about
±30% between runs.

`./gradlew test --tests '*IntegratedMemoryTest'` runs it for both modes (needs `scratch/v2-poc/data`). By hand:
`java -Xmx384m -cp <test runtime classpath> com.flippingutilities.v2.runtime.IntegratedProbe <corpus dir> Novitas RECALC timings`.
Since WP1 (1.x retired) Novitas upgrades in keep past without asking; RECALC is that upgrade followed by a rebuild,
as the review's Apply does.

Flags: `timings`, `layout` (lines per month and kind), `histo` (class histogram), `sizes` (index and resolver sizes),
`noW4`.

The baseline is `origin/v2/main` at `a128912e`, measured with the same probe.

## Results (Novitas)

| | before | after: keep past | after: recalculate |
|---|---:|---:|---:|
| **Retained after upgrade, login, W4, sidebar** | 85.7 MB recalc · 83.8 MB keep past | **25.8 MB** | **48.2 MB** |
| …of which before W4's first pass | 85.3 MB | 15.0 MB | 32.9 MB |
| `MigrationMemoryTest` (migrator + engine only) | 43.9 MB / 30.0 MB | 15.6 MB | 29.4 MB |
| Upgrade month (plain, unsealed) | 27 MB | 1.5 MB (1,331 legacy results with no leg to file them by) | 199 B |
| Ledger thread per trade: placed / partial / completed (median) | 6.9 / 7.3 / 57.7 ms | 3.9 / 3.8 / 12.8 ms | 4.9 / 4.8 / 25.9 ms |
| …snapshot publish | 36.5 ms | 1.5 ms | 2.5–4.1 ms |
| …`months()` / `loadItem` (24 lines) | 6.5 / 35.7 ms | 0.0 / 3.0 ms | 0.0 / 2.6–4.0 ms |
| Item page, item 566 (all / last 30 days) | 436 / 412 ms | 320 / 320 ms | 289–411 / 294–400 ms |
| Custom range 1 year ago to 6 months ago | 4.4 s | 0.2 s | 0.04 s |
| Custom range 2024-03-17 to 2024-04-09 | 45.1 s | 5.6 s | 0.9–1.5 s |
| Upgrade (wizard choice to logged in) | 134.8 s | 94–99 s | 122–147 s |

The "before" timings are from a recalculation. The keep-past baseline only has its memory number.

## 1. Memory

What was retained, by size (histograms with `histo`, sizes with `sizes`):

| what | before | fix |
|---|---:|---|
| v1 baselines (`V2Runtime.baselines`) | ~34 MB | Dropped once a file is converted. The preview needed them; nothing reads them after. |
| W4 backlog suggestions | ~34 MB | `UnresolvedService.slim`: pre-2.0 suggestions keep their choices without the records an answer writes. That was 120k `DecisionRecord`s, five choices per long-held lot. Answering, previewing or a bulk accept rescans that item (`full`) to get them back. Long-held lots go through the stale detector on that item, with phase 1's claims as of the last pass. Now ~16 MB on a recalculation, ~11 MB on keep past. Since then: lean rows (`Suggestion.lean`, docs/v2/w4-unresolved.md), **+3.1 MB** for the 9,412 rows on a recalculation. |
| Account store `ItemResolver` | ~7.5 MB | Bounded to 64k entries. Every line carries its items (`@i`); the resolver only places old lines without them. Past the bound those lines go to item 0, which every item read includes. |
| Sealed month indexes | 4.9 MB | Offsets compacted to exact-size `int[]` once a month is complete: 1.7 MB. |
| Account id strings on ~23k engine sources | ~1.5 MB on a real hash | One instance per account (`Ledger.accountId`). |

**A recalculation of Novitas was 36.9 MB with W4's lean rows alone (48 MB before), over the 30 MB budget. With the
compact seeded lots of follow-up 2 as well it is 23.6 MB, within it (see "Combined with W4's lean backlog rows" below).**

- About 29 MB of that is the engine itself (`MigrationMemoryTest`). A recalculation leaves ~23k open lots: sales whose
  buys 1.x never saw, so their buys stay open. Each lot costs ~500 B across `Src`, `Seg`, `OKey`, book maps, refs and
  the snapshot's `OpenUnits`.
- About 3 MB is the W4 backlog: 9,412 lean rows (~330 B each). It was ~15 MB with full suggestions (texts, choices, rules) and no records.
- Keep past, which the setup window recommends for Novitas (its gap is 84%), is at 25.8 MB.
- The compact stub form for seeded lots (primitive arrays per book instead of objects) came in follow-up 2.
- `IntegratedMemoryTest` holds keep past to 22 MB, a recalculation to 26 MB (both under the 30 MB budget), and W4's
  first pass to 4 MB.

W4's first pass itself (44–48 s on a recalculated Novitas, every login) now runs once: later starts take phase 1 from
the pass cache (0.5 s). The 22 s → 54 s growth was one broken-order removal preview of 25–27 s in the engine.
See "Lean backlog rows and the pass cache" in w4-unresolved.md.

The median account (TakinaInoue size and below) is far under 5 MB (`MigrationMemoryTest`: 0.5 MB).

## 2. The upgrade month

`Repartition` runs from `Migrator` after the conversion is saved (storage.md, W3):

1. The first derivation runs on a throwaway engine.
2. The folder is rewritten once through `JournalBuilder`.
3. Transaction lines move to the latest arrival of the facts they reference, never before their own `closedAt` and
   never later than where they were.

Everything else keeps its bytes, month and order. Seal and index invariants are W1's own: the builder writes the same
closed month and index format, months before the previous one are sealed, and the old folder is moved aside, then deleted.

Novitas, recalculated: 429,361 lines, 68,324 transactions moved, 41 months (40 sealed). Plain bytes go from 27,770,395
to 199. The rewrite takes ~10 s, after a ~37 s first derivation.

Guarantees, all checked by `MigrationCorpusTest.everyFileEveryMode` on the 4 corpus files × 3 modes and by the 24 fuzz
files:

- The v1 file stays byte-identical with the same mtime.
- Keep past still equals the v1 header exactly.
- A plain ledger replaying the journal gets the engine's numbers.
- **The first open after the conversion has no derived state and makes zero repairs.** The engine adopts every stored
  transaction where it was filed. That assertion is new.
- The reopen from saved derived state also makes zero repairs.
- `RepartitionTest` covers moves, late facts, the mirror point and the sealed months' settle stats.

Period totals for a partial month older than the hot window still read arrival months from that month up to now. The
read now skips most of them:

- Each month index records the earliest `closedAt`, the months the `closedAt` values fall in, its voids and its
  unreadable lines (in `index.json.gz`).
- `loadSettling` skips sealed months that can't hold a transaction closed in the range.
- In the months it does read, trades, fills and movements aren't decoded.

The Profit tab asks for a range and every bar of its chart in **one** `totals(spans, accounts)` call, which reads each old
month at most once. Before, each bar read the old months again: 24 days in March 2024 took 7.5 s in keep past (its legacy
results are filed after their last fact, often months after the time they count at, so many months hold a March closedAt)
and 1.4 s recalculated. It is now 0.28 s and 0.13 s. Nothing is kept between calls, so there is no cache to go stale when
sync, a restore or a rebuild changes an old month (`PeriodReportsTest`).

A month's header line used to count as unreadable. Every built month then looked like it might settle anything; that
is fixed.

## 3. Ledger thread per trade

The durability rule is unchanged: a trade counts as saved once its journal line is appended and fsync'd.

- **Snapshot publish** (36.5 ms → 1.5–4 ms): it rebuilt every open lot after every command. It now redoes only the
  items the in-order hot path touched (`openByPosition`), and holdings come from per-item sums. Anything else (open,
  rebuild, recalculation, reseed, sync batch) drops the cache. With `flipping.v2.checkSnapshots` (on for `./gradlew
  test`), every incremental snapshot is compared to a full rebuild.
- **Month list** (6.5 ms → 0): `months()`, `isSealed` and `loadItem`'s flags come from a cache the lease holder keeps
  (storage.md).
- **`FillCoalescer.journaled`** reads the item from the trade's own month on (`loadItem(item, from, …)`), not all 41.
- **`slots.json`** (~6 ms fsync) is written without fsync. It only carries fills still buffered. A process crash keeps
  it; after a power loss the journal and the login reconcile recover the units as an offline fill.

What remains on a completed trade is two fsync'd appends (the trade and fill lines, then the engine's transaction), the
`slots.json` rename (~3–4 ms on Windows) and the engine's matching. A recalculated Novitas costs more than keep past
(25.9 vs 12.8 ms) because its books are larger. At real offer rates (at most 8 events per tick) this is well within
budget.

## 4. Sidebar after a restart

`SidebarController` now records the account scope and a generation with every load:

- A result whose scope changed while it was read, or that a ledger snapshot made stale (`invalidate()` is wired to the
  runtime's listener), is dropped and read again.
- Reads run on their own two-thread pool (`flipping-sidebar-read-N`), so a slow item page or custom range no longer
  holds up the Profit tab.

Tests are in `SidebarControllerTest`:

- `aSlowResultForThePreviousAccountIsDroppedAndReadAgain`
- `anInvalidateDropsResultsReadBeforeIt`
- `aResultForTheSameScopeIsShown`
- `readsRunOnTheirOwnExecutor`

## Not fixed / open

- **A recalculated Novitas stays over the memory budget** (48 MB; see §1).
- **The upgrade takes longer by the throwaway derivation**: the first open then rebuilds again from the journal. Saving
  the throwaway engine's derived state under the new positions would remove the second derivation.
- **`ConcurrencyTest.twoClientProcessesAppendWhileTheLeaseHolderSealsAndFollows` failed once** under load. A follower's
  append read the size of a plain file the holder's seal had just deleted (`mergedPrefix`). That code path is unchanged
  here, and five reruns passed.

# Follow-up 2: regressions since #141, engine memory, one derivation per upgrade

Measured on `origin/v2/main` at `2601b667` ("before") against this branch ("after"), with the same `IntegratedProbe` on
Novitas. Other builds were running on the machine, so runs were alternated (before, after, before, after…) and the
table gives what the alternated runs showed.

## Results (Novitas, recalculated)

| | before | after |
|---|---:|---:|
| **Retained after upgrade, login, W4, sidebar** | 48.5 MB | **35.4 MB** |
| …of which before W4's first pass | 33.7 MB | 21.0 MB |
| `MigrationMemoryTest` (migrator + engine only), recalculate / keep past | 29.4 / 15.6 MB | **18.2** / 14.9 MB |
| Engine part (open lots, snapshot, its caches) | ~16.6 MB | ~4.8 MB |
| Upgrade (wizard choice to logged in), 3 runs each | 170 / 159 / 156 s | **86 / 84 / 83 s** |
| W4 first pass, 3 runs each | 38.7 / 35.6 / 35.2 s | **18.0 / 19.3 / 18.7 s** |
| Ledger thread per trade: placed / partial / completed (median) | 15.6 / 4.8 / 50.3 ms | 14.1 / 4.7 / **14.8 ms** |
| …same, without W4 running (another pair of runs) | 16.9 / 3.7 / 38.5 ms | 10.9 / 3.3 / 10.3 ms |
| Engine snapshot publish (median) | 6.9 ms | **1.6 ms** |

Keep past: retained 25.8 → 27.1 MB (budget 30 MB), upgrade 112 → 72 s, per trade placed / completed 8.6 / 31.3 →
5.0 / 9.6 ms, publish 7.8 → 1.6 ms.

The engine part is a field-by-field walk of the engine after an open from saved state (`hot` and the snapshot), not a
heap dump: before, 13.3 MB of sources, 2.2 MB of snapshot lots and 0.5 MB of position cache; after, 3.9 MB of books,
0.5 MB and 0.3 MB.

## Against `v2/main` after #151 and #152

`v2/main` then took #151 (batched decisions: `Ledger.applyAll` and an incrementally kept decision index) and #152. This
branch was merged with it and measured again against `25ec08a0`, alternated (after, before, after…) on a quiet machine:

| | `25ec08a0` | this branch |
|---|---:|---:|
| **Retained after upgrade, login, W4, sidebar** | 48.5 / 48.7 / 48.7 MB | **35.4 / 35.4 / 35.4 MB** |
| Upgrade (wizard choice to logged in) | 83 / 86 / 85 s | **71 / 72 / 71 s** |
| W4 first pass | 21.0 / 21.2 / 21.9 s | 21.2 / 21.0 / 21.6 s |
| Ledger thread per trade, completed (median) | 30.8 / 31.0 / 30.5 ms | **15.9 / 15.3 / 13.5 ms** |
| …placed / partial fill (median) | 6.7–8.1 / 3.1–4.4 ms | 6.4–7.0 / 4.1–4.4 ms |
| Engine snapshot publish (median) | 6.6 / 6.0 / 3.9 ms | **2.6 / 2.0 / 1.7 ms** |

An earlier set of the same runs made while another stream's tests loaded the machine (~85% CPU) agreed on memory, per
trade and publish (completed 33–43 → 16–22 ms) but was too noisy for the upgrade and W4. Keep past in that loaded pair:
completed 26.1 → 14.4 ms, publish 8.3 → 0.8 ms, upgrade 114 → 94 s, retained 25.8 → 28.1 MB.

W4 is now even: #151's decision index fixes the same per-lot scan of every decision as this branch's pool tag and rule
caches, so the merge keeps #151's. The broken-order removal preview of review M25 (a 7-item Torva component on
Novitas) measured on its own: 24–26 s on `2601b667`, 4.7–6.5 s on `25ec08a0`, the same on this branch.

## Combined with W4's lean backlog rows (#154)

`v2/main` then took #154 (lean backlog rows and W4's pass cache). This branch merged with it, against `b7fc4a37`,
alternated on a quiet machine (recalculate 3 pairs, keep past 2 pairs):

| | `b7fc4a37` | this branch |
|---|---:|---:|
| **Recalculate: retained after upgrade, login, W4, sidebar** | 36.9 / 37.0 / 37.0 MB | **23.6 / 23.6 / 23.7 MB** |
| …of which before W4's first pass | 34.0–34.1 MB | 21.1 MB |
| **Keep past: retained** | 20.8 / 21.7 MB | **19.1 / 19.1 MB** |
| …of which before W4's first pass | 18.1 / 19.1 MB | 16.9 / 16.9 MB |
| Upgrade, recalculate | 86 / 104 / 100 s | 88 / 86 / 90 s |
| Upgrade, keep past | 100 / 96 s | 87 / 86 s |
| W4 first pass, recalculate | 24.8 / 25.5 / 30.5 s | 24.6 / 24.4 / 27.3 s |
| Ledger thread per trade, completed (median), recalculate | 39.3 / 40.7 / 37.2 ms | **17.3 / 11.8 / 23.2 ms** |
| …keep past | 32.3 / 32.1 ms | 9.2 / 13.6 ms |
| Engine snapshot publish (median), recalculate | 7.3 / 8.8 / 8.7 ms | 2.8 / 2.0 / 4.2 ms |
| …keep past | 7.3 / 7.7 ms | 0.6 / 1.1 ms |

A recalculated Novitas now fits the 30 MB budget. W4's first pass adds 2.5 MB on it (2.0 MB on keep past).
`IntegratedMemoryTest` holds a recalculation to 26 MB and keep past to 22 MB.

Since then two caches are held softly: the open lots that were read last (`StubLots`) and the last item page (`ItemPages`). Right after
they are read they are 13 MB on a recalculated Novitas (36.6 MB in all). The JVM drops them when nothing has read them for a while (a
second for every free MB), or when memory runs short. The test counts what stays without them (`-XX:SoftRefLRUPolicyMSPerMB=0`): 23.4 MB
on a recalculation, 19.2 MB on keep past.

## What caused the regressions

The first-parent merges since `b8078958` were probed one by one, twice, in opposite orders.

- **Ledger thread per trade and snapshot publish: #147 (multi-client).** Between #146 and #147, completed went from
  ~17–19 ms to ~46 ms and publish from ~2.5 to ~6.7 ms. Two things:
  - Every engine snapshot rewrote `journal.seq` (temp file and rename, ~4–6 ms on Windows) so followers notice new
    lines. It ran on the ledger thread, inside every command, and a completed trade makes several.
  - The client that plays the account went through its inbox even when it is also the writer: an fsync'd inbox append,
    reading the batch back, journaling it (fsync'd), then the ack file. Each read of the player's history also read
    the ack file and listed the inbox.
- **W4 first pass: #143 (engine-checked guesses), made worse by #145.** The first pass went 22–24 s (#141, #142) → 34 s
  (#143) → 41 s (#145) → ~45 s today. A profile of today's pass: almost all of it is on the ledger thread, in engine
  previews the detectors ask for (`previewAll` → a component ledger → recalculation). Each recalculated lot looked up
  its pool by scanning every decision (Novitas has 2,178), twice (pool tags, then standing rules). #145 added more
  recalculation work per recipe (explicit lots). The cost is in the engine, not in the unresolved package.
- **Upgrade.** No single merge stands out (155–220 s from run to run on a loaded machine). The upgrade derived
  everything twice: once on a throwaway engine before the repartition, then again on the runtime's engine (~37 s each
  on an idle machine, 60+ s on a loaded one).

## What changed

**Compact seeded lots** (`Stubs`, `Ledger.hydrate`):

- A book seeded from `lots.json.gz` with no sources of its own keeps its lots as flat arrays: per source a ref, account,
  quantity, total, times, and its open runs. Fill refs of UUID trade ids are stored as two longs and a seq (a ref
  string was ~90 B).
- The first time anything touches the book (a fact, a recipe, a lookup by ref), it is turned into exactly the `Src` and
  `Seg` objects seeding made before. Lookups by ref go through a sorted hash index (8 B per lot); a miss, like every
  new fill's check, never hydrates.
- The snapshot holds each untouched single-account book's lots as a lazy list (`Ledger.StubLots`): entries are made on
  read. `LedgerPosition.openLots` is no longer copied by its builder.
- `lots.json.gz` is written sorted (account, item, order time, ref, unit), so it is the same whether books were hydrated or
  not.
- `CompactStubsTest` seeds the same derived state both ways (25 random histories, half with UUID ids), applies every
  in-order line to both and compares journaled records, open lots, snapshot lists, exported lots and invariants.

**Ledger thread per trade:**

- `journal.seq` is bumped at most once per fast tick (500 ms), and before letting the writer role go or closing.
  Followers already read every 10 s at the latest.
- When the client playing an account is also its writer and the inbox holds nothing older, the player's facts are
  journaled directly (`InboxFactLog.Direct`). Durability is unchanged: a trade counts once its journal line is appended
  and fsync'd. Anything else (another client writes, an older batch waits, a journal write fails) still goes through
  the inbox. Reads of the player's history skip the inbox when the writer has journaled all of it (one stat).

**W4 first pass:** the ledger kept the pool tags of trades and the standing rules per policy, rebuilt only when a
decision (or the dropped set) changed, so a recalculated lot no longer scanned every decision. #151's decision index
does the same (and more); the merge with `v2/main` keeps that one.

**Snapshot publish:** the hot window's transactions are kept in snapshot order (closed time, id). A trade's
transactions are placed and removed one by one; only bulk changes (an account dropped, a component refreshed, a reopen)
sort again. Before, every publish copied and sorted every hot transaction. With `flipping.v2.checkSnapshots` (on in
tests) each publish compares the kept order with a fresh sort.

**One derivation per upgrade:**

- The throwaway engine's saved derived state is kept by `Migrator`. Once `Repartition` has rewritten the folder, it is
  saved again under the new journal's end position. Repartition keeps every line; it only moves transaction lines
  between months. So the lots, watermarks and per-month totals (by `closedAt`) stay valid.
- The runtime takes the upgraded account in with `LedgerEngine.load`: it seeds from that state like an open does. It
  rebuilds only without usable state, or when the account shares books (a group, a transfer).
- `MigrationCorpusTest` now checks:
  - a rebuild from the journal alone, with the derived state hidden, still makes zero repairs;
  - the first open adopts the kept state: no rebuild, no component build, zero repairs;
  - its positions and totals equal the journal-alone rebuild.

  `V2RuntimeTest` checks that the runtime's engine doesn't derive the account again.

`IntegratedMemoryTest` now holds a recalculation to 38 MB (was 55).

## Still open

- ~~A recalculated Novitas is still over 30 MB~~: with #154's lean backlog rows it is 23.6 MB (above).
- **Placed trades still cost ~10–15 ms** on the ledger thread on a recalculated Novitas (5 ms on keep past). A new
  order reads its id's whole history (`FillCoalescer.identify`, every month of the item) and rewrites `slots.json`
  (~5–6 ms). Neither changed here.
- Against `2601b667`, keep past retained ~1–2 MB more after login (16.8 vs 14.9 MB before W4, 27.1 vs 25.8 MB after).
  Against `b7fc4a37` it retains less (16.9 vs 18.1–19.1 MB before W4, 19.1 vs 20.8–21.7 MB after), so this is not
  pinned down further.
- **W4's engine previews** are still ~21–25 s of ledger-thread work on the first pass for Novitas (#154 caches the
  pass, so later starts skip it). Whether the first
  pass needs all of them is for the unresolved stream. In the Torva removal preview (~5 s), the 716 imported recipe
  edits take 3–5 s: `applyAll` applies recipe decisions alone, so each rematches its items. Batching them would need
  the batch equivalence #151 proves for event decisions, extended to recipes.
- `ThreadBudgetTest` failed twice under heavy machine load on this branch: a client-thread call measured 28–33 ms
  (`observe` once, `upgraded + statusOf` once). It passed in the next two runs and on `2601b667` once. The calls that
  spiked don't touch anything changed here; it looks like load or GC pauses.
