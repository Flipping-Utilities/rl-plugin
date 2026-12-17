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

**Not fixed: a recalculation of Novitas stays at 36.9 MB (48 MB before W4's lean rows), over the 30 MB budget.**

- About 29 MB of that is the engine itself (`MigrationMemoryTest`). A recalculation leaves ~23k open lots: sales whose
  buys 1.x never saw, so their buys stay open. Each lot costs ~500 B across `Src`, `Seg`, `OKey`, book maps, refs and
  the snapshot's `OpenUnits`.
- About 3 MB is the W4 backlog: 9,412 lean rows (~330 B each). It was ~15 MB with full suggestions (texts, choices, rules) and no records.
- Keep past, which the setup window recommends for Novitas (its gap is 84%), is at 25.8 MB.
- Next steps, if a recalculated large history must fit:
  - a compact stub form for seeded lots (primitive arrays per book instead of objects). That is what's left.
- `IntegratedMemoryTest` holds keep past to 30 MB, a recalculation to a 40 MB ceiling, and W4's first pass to 4 MB on it.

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
gzip and index format, months before the previous one are sealed, and the old folder is moved aside, then deleted.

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
  unreadable lines (`settled` in `index.json`).
- `loadSettling` skips sealed months that can't hold a transaction closed in the range.
- In the months it does read, trades, fills and movements aren't decoded.

Keep past is still the slower case (5.6 s for a March 2024 range). Its legacy results are filed after their last fact,
often months after the time they count at, so many months hold a March closedAt.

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
- **Item pages of very active items** take ~300–400 ms. Item 566 has 11.6k lines across 40 gzip months, read block by
  block.
- **Custom ranges on keep past** take seconds when they start in a partial month far back (§2).
- **The upgrade takes longer by the throwaway derivation**: the first open then rebuilds again from the journal. Saving
  the throwaway engine's derived state under the new positions would remove the second derivation.
- **`ConcurrencyTest.twoClientProcessesAppendWhileTheLeaseHolderSealsAndFollows` failed once** under load. A follower's
  append read the size of a plain file the holder's seal had just deleted (`mergedPrefix`). That code path is unchanged
  here, and five reruns passed.
