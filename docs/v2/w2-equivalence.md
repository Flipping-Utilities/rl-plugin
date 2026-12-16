# W2 equivalence: the engine vs fifo_v2 without margin pairing

Status 2026-12-15, engine `com.flippingutilities.v2.ledger.Ledger` (first W2 task, PLAN.md "W2 Engine").

Margin checks were removed from 2.0 (owner, 2026-12-15): matching is reservations → causal FIFO. So the reference is
**fifo_v2 without its margin-pairing pass**: chronological causal FIFO per account + item, in fifo_v2's replay order
(updatedAt, buys first, createdAt, id), same per-trade tax shares. It lives in the test kit
(`EquivalenceKit.fifoNoMargin`). Each trade becomes one trade line + one `live` fill at its updatedAt, as in
`fifo-v2.json`. Compared: every flip (account, item, qty, cost, proceeds, tax, profit, openedAt, closedAt) and the
unmatched units/revenue per account + item, exactly.

## Results

### Golden fixtures (CI: `LedgerFixturesTest`)

| suite | result |
|---|---|
| `fifo-v2.json` (22 cases) and `ledger.json` (14 cases) through the engine, final state + every checkpoint, invariants after every line | **36/36 pass** |
| `fifo-v2.json` fed in reverse arrival order, then one rematch of everything | **22/22 pass** |

### Random histories (CI: `EquivalenceTest`, 200 seeds × 400 orders, 2 accounts, 5 items)

Histories include 1-unit check pairs (some unpaired), equal timestamps, partial ACTIVE/CANCELLED trades, unit prices
at the tax cap and fractional averages.

| check | result |
|---|---|
| in order vs fifo_v2 without margin pairing | **200/200 equal**, fast path only (0 recalculations) |
| in order vs shipped fifo_v2 (margin pairs first) | 200/200 differ, as intended: sum of \|profit diff\| 976,856 gp over the 200 histories |
| 10% of fills up to 6 h late, 24 h auto window | 4,691 automatic recalculations, **200/200 equal** |
| same late data, window 0 (locked) | 4,691 late facts, 1,102 missing buys funded by late inflows, **0 known transactions voided**; 200/200 differ before review (sum \|profit diff\| 5.27B gp); 1,822 rematch suggestions accepted → **200/200 equal** |
| journal replayed in arrival order (sequential ids) | 50/50 identical, ids included |
| reverse arrival order + one rematch | 50/50 equal |

### Real files (opt-in: `LEDGER_DATA_DIR=… ./gradlew ledgerData`, `RealDataEquivalenceTest`)

Read-only copies in `scratch/v2-poc/data`; aggregates only. JDK 11, 6 GB test heap (the full ledger is held at once
here; the budgets below are about the production layout).

| account | orders | engine == fifo_v2 w/o margin | invariants | full replay | flips differing from shipped fifo_v2 | profit diff vs shipped |
|---|---:|---|---|---:|---:|---:|
| acc1 (Novitas) | 179,429 | **exact** (66,565 transactions, 2,727,168 missing-buy units) | ok | 3.6 s (19.9 µs/fill) | 28,849 of 66,569 | +415,908 gp |
| acc2 | 7,920 | **exact** | ok | 42 ms | 1 of 491 | +1,155 gp |
| acc3 | 1,493 | **exact** | ok | 9 ms | 1 of 711 | +12 gp |
| acc4 (produced items only) | 276 | **exact** (no buys) | ok | <1 ms | 0 | 0 |

On Novitas the margin pairs shift FIFO for 43% of the flips (which buy funds which sale), but the totals move by only
416k gp out of 24.2B, because a check pair's units come back into the same FIFO queue.

Late data on the real files (1% of fills delayed up to 6 h):

| account | locked (window 0): late facts / gap fills / profit drift | suggestions → time → equal | 24 h window: auto recalculations → equal |
|---|---|---|---|
| acc1 | 1,089 / 124 / 8.9M gp | 170 → 1.6 s → **yes** | 1,089 → **yes** (3.1 s for the whole feed) |
| acc2 | 9 / 1 / 8.7k gp | 7 → 1 ms → **yes** | 9 → **yes** |
| acc3 | 4 / 1 / 0 | 3 → 1 ms → **yes** | 4 → **yes** |

### Legacy time ranges (informational)

A converted v1 buy is available from `tradeStartedAt` (records.md §7, fixture `legacy fills`), which funds sales
fifo_v2 left unmatched. With legacy fills `[createdAt, updatedAt]`:

| account | profit vs live-at-updatedAt | missing-buy units |
|---|---:|---:|
| acc1 | −17.9M gp | 2,644,209 (vs 2,727,168) |
| acc2 | +13.9M gp | 6,430,429 (vs 6,465,640) |
| acc3 | +57.0M gp | 5,500,383 (vs 6,137,381) |

Novitas goes down: buys that fifo_v2 saw as "after the sale" (updated later) now fund earlier sales, and because of
FIFO they displace cheaper later lots.

## What changed vs the PoC

- No margin pairing and no 60 s settle window: the PoC needed it to equal shipped fifo_v2 (13/200 differed without
  it). Against the 2.0 reference the engine is exact with plain causal FIFO.
- Gaps are no longer transactions (records.md §18.1): missing buys are derived from uncovered outflow units.
- One recalculation path (time-ordered replay from an order key, reservations first, minimal diff) replaces the PoC's
  separate gap-filling, settle-void and rematch code. Late data inside the 24 h window uses it automatically.

## Reproduce

```sh
export JAVA_HOME="/c/Program Files/Eclipse Adoptium/jdk-11.0.32.101-hotspot"
./gradlew test --tests '*LedgerFixturesTest*' --tests '*EquivalenceTest*'
LEDGER_DATA_DIR=<dir with v1 account json> LEDGER_OUT=build/w2-real.txt ./gradlew ledgerData
```
