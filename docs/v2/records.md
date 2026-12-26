# v2 ledger records (frozen schema 1)

Status: **M1, frozen** (2026-12-15). This is the only definition of the 2.0 ledger records. Plugin storage (W1), the
engine (W2), the site validator (W7), Unresolved (W4) and the UI (W5) read this file. When something here disagrees with
a PoC report, this file wins. Changing anything after M1 follows [Schema version and upgrades](#13-schema-version-and-upgrades).

Java: package `com.flippingutilities.v2.model` (immutable values, `RecordCodec`, `RecordValidator`, `Tax`, `Shares`, `Refs`).
Fixtures: `src/test/resources/v2/fixtures/*.json` ([§17](#17-golden-fixtures)).

Contents: 1 Principles · 2 Encoding · 3 Ids and refs · 4 Facts (trade, fill, movement) · 5 Transactions · 6 Transaction kinds ·
7 Time and ordering · 8 Fill coalescing · 9 Tax · 10 Choices (decision, policy, rule) · 11 Accounts, groups, pools ·
12 Unresolved suggestions · 13 Schema version and upgrades · 14 Validation · 15 Threading rule · 16 Memory budgets ·
17 Golden fixtures · 18 Decisions taken in M1 · 19 Open for W1 / W2 / W7 · 20 Changes after M1

---

## 1. Principles

- **Facts and choices are journaled; results are derived but locked.** Facts: trades, fills, movements. Choices:
  decisions, policies, groups. Results: transactions, which are persisted and never recomputed when a report's period
  changes. A transaction changes only through a void plus a new transaction.
- **Money is exact `long` gp.** No floats, no averages stored. **`null` means unknown, never zero.**
- **Legs are unit ranges, not amounts.** A leg is `[ref, from, to)` of a source. Its value is
  `floor(T·to/Q) − floor(T·from/Q)` of the source total T over its Q units (`Shares.share`), so every partition of a
  source adds up to exactly T, through every split, void and re-match.
- **The journal is in arrival order.** The time order is the canonical answer, and a rematch produces it.
- **Results depend on the last version of each record**, never on the order lines came in or on the versions in between: the PC where
  something was edited has them all, every other PC only the last. How a history is replayed: [§7](#7-time-and-ordering).
- **Missing buys are derived, never stored.** Units of an outflow that no active transaction covers are a "missing
  buy" (unknown cost). There is no "gap" transaction.
- **No margin checks.** No `margin` kind, no pairing window, no `marginCheck` field (owner, 2026-12-15).

## 2. Encoding

One record is one compact JSON object on one line (UTF-8, `\n`-terminated in journals). **The first key is `k`**, the
record kind, so a reader can dispatch on the line prefix.

| `k` | record | identity | mutability |
|---|---|---|---|
| `h` | header (first line of every journal file) | file | written once |
| `t` | trade (one GE order) | `i` | upsert: last line for an id wins |
| `f` | fill (coalesced fills of a trade) | `t` + `s` | immutable |
| `m` | movement (non-GE inventory change) | `i` | upsert; `del` tombstone |
| `x` | transaction | `i` | create-only |
| `xv` | void of a transaction | `i` (the transaction) | immutable, sticky |
| `d` | decision | `i` | upsert; `rv` = reverted |
| `acct` | account | `i` (account hash) | upsert |
| `grp` | account group | `i` | upsert; `del` tombstone |
| `pol` | policy | `i` | upsert; `del` tombstone |
| `sug` | Unresolved suggestion | `key` | derived cache, rebuildable |

Key conventions (all records):

- Keys are short and frozen. Common ones: `i` id, `ac` account hash, `it` item id, `q` quantity, `a` time (epoch ms),
  `sp` spent, `n` note, `del` deleted, `mt` modifiedAt (epoch ms, for last-writer-wins), `src` origin.
- **Omitted = default**: a nullable value is omitted when null, a flag (`x`, `del`, `pin`, `cas`, `dis`) is written only
  when true, `tx`/`oc`/`rt`/`mk` (node) only when non-zero. `b` (buy) is always written. Money that may be unknown
  (`c`, `pr`, `pf`, `val`) is **written when 0** and omitted only when unknown.
- Numbers are JSON integers. gp can exceed 2^53 in theory (qty × price); readers must parse integers losslessly
  (Java: `Long.parseLong`; TS: reject or use a big-int parser above `Number.MAX_SAFE_INTEGER`).
- Enums are lowercase wire names (`TxKind`, `Pool`…), except trade state (`ACTIVE`/`COMPLETE`/`CANCELLED`, as in the
  sync contract). An unknown enum value makes the line invalid (it is skipped and counted).
- `ac` is optional **inside an account's own journal** (the folder is the account). It is required wherever records of
  several accounts mix: fixtures, exports, sync payloads, and on any record that refers to another account (group legs
  resolve through the ref, so they don't need it).
- **Unknown keys are kept**: the codec stores them in the record's `extra` and writes them back when the record is
  re-encoded (2.0 → 2.x → 2.0 round trips lose nothing). **Unknown `k`**: the line is kept verbatim (`UnknownRecord`),
  skipped by the engine, counted, and written back by compaction.

## 3. Ids and refs

- **Ids** are opaque strings matching `[A-Za-z0-9_.-]{1,64}` (`Refs.ID`). In practice:
  - trade: the stable trade id from `v2/a-trade-identity` (`OfferEvent.uuid`), kept across fills, restarts and cancels;
  - movement, transaction, decision, group, policy: a random UUID;
  - records the engine derives from a decision: `<decisionId>.<suffix>` (transfer `.out`/`.in`), or the id the decision
    names (recipe leftovers, `lo`), so replays create the same ids;
  - account: the account hash as an unsigned decimal string.
- **Refs** name a source in a leg: `f:<tradeId>:<seq>` for a fill record, `m:<movementId>` for a movement (`Refs`).
- Suggestion keys: [§12](#12-unresolved-suggestions).

## 4. Facts

### 4.1 Trade `t`

The sync contract's trade, short keys. `f`/`sp` are cumulative and never decrease; fills carry the deltas.

| key | field | notes |
|---|---|---|
| `i` | id | stable trade id |
| `ac` | account | optional in own journal |
| `it` | itemId | |
| `b` | buy | always written |
| `sl` | slot | 0-7, absent for site/import trades |
| `p` | offerPrice | listed price per unit, persisted from 2.0 on |
| `q` | totalQty | |
| `f` | filledQty | cumulative |
| `sp` | spent | cumulative gp, **before tax** |
| `st` | state | `ACTIVE` `COMPLETE` `CANCELLED` |
| `c` / `u` | createdAt / updatedAt | epoch ms (`c` = tradeStartedAt for converted v1 records) |
| `tk` | ticksToFirstFill | null when unknown (offline first fill) |
| `src` | source | `plugin` `site` `import` |
| `n`, `x`, `del` | note, excluded, deleted | an excluded/deleted trade's fills are ignored (voids what used them) |
| `gb` | givenBack | always with `del`: the trade came with a 1.x file this account gave back. No choice brings it back here, and another account can have it ([sync.md](sync.md), "Trades given back") |
| `ta` | taken | equals `mt`: the account claimed that file again. Nobody edited the trade then |
| `pl` | pool | per-trade pool tag (beats every policy), null = default |
| `mt` | modifiedAt | |
| `sa` | sameAs | with `del`: this is a second record of that trade's order, made by a PC that didn't know of the first. That trade has its units (sync.md, "One order, two PCs") |

A trade line is written **with every fill flush** (same write batch), so every journal file that holds a fill also
holds its trade, and a month can be read without the month the order was placed in.

### 4.2 Fill `f`

Coalesced fills of one trade: [§8](#8-fill-coalescing). Immutable; identity `(t, s)`; ref `f:<t>:<s>`.

| key | field | notes |
|---|---|---|
| `t` | tradeId | |
| `s` | seq | 0, 1, 2… per trade |
| `ac` | account | optional in own journal |
| `it`, `b` | itemId, buy | copied from the trade so the line is self-contained (per-item index, validator) |
| `q` | qty | delta, > 0 |
| `sp` | spent | delta gp before tax |
| `a0` | atMin | earliest fill time covered |
| `a1` | atMax | latest fill time covered; **omitted when equal to `a0`** |
| `ql` | quality | `live` `offline` `legacy` |

### 4.3 Movement `m`

A non-GE inventory change. `q > 0` is an inflow (a lot; `val` = its cost), `q < 0` an outflow (`val` = its proceeds).

| key | field | notes |
|---|---|---|
| `i`, `ac`, `it` | id, account, item | |
| `q` | qty | signed, ≠ 0 |
| `val` | value | gp total; omitted = unknown |
| `ty` | kind | `opening` `alch` `consumed` `produced` `craft` `player-trade` `transfer` `gift` `drop` `other` |
| `a` | at | its order time |
| `pl` | pool | inflow: pool it lands in; outflow: pool to consume; null = default |
| `src` | origin | `user` `suggestion` `live` `import` `migration` `bulk` `site` `engine` |
| `n`, `del`, `mt` | note, deleted, modifiedAt | editing/deleting voids the transactions using it |

Fixed directions: `opening`, `produced`, `craft` are inflows; `alch`, `consumed`, `drop` are outflows; an `alch` has a
known value. **Player trades never carry the counterparty's name** (no field; `n` is never auto-filled with it).
A `craft` movement is a recipe product or leftover, written by the engine with its producer; it is usable only while
its producer is active (voiding the producer retracts it and voids its consumers).

## 5. Transactions `x`

The realized event: inputs (units of inflows, at cost) → outputs (units of outflows) and, for recipes, crafted lots.

| key | field | notes |
|---|---|---|
| `i` | id | |
| `ac` | account | **attribution account**: the seller / owner of the outflow |
| `g` | group | account group whose members' lots funded it; null = one account |
| `ty` | kind | [§6](#6-transaction-kinds) |
| `st` | state | omitted = closed; `awaiting_rebuy` (reverse only) |
| `m` | method | `v2` (engine, may be re-matched), `user` (pinned intent), `legacy` (frozen v1 result) |
| `pl` | pool | pool of the inputs; omitted = `flip`. **One pool per transaction**: a sale drawing on two pools is two transactions |
| `in`, `out` | legs | arrays of `[ref, from, to]`; both always written |
| `mk` | makes | craft movements produced (recipes only) |
| `c` | cost | Σ input values; omitted = unknown |
| `pr` | proceeds | Σ output values before tax; omitted = unknown |
| `tx` | tax | Σ per-fill tax shares of the outputs ([§9](#9-tax)) |
| `oc` | otherCost | signed: fees/repairs > 0, coins received by a recipe < 0 |
| `rt` | retained | cost carried into `mk` lots |
| `pf` | profit | omitted = unknown |
| `oa` | openedAt | order time of the earliest input (reverse: of the sale) |
| `a` | closedAt | recognition time ([§6](#6-transaction-kinds)) |
| `wm`, `why` | writeoff mode, reason | writeoff only |
| `pm`, `uv` | produced mode, market unit value | produced only |
| `tree` | recipe tree | recipe only ([§6.3](#63-recipe-trees)) |
| `pv` | provenance | `fifo@1`, `short@1`, `decision:<id>`, `policy:<id>`, `legacy@1`, `fresh@1` (old stock closed by an upgrade that starts at zero), `migration@1`, `site` |
| `sup` | supersedes | the transaction this one replaces (voided in the same batch) |
| `n`, `cr` | note, createdAt | wall clock |

**Totals are stored** so that reports, `totals.json.gz` and the site never need the sources to sum profit. Each total
must equal the sum of its legs' shares; the engine and the site check this ([§14](#14-validation)).

```
profit = proceeds − tax − cost − otherCost + retained
```

Exceptions: writeoff `close` → profit 0; produced `none` → cost := proceeds − tax (so profit 0). Profit is null iff cost
or proceeds is null. An open (`awaiting_rebuy`) reverse flip has cost and profit null.

**Voids `xv`**: `{k:"xv", i:<transactionId>, a, why, by}`. `why`: `rematch` `decision` `revert` `cascade` `delete`
`late` `sync`; `by`: the decision (or producer transaction) that caused it. A void is sticky: a voided transaction is
never revived; a new one is written (`sup` = old id). The voided inputs become open lots again; its outputs are
re-matched or become missing buys; its craft lots are retracted (cascade).

## 6. Transaction kinds

| kind | inputs | outputs | profit | recognized at (`a`) |
|---|---|---|---|---|
| `flip` | earlier inflows of pool `pl` | sell fills (or `other` outflow movements, e.g. sold to a shop) | proceeds − tax − cost | the sale's order time |
| `reverse` | **later** buys (empty while `awaiting_rebuy`) | the sale | proceeds − tax − re-buy cost | the re-buy (open: the sale, profit null) |
| `recipe` | lots of several items (tree leaves) | sold product units and/or `mk` craft lots | proceeds − tax − cost − oc + retained | the last input or output |
| `alch` | lots | an `alch` movement (value = coins) | value − cost (no tax) | the alch |
| `trade` | lots | a `player-trade` movement (value may be unknown) | value − cost, null if unknown | the trade |
| `transfer` | lots | a `transfer` movement on the sender | 0 (proceeds = cost); the receiver gets a `transfer` inflow at that cost | the transfer |
| `writeoff` | lots | none, or the `consumed`/`drop`/`gift` outflow movement it books (proceeds 0) | `loss`: −(cost + oc); `close`: 0 | the decision or movement (consumed policy: the buy) |
| `produced` | none | sell fills of produced units | `none`: 0; `zero`: proceeds − tax; `market`: proceeds − tax − uv·qty | the sale |

There is **no margin kind**. Merch and personal sales are `flip` with `pl` = `merch` / `personal`. Frozen v1 results
(hybrid) are `method: legacy`, usually `flip` or `recipe`, and may be numbers only (no legs).

### 6.1 Reverse flips and `awaiting_rebuy`

- The default pairing is always the regular flip. A swap is a decision addressed by the **output range**
  (`r`, `u0`, `u1`), not by transaction id, so it replays.
- `swap_reverse` with re-buy refs: void the flip, write a `reverse` (method `user`) funded by the re-buy; the displaced
  original buy moves to **Kept** (`personal`, decision 6). Without refs: write a `reverse` with `st: awaiting_rebuy`
  (no inputs, `c`/`pf` omitted, `a` = the sale).
- The next buy of the item closes open shorts first, oldest first (method `v2`, `pv: short@1`), possibly in part: the
  open transaction is voided and replaced by a closed reverse for the covered units plus a new open one for the rest.
- `swap_regular` turns it back into a regular flip (method `user`). **Undo** is different: rewriting the swap decision
  with `rv` voids what it made and restores the previous transactions exactly (method `v2` again).
- If the re-buy was already used by a later sale, the swap needs `cas: true` and its preview lists the re-matched sales.

### 6.2 Write-off ("Mark as gone")

The user chooses **each time** (decision 5): `wm: "loss"` books the cost as a loss; `wm: "close"` closes the holding with
profit 0 (no profit change). `why`: `gone`, `consumed`, `dropped`, `death`… The consumed-as-expense policy/rule writes
the same record automatically (`m: v2`, `wm: loss`, `why: consumed`, `pv: policy:<id>` or `decision:<id>`). A recorded
`consumed`, `drop` or outgoing `gift` movement is booked the same way, with the movement as the output (its value is
ignored: proceeds 0; something given for value is a player trade).

### 6.3 Recipe trees

One `recipe` transaction holds a whole tree (owner add-on, from `poc/v2-ledger`):

```jsonc
"tree": {"it": 100, "q": 1, "in": [0],                       // root: the product; uses input leg 0
         "c": [{"it": 102, "q": 2, "mk": 3, "oc": 300,       // component batch: makes 3, parent uses 2
                "in": [1], "lo": "m:d-r.c"}]}                // ingredient leg 1; leftover craft lot
```

- Node keys: `it` item, `q` units the parent uses (root: units output or kept), `mk` units the batch makes (omitted = `q`),
  `oc` other cost, `in` indices into the transaction's `in` legs, `c` children, `lo` ref of the leftover craft movement.
- A node's batch cost = Σ its legs' values + Σ its children's used cost + `oc`. The parent uses
  `share(batch, 0, q, mk)`; the leftover `batch − used` becomes the craft lot `lo` (listed in `mk`, counted in `rt`).
  A root whose product is kept rather than sold lists the product as a craft movement in `mk` too.
- Transaction totals: `c` = Σ all input legs, `oc` = Σ node `oc`, `rt` = Σ crafted lot values.
- **Guards** (rejected before anything changes): depth ≤ 16, ≤ 500 nodes, **no node of the same item as one of its
  ancestors** (cycle), every input leg used by exactly one node, a node with extra units has a leftover of exactly that
  many units. Craft lots are available from the latest order time of their node's inputs.
- In a `recipe` **decision**, node `in` indices point into the decision's `refs` (explicit lots); a node with neither
  legs nor children takes FIFO lots of its item, causal to the sale.
- **Explicit-lot leaves** (schema 2): a decision node with legs, no children and no co-products, whose every leg is a
  lot of the node's own item, takes **only its `q` units** from those lots (a node with several legs shares one cap),
  not every free unit of each ref. Units the refs no longer hold (two decisions name the same units, as 1.x recorded
  some recipe flips) come from FIFO lots of the item instead (counted in `Ledger.Stats.explicitShort`), and are a
  missing buy only when no lot is left. The 1.x import writes one such leaf per buy it consumed.
- **Co-products** (review M22): a batch that also makes other items (a set broken into its pieces, a dismantle's parts)
  lists them in `co: [{"it": 4720, "q": 1, "lo": "m:d-r.co0", "w": 1200000}]`, and the node carries its own weight `w`.
  The batch cost is split by weight: the node keeps `share(batch, 0, w, W)` (`W` = `w` + Σ co `w`), each co-product
  takes the next share as a craft lot `lo` of its own item (listed in `mk` with `q` units, counted in `rt`), so a later
  sale of another piece is paid by that lot instead of another set. Validator: `w` only with co-products, at most 32,
  `q` > 0, an item other than the node's, weights 0..1e15 with a positive total, each `lo` unique and made by the
  transaction with exactly `q` units.
- Expand/collapse = a new recipe decision on the same sale: it replaces the previous recipe (void + new), voiding
  whatever consumed its leftovers.
- **A sale recorded in parts** (§8) ends like the same sale recorded in one go. A decision is one part's; the parts of an
  order that name the same recipe share its batches (`RecipeMatcher.batches`, one batch as `RecipeBatch` reads it from the
  decision's tree):
  - a part first uses the units the parts before it left over, then makes whole new batches, so batches are rounded up once an
    order and not once a part;
  - what is left over is what the **last** batch cost (`rt`), not a share of all batches. At most 1 gp of rounding can stay
    with the leftover units instead of the profit; with co-products, up to 1 gp a result;
  - batches whose ingredients are all there have a known cost, the others are a missing buy, so one short ingredient
    doesn't hide what the rest cost;
  - a part that is recorded **after** the answer follows it (`DecisionIndex.followed`): what sold after the answer is made by
    the recipe first and takes a purchase of the product only for the rest; what sold before it (another PC's late record) the
    other way round. Undoing the answer undoes those parts too. Only recipes are followed: other answers (kept, sold first,
    another account's) are about units that were there, and a later part is asked about again;
  - the lots of a following part are named after its record: `m:<decision>.lo.f<seq>`, with `.u<unit>` when it is the
    record's second result.
  Recipes that name explicit lots, contain other recipes or make more than the sale needs keep a tree of their own per part.

### 6.4 Produced items

Sales of items the player made (runes crafted, logs cut: "Pak hem") have no buy. **Default `none`** (owner, decision 4):
the sale is burned, closed at cost = proceeds − tax, profit 0, kept out of flip profit and **out of Unresolved**.
Per account or item the user may opt in to `zero` (cost 0) or `market` (cost = market unit value at production × qty,
stored in `uv` so it stays locked; valuation = wiki 1 h average, then 6 h/24 h, then latest, at the production time
when known, else the sale). Only sales that no lot funds become `produced`; a sale is produced when a `produced`
policy or rule covers it, or when the user answers so (`produced` decision). Live-captured production can also write
`produced` inflow movements, which then fund sales like any lot.

## 7. Time and ordering

**Time-range rule** (shared with the site validator): a record covering fills in `[atMin, atMax]` is

- **available as a lot from `atMin`** (buys), and
- **ordered at `atMax`** (sells).

The order key of a source is `(orderTime, inflow before outflow, trade createdAt, tradeId, seq)`; movements use `a` as
their order time and their id as the tie-break. A lot can fund an outflow iff `orderTime(lot) ≤ orderTime(outflow)`
(same instant: the buy first, as in fifo_v2).

| quality | `a0` | `a1` |
|---|---|---|
| `live` | first fill observed in the flush | last fill observed (equal for one fill) |
| `offline` | last logout (`beforeLogin` fills) | the login that showed them |
| `legacy` | v1 `tradeStartedAt` | v1 last update |

Consequences: a converted v1 buy counts from when it was placed ("buy at start"), which funds sales fifo_v2 left
unmatched; this is intended (fixture `legacy fills`).

**Causality** (validator): `v2` flips and recipes use inputs with `orderTime(in) ≤ min orderTime(out)`; a `reverse`
needs `orderTime(re-buy) > orderTime(sale)`. `user` and `legacy` transactions are exempt (the review queue flags them).

**Late data** (a fact whose order time is before an outflow already matched in its book):

- A late inflow may fund missing buys after it; it never moves a known pairing.
- **Auto-recalculate within 24 h** (owner): if `arrival − atMax ≤ 24 h` (movements: `arrival − a`), the engine rematches
  the book from the late fact, so the result equals the time-ordered replay. Later than that, numbers stay locked
  and a `rematch` suggestion is raised (key `rematch:<item>:<anchor trade ids>`); accepting it is a `rematch` decision.
- Moved lots (`move`) are available in their new pool **from the move's time**; craft lots from their inputs' time.

**Replay** (`ComponentBuilder.replay`: every recalculation from the journal, on every PC):

1. Of everything the player can edit, the last version only: the greatest `mt` (`Edits.changedAt`; a trade's facts are those of its
   newest line, its marks those set last). Of two versions of one moment the line that arrived last; `LatestEdits` sees to it that this
   is the site's. A version written again counts from the arrival of its first line, as on a PC that only has that one.
2. Trades with their last marks go first: what is excluded or deleted never counted, whenever that was decided.
3. Fills and movements by arrival (`@a`), those of one millisecond by their own time. A result of 1.x waits for the last of the units it
   names: another PC's upgrade can have had one of those fills later.
4. Choices in the order of their last edit (`mt`, else the arrival their line carries, then id), but not before the fills and
   movements they name: another PC's clock can be behind. The latest one on a unit wins; the earliest one gets a shared buy. An answer
   the upgrade gave by itself (old stock used up, a pool) doesn't count on units with a choice of the player's own, whichever came
   first (`Edits.yields`).
5. A choice that can't apply stays stored and waits. It is tried again after every choice that follows, and after a fill or movement
   that comes late for it or for its item (`ComponentBuilder.tryAgain`), and counts from there on. Not at the end: a sale that comes
   later would take its units then, but only in a recalculation. A recipe is tried only when something it can use changed
   (`LedgerState.Unfunded`), as that costs a recalculation. One gap: a purchase from before its sale that is free again because a
   later sale was deleted doesn't start another try, so the recipe stays listed as not counted (only a recipe with picked lots, `in`,
   gets there, and no page makes one).
6. A choice sets units aside for itself only while it decides any unit of its sale: not when that trade is hidden, or when later
   choices have all of it. A deleted purchase funds no swap or recipe that names it (`Reservations`).
7. A write-off or transfer of a lot that a recipe or a transfer makes applies again whenever that lot is made again, before a sale can
   take its units (`Rematcher.keepForChoices`). A recipe that lost a part to another choice is made again when units of that part are
   free (`LedgerState.wanting`).

A recipe that is refused puts back everything its recalculation released, also results of other sales (`LedgerUndo`). The choices of one
command share recalculations; recipes chosen at different moments don't, or a recalculation could make other batches than the player saw.

So an undone choice leaves what there would be if it had never been made. A command that comes last in this order is applied to the
ledger as it is; any other one (an undo, a choice made again) is a replay with it, of which the difference is written. Edit times only
go forward (`EditTimes`): a new version is dated after the one it replaces and after every choice on its items, also when the clock was
set back.

## 8. Fill coalescing

Offers can sit for months, so **there is no journal line per partial fill** (owner). Per trade, the plugin keeps the
fills observed since the last flush in memory and writes **one fill record per trade per flush**:

- when the offer completes or is cancelled;
- on logout (and plugin shutdown);
- while the offer is active, **10 s after a fill, if the order's last record is long enough ago**: 1 minute after its
  first, 5 after its second, 20 after its third, then an hour (`FillCoalescer.flushDue`). What the player sees is made
  from the records (holdings, profit, the item's page), so a fill shows within seconds, or a few minutes when many follow
  each other. An order that fills in one go is one record as before, and one that runs for months has at most four more
  than once an hour. The records are counted by their seq, so a restart or another PC doesn't start over;
- the running buys of an item, and of the parts it is made from, **once per sell order** of it, when that order is first
  seen (`FillCoalescer.sellSeen`): units of a running buy can be collected and sold long before it ends, and until its
  line the sale would have no buy. A buy that filled while logged out counts too when the login showed the sell order
  first.

What the early records cost (`FillCostProbe`; three orders in five run from 2 minutes to 10 hours):

| | orders | open month, an order | closed month, an order | results |
|---|---:|---:|---:|---:|
| small day, hourly only | 12 | 1.6 KB | 144 B | 9 |
| small day, now | 12 | 3.2 KB | 212 B | 22 |
| busy day, hourly only | 66 | 1.6 KB | 106 B | 75 |
| busy day, now | 66 | 2.8 KB | 163 B | 136 |

Each record of a sale makes a result of its own, about as long as before; the pages still show the order as one flip, and so
do the counts: `totals.json.gz` counts a sale once a month and knows which sales go on in another month
(`MonthItemTotals.parts`, `across`), so a report over both months has one flip as well. An answer in Unresolved is about the
order too: what was kept, bought on another account or entered as a cost is there for the first part that sold, and "sold
first, bought back" compares whole orders, one that is still buying not yet.

The record covers every fill since the previous flush: `q`/`sp` are the deltas, `a0`/`a1` the time range, `s` the next
seq. A flush mixing qualities takes the worst one (`legacy` > `offline` > `live`). The trade line (with cumulative
`f`/`sp`) is written in the same batch. The site receives fills with the same shape (sync v2's `fills[]`), so both sides
apply the same time-range rule. Live snapshots (slot progress, profit if filled) come from memory, not the journal.

## 9. Tax

One versioned function (`Tax`, version 1), **applied per fill record**:

```
fillTax(item, qty, spent, atMax) = qty × taxFor(item, floor(spent / qty), atMax)
taxFor(item, unitPrice, at):
  at < 2021-12-09 18:00 UTC, or item always exempt (bond, tools…)           → 0
  at ≥ 2025-05-29 10:30 UTC and item in the 2025-05-29 exempt list          → 0
  at < 2025-05-29 10:30 UTC: unitPrice ≥ 500,000,000 ? 5,000,000 : floor(unitPrice × 1%)
  otherwise:                 unitPrice ≥ 250,000,000 ? 5,000,000 : floor(unitPrice × 2%)
```

Dates and lists are `Constants` / `Tax` (the same table as the fixtures' `taxPolicy`). A leg's tax is
`share(fillTax, from, to, qty)`. Tax is per fill, so a sale spanning the rate change is split correctly when its
flushes are; a single record spanning it (a v1 record, or an offline flush across that instant) is taxed at `atMax`.
**The server recomputes tax** with the same version and rejects a mismatch. A future rule change bumps `Tax.VERSION`;
locked transactions keep their stored tax.

## 10. Choices: decisions, policies, rules

### 10.1 Decision `d`

| key | field |
|---|---|
| `i`, `ac` | id; account (null = every account, rules only) |
| `ty` | `answer` (carries `key`), `edit`, `rule`, `dismiss` (carries `key`, changes nothing) |
| `op` | operation, below |
| `key` | suggestion key answered or dismissed |
| `r`, `u0`, `u1` | target units: ref + `[from, to)` |
| `refs` | other refs: re-buys (`swap_reverse`), explicit lots (`recipe` tree legs) |
| `t`, `it` | tradeId, itemId |
| `pl`, `pls` | pool, pools |
| `wm`, `why`, `pm`, `uv`, `tree`, `oc` | as on transactions |
| `toac` | target account (`transfer`) |
| `cas` | allow cascading re-matches (shown in the preview) |
| `sn` | since: rematch start, or a rule's effective time for `future` |
| `rule`, `ap` | standing rule and its scope (`future` / `future+past`) |
| `pin` | pinned: survives and is replayed by a rematch |
| `rv` | revertedAt: set = undone |
| `gb` | with `rv`: it went with a 1.x file this account gave back, the player didn't take it back. It counts for nothing when the account claims the file again |
| `ta` | equals `mt`: the upgrade made this recipe or pool again when the account claimed that file again |
| `a`, `src`, `mt` | made at (wall clock), origin, modifiedAt |

| `op` | required arguments | effect |
|---|---|---|
| `swap_reverse` | `r u0 u1`, optional `refs`, `cas` | flip → reverse (or awaiting_rebuy); displaced buy → Kept |
| `swap_regular` | `r u0 u1` | reverse → flip |
| `pool_trade` | `t pl` | tag a trade's units (future fills too) |
| `move` | `r u0 u1 pl` | move open units; available in the new pool from `a` |
| `recipe` | `r u0 u1 tree`, `refs` | recipe tree for sold units; replaces a previous recipe |
| `writeoff` | `r u0 u1 wm`, `why` | mark open units as gone (mode asked each time) |
| `transfer` | `r u0 u1 toac` | move open units to another account at cost |
| `produced` | `r u0 u1 pm`, `uv` | book outflow units as produced |
| `delete_trade` / `include_trade` | `t` | exclude / re-include a trade (include is a late fact) |
| `rematch` | `sn`, `it` (absent = whole account) | recalculate from `sn`; user transactions stay |
| `policy` | `rule` | rule action: apply the rule's policy template |
| `none` | | dismissals |

Each decision is applied on a preview copy first and journaled **only if it succeeds** (a failed decision must never
reach the journal). What it changed is written as voids + transactions with `pv: decision:<id>`. **Revert** = the same
decision rewritten with `rv`: the items are calculated as if it had never been made. **Pinned** (`pin`) decisions are replayed by
a rematch; unpinned ones (bulk-accepted guesses, migration answers) are dropped by it and their suggestions re-evaluated.

### 10.2 Policy `pol`

An account-wide (`it` absent) or per-item setting the matcher reads. Upsert; `del` to remove.

| `ty` | argument | meaning | default without a policy |
|---|---|---|---|
| `produced` | `pm` | sales no lot funds are produced items | not produced (missing buy) |
| `consumed` | | buys are used up on arrival (writeoff loss, `why: consumed`) | not consumed |
| `pool` | `pl` | pool of new inflows | `flip` |
| `sell` | `pls` | pools a sell consumes, in order | `[flip]` |
| `merch_next` | `n` (per item) | one-shot: the next `n` sold units consume `merch` first, then the sell pools | |

`sn` is the effective time; `ap: future` applies to data ordered at or after it, `future+past` recalculates everything
(previewed). `merch_next` progress is counted from the transactions with `pv: policy:<id>`, so replays are exact.

**Precedence for one fill or movement**: per-trade tag/decision > rules (newest first) > item policy > account policy
> built-in default. **Investments are held out of flip matching**: sells consume `[flip]` unless a `sell` policy or
`merch_next` says otherwise.

### 10.3 Rule

A decision with `ty: rule` carries `rule` = `{when, pol, pl, pls, pm, dis}`:

- `when` (all present fields must match): `it` items, `b` buy/sell, `minq` minimum units, `mingp` minimum gp total,
  `ac` accounts, `det` detector (dismiss rules).
- action: a policy template (`pol` + its argument; not `merch_next`, which is one-shot) or `dis: true` (auto-dismiss
  the matching suggestions of `det`).

Example "always treat nature rune buys as used up": `{"when":{"it":[561],"b":true},"pol":"consumed"}`, `ap: future+past`.

## 11. Accounts, groups, pools

**Account `acct`**: `i` account hash (unsigned decimal of `getAccountHash()`), `gm` game (`osrs` default, `osrs-hc`,
`rs3`), `names` = `[[displayName, firstSeenAt], …]` in the order seen (UI: latest name, older ones in a tooltip), `g`
group, `fz` hybrid freeze cutover ([§20](#20-changes-after-m1)), `mt`. Every account has one: an upgrade from 1.x writes it, and
an account 1.x never saved gets it once its name is known (`V2Runtime.named`). That one has `mt` 1, `NEVER_EDITED`: it only says
the account is there, so it never replaces a record from another PC. A login under a new name adds the name, with the time as `mt`;
only a login after the last name's `firstSeenAt` does, so logins that are looked at again (or were left by a client that crashed) name
nothing. The sidebar shows the name of the record that counts.

**Group `grp`**: `i`, `nm` name, `mem` member account hashes, `del`, `mt`. **One group per account.** Members share lots:
a buy on one account funds a sale on another; the transaction goes in the **seller's** journal with `g` set, `ac` = the
seller, and **the selling account claims the profit**. Each leg keeps its own ref, so "cost supplied by account X" is
derivable. Membership applies to the whole history: changing it is a previewed recalculation, never incremental.
Without a group, moves between accounts are explicit `transfer` decisions.

**Pools** (frozen internal names; never shown in the UI):

| internal | UI | meaning |
|---|---|---|
| `flip` | Flip stock | default trading stock, consumed by causal FIFO |
| `merch` | Investments | long-term holdings, held out of flip matching, realized when sold from it |
| `personal` | Kept | own use; a reverse flip's displaced buy lands here |

UI vocabulary: holding (open lot), missing buy (unknown cost), Unresolved (review queue), recalculate (rematch), mark as
gone (writeoff), Used up (consumed).

## 12. Unresolved suggestions

Suggestions are derived by detectors (W4) and cached (`sug` records, rebuildable). Answers and dismissals are decisions
carrying the suggestion's **stable key**, so they survive rebuilds, detector changes and sync (the site's detectors may
differ).

| key | field |
|---|---|
| `key` | `<detector>:<itemId>:<anchor>+<anchor>…`, anchors sorted (`SuggestionRecord.key`) |
| `det` | `broken` `recipe` `decant` `cross-account` `missing-buy` `stale` `reverse` `rematch` (no `:` in names) |
| `it`, `ac` | item, account |
| `anc` | anchor trade ids (or movement ids) |
| `gp` | signed profit change if the guess is accepted; null when it can't be estimated (inbox sorts by |gp|) |
| `conf` | `sure` (detector precision ≥ 90%: recipes, decants; eligible for "Accept N sure guesses"), `likely`, `maybe` |
| `src` | `migration` (raised while converting pre-2.0 history) or `live` |
| `a` | created at |
| `guess` | the decision accepting it would write (no `i`/`a`/`src`) |

Produced sales (any mode) are never suggestions.

## 13. Schema version and upgrades

- `Schema.VERSION = 2` (see the history below). Every journal file starts with
  `{"k":"h","v":2,"ac":…,"mo":"YYYY-MM","cr":…,"app":"2.0.0"}`; a file without a header is read as version 1.
  `account.json` carries `v` too: every save writes this build's version, and taking an older account's lease stamps
  it before anything is appended, so an older build opens the account read-only rather than misreading new lines.
- History: **1** = M1 (frozen 2026-12-15). **2** = recipe co-products (`co`, `w`, §6.3) and explicit-lot leaves
  (§6.3): a schema-1 build would drop `co`/`w` when it rewrites a decision and would cost explicit leaves from FIFO,
  so it must not write into these accounts.
- **Additive changes keep the version**: new optional keys, new record kinds, new enum values (older readers skip a
  line with an unknown enum value and count it). Unknown keys are written back; unknown kinds are kept verbatim.
  Exception: bump the version when a player can record something new, because an older writer acknowledges inbox lines it
  doesn't understand.
- **Breaking changes bump the version.** A newer reader upgrades older lines on read (a pure `upgrade(v, json)`);
  files are rewritten only when a sealed month is compacted. A reader **never appends to a file, nor writes
  `account.json`, whose version is higher than its own** (`Schema.canWrite`): it shows "updated by a newer version"
  and stays read-only for that account.
- Loading never fails as a whole: a malformed line (`RecordFormatException`) is skipped and counted.

## 14. Validation

**Single-record invariants** (`RecordValidator.problems`, used by the codec's callers, the engine before journaling and
the site before storing): ids/refs well-formed; quantities and gp non-negative where they must be; `atMin ≤ atMax`;
movement directions per kind; legs `0 ≤ from < to`, no two legs of one transaction overlapping; profit arithmetic and
null-ness ([§5](#5-transactions-x)); per kind: flips have inputs and outputs with equal units (except numbers-only
`legacy`), awaiting_rebuy has no inputs and unknown cost/profit, writeoff has proceeds 0 and a mode,
produced has no inputs and its mode's cost, writeoff outputs are movements only, transfer profit 0, alch/trade/transfer outputs are movements, only recipes
`mk` and have a `tree`, tree guards ([§6.3](#63-recipe-trees)); decisions carry their op's arguments, writeoffs a mode;
policies their type's argument; suggestion keys match their parts. A result of the engine that fails here is left out and logged, the
rest of its batch is written (`Journal.write`): one bad result must not keep a profile from opening.

**Cross-record checks** (need the sources; engine W2 and site W7): refs exist, are usable (trade not excluded/deleted,
movement not deleted) and belong to the account or its group; inputs are inflows, outputs outflows; one item per
non-recipe transaction; inputs come from `pl` (reverse/transfer exempt); **every total equals its legs' shares**
(`c`, `pr`, `tx` with the per-fill tax); causality ([§7](#7-time-and-ordering)); no unit allocated twice across active
transactions; a fully allocated source allocates exactly its total (conservation); craft values equal their node's
cost share; a craft lot is consumed only while its producer is active; at most one group per account.

## 15. Threading rule

- **One ledger thread is the single writer** of ledger state and journals (a single-thread executor per profile).
- The **client thread** (GE events, logout, login snapshot) and the **EDT** (user edits, previews) never touch ledger
  state: they **post commands** (append facts, apply decision, preview decision, rematch, flush) to it.
- After each command batch the ledger thread **publishes an immutable snapshot** (`LiveSnapshot`, report views) through a
  volatile reference; readers on any thread use the last snapshot and never block. Client-thread reads must be O(1).
- **Previews run on a copy** (the affected books replayed into a scratch ledger) on the ledger thread; the live ledger
  is untouched until the decision is applied, and only a successful decision is journaled.
- Disk IO (appends, sealing, compaction) runs off the client thread and the EDT; compaction holds the account lock.

## 16. Memory budgets

Targets for W2's CI tests (heap retained, measured after `System.gc()`, JDK 11, RuneLite's 768 MB heap):

| case | budget |
|---|---|
| Novitas-size account (179k orders), retained after login | **≤ 30 MB** |
| Novitas-size account, peak during migration | **≤ 80 MB** |
| median account, retained after login | **≤ 5 MB** |

How (from the PoC): hot window in memory (current + previous month), `lots.json.gz` (open lots) and `totals.json.gz`
(per-month per-item totals) on disk, older months on demand, interned ids, legs as
`[refIdx, from, to]`, derived values recomputed on load. CI can use a synthetic generator scaled to Novitas's shape
(no real user data in the repo).

## 17. Golden fixtures

Files: `src/test/resources/v2/fixtures/*.json`. Both Java and TypeScript run them.

- `fifo-v2.json`: the fifo_v2 cases shared with the site (`flip-fixtures.json`, `site-flip-fixtures.json`), **without
  the margin-check cases**, converted to journal lines (one `live` fill per trade at its `updatedAt`). Generated by
  `FifoV2FixtureConverter` and cross-checked against the source cases' flips and unmatched sales; regenerate with
  `REGEN_V2_FIXTURES=1 ./gradlew test --tests '*LedgerFixturesTest*'`.
- `ledger.json`: hand-designed ledger cases: coalesced fills with time ranges, late data within and after 24 h, swap
  regular ↔ reverse (+ undo, swap back, awaiting_rebuy), pools (item policy, trade tag, `merch_next`, move), a recipe
  tree with a leftover, a group sale, produced (default + both opt-ins), both write-off modes, a consumed rule applied to
  the past, legacy fills, a transfer.

Format:

```jsonc
{
  "format": "flipping-utilities/ledger-fixtures", "schema": 2, "taxVersion": 1, "description": "…",
  "cases": [{
    "name": "…", "tags": ["swap"], "note": "why the answer is what it is",
    "settings": { "autoRematchWindowMs": 86400000, "prices": [{"it": 1515, "at": 0, "p": 150}] },  // optional
    "input": [ {"k":"t",…}, {"k":"f",…,"@arr": 1767240000000}, {"k":"d",…} ],   // journal lines, ARRIVAL order
    "expected": {
      "transactions": [ {"k":"x",…} ],    // active transactions, without "i"
      "unfunded":     [ {"r":"f:s1:0","u0":5,"u1":8} ],             // missing-buy unit ranges
      "lots":         [ {"r":"f:b1:0","u0":6,"u1":10,"pl":"merch","c":40000} ],  // open units, pool, cost
      "movements":    [ {"k":"m",…,"src":"engine"} ],   // records the engine must create (craft, transfer)
      "profit": 18280,                    // Σ pf of active transactions
      "suggestions": ["rematch:4151:b0"]  // optional: keys that must be present (subset)
    },
    "checkpoints": [ {"after": 6, "expected": {…}} ]   // state after the first N input lines
  }]
}
```

Semantics for runners:

- Feed `input` in order. Keys starting with `@` are fixture-only and stripped before decoding: `@arr` = arrival time
  (default: the record's own time: `a1`/`a0` for fills, `u` for trades, `a` for movements and decisions, `sn` for
  policies). Accounts are explicit (`ac`).
- Compare `transactions` as a multiset after dropping `i`, `cr`, `sup`, `pv`, `n`. Within a transaction, compare legs
  sorted by `(ref, from)`, except a recipe with a `tree` (indices matter: keep order).
- `unfunded`, `lots` and `movements` are compared as sets; `settings.autoRematchWindowMs` defaults to 24 h;
  `settings.prices` feeds market valuations (latest price at or before the time asked).
- Java: `LedgerFixturesTest` parses every file, round-trips and validates every line, and checks each case's own
  consistency: totals equal leg shares with the per-fill tax, units of every source tiled exactly by legs + lots +
  unfunded, causality and recognition times, recipe leftovers, profit sums. **It does not run an engine**: W2 adds the
  engine run; the site (W7) runs the same files through its validator and its site-only matcher.

## 18. Decisions taken in M1

Choices where the plan was silent or ambiguous, picked to fit PLAN.md:

1. **Gaps are not stored.** Missing buys are derived from outflow units no active transaction covers (sync PoC rule).
   The ledger PoC's gap transactions are dropped; a partially funded sale is one transaction for the funded units.
2. **Legs are `[ref, from, to]` without values**, and transactions store totals (`c`, `pr`, `tx`, `pf`). Reports and
   `totals.json.gz` read totals; validators recompute legs. The sync PoC's `{ref, qty, cost}` legs become unit ranges.
3. **One recipe transaction per tree** (ledger PoC), with leftovers/kept products as `craft` movements in `mk`
   (sync PoC's craft idea). Cycle and depth guards are on the tree.
4. **No `consumed`, `merch`, `sale`, `convert`, `margin` kinds.** Consumed = writeoff `loss` with `why: consumed`;
   merch/personal sales = `flip` with `pl`; a recipe that only makes lots replaces `convert`.
5. **Writeoff `close` books profit 0 even when the cost is known**, and keeps `c` for the record.
6. **Produced** applies only to sales that no lot funds and that a policy/rule/answer marks; the mode defaults to `none`.
   `market` stores `uv` on the transaction.
7. **Sells consume `[flip]` by default even when the item's buys default to `merch`** (Investments are held out unless
   chosen: `sell` policy or `merch_next`). The ledger PoC's "`[merch, flip]` in item merch mode" is dropped.
8. **A moved lot is available in its new pool from the move's time**, so moving units never silently funds old
   missing buys; funding those is an explicit answer.
9. **Late-data window**: lateness = arrival − `atMax` (movements: `a`), auto-rematch when ≤ 24 h.
10. **Fills carry `it` and `b`**, and a trade line accompanies every fill flush, so months and items load independently.
11. **Undo ≠ swap back**: undo reverts the decision (exact restore, method `v2`); `swap_regular` is a new user pairing.
12. **Engine-derived record ids** come from the decision (`<id>.out`, `<id>.in`, tree `lo`) so replays are stable.
13. **`ac` optional inside an account journal**, required elsewhere.
14. Ids allow `[A-Za-z0-9_.-]{1,64}` (UUIDs in production, readable names in fixtures); the site PoC's UUID-only refs
    must relax to this.
15. Policies (`pol`) are settings; rules are decisions whose action is a policy template. Precedence in §10.2.

## 19. Open for W1 / W2 / W7

- **W1**: where `acct`, `grp`, `pol` live (suggested: `account.json` for the account and its policies, a profile-level
  file for groups) and where `sug` is cached; the in-memory fill buffer for coalescing must survive a crash between
  flushes (recover from the login slot snapshot: the trade's cumulative `f`/`sp` minus flushed fills becomes an
  `offline` fill). Compaction keeps unknown lines.
- **W2**: transaction id generation (random vs deterministic from journal position); the exact detector that raises
  `rematch` suggestions for late data > 24 h; partial closing of open shorts as void + 2 new records; producing the
  per-item totals from stored totals; making the fixtures' expected transactions pass (first run the equivalence
  suite without margin pairing).
- **W7**: relax ref/id regexes to §3; accept unit-range legs; recompute tax with `Tax` version 1; lossless big integers;
  map `fills[]` to the same `a0`/`a1`/`ql` shape; drop `marginCheck` and the `margin` kind; run `fifo-v2.json` with the
  site-only matcher and `ledger.json` through the validator (expected transactions must validate against the input facts).

## 20. Changes after M1

All additive (schema version stays 1), except the schema 2 entry below.

- **Schema 2 (recalc gap, review recheck m2)**: recipe-tree co-products `co`/`w` and explicit-lot leaves (§6.3). No new
  keys beyond those; the meaning of a decision leaf with legs changes (only its `q` units). `Schema.VERSION = 2`,
  journal headers and `account.json` carry it; a schema-1 2.0 build sees `v: 2` and stays read-only for the account.
  The upgrade also writes `migration.pending: true` in `account.json` until the runtime has taken the converted account
  in (an account still pending at start is the journal of an upgrade that didn't finish: set aside as
  `<hash>.failed-<t>`, never adopted), and `migration.build.recipeOutputsDropped/recipeFifoUnits/recipeCycleUnits`.

- **`acct.fz` (W2, for W3's hybrid migration)**: freeze cutover, epoch ms. Outflows of the account ordered before it
  keep their v1 result and are never matched by the engine, nor listed as missing buys, unless they lost their purchase
  since (`KeptSales`, w3-migration.md); inflow units the legacy
  results don't use stay open and fund later sales in FIFO order. Changing or removing `fz` is a recalculation of the
  account (previewable like any rematch). Without `fz` an account is fully v2. `fz` is sticky: an `acct` record
  without it keeps the cutover an earlier one set (sync v2: another PC's upgrade of an empty 1.x file writes such a
  record; the site keeps it the same way). Removing it is `fz: 0`.
- **Legacy results are journal input (W2/W3)**: the migration journals `x` lines with `m: legacy` (`pv: legacy@1`)
  after the converted facts and before live matching uses their units. The engine replays them: their legs' units are
  used for good (no rematch releases them) and their totals are v1's (not checked against leg shares). A legacy `x`
  whose units are already matched by a v2 transaction is refused. A numbers-only legacy `x` (no legs) touches no lot;
  it counts in reports under item 0 (unknown item). Multi-item legacy results tie their items for recalculation.
- **Answers to §19 for W2**:
  - Transaction ids are random UUIDs (`IdSource.random()`); a recalculation keeps the id of every transaction whose
    content is unchanged, so ids do not need to be deterministic. Another device's identical transaction adopts its
    id (`LedgerEngine.appendRemote`).
  - Rematch suggestions for late data beyond 24 h are derived from book state (late-from key and anchor trade ids), not
    journaled; `LedgerSnapshot.suggestions` lists them, key `rematch:<item>:<anchors>`.
  - Partial closing of an open short: the `awaiting_rebuy` record is voided and replaced by a closed `reverse` for the
    covered units plus a new `awaiting_rebuy` for the rest.
  - `totals.json.gz` rows come from stored totals only (`DerivedState.MonthItemTotals`, month = UTC month of `a`, recipes
    under their root item, missing buys on rows with `kind = null` in the sale's month). `parts` (`sp`): how many of a row's
    results are further parts of a sale the month already counts; `across` (`sm`): the ids of the row's sales that other
    months count too. Only results with a known profit count. `ENGINE_VERSION` 4 (5: results depend on the last version of every
    record, §7; 6: sales from before the cutover that lost their purchase): older files are made again at the first start.
- **Recipe root leftovers**: the §6.3 node rule applies to the root too: a root whose batch makes more units (`mk`) than
  the decision's sold range gets a leftover craft lot (`lo`) for the extra units, at the last batch's remaining cost. Built by
  `RecipeCatalog.decision` (W8 seam) when the sold units are not a whole number of batches; the engine books it over the parts
  of the order (§6.3, "A sale recorded in parts").
- **Item tags (`StoredRecord.items`, W1)**: facts: their item; `x`: items of all legs (and tree); `xv`: its
  transaction's items; `d`: target, refs, trade, tree and rule items (plus the items the UI passes); `pol`: its item;
  account-wide choices: none. The engine relies on `loadItem` returning every line tagged with the item.
- **Derived state (W1)**: `DerivedState.engineState` is an opaque JSON string owned by the engine (book watermarks,
  pending late data, merch_next progress, open shorts with their sale's facts, running trades, item ties, items that
  wait for a sync writer); store it verbatim in `lots.json.gz`. `OpenLot.orderTime` was added (the source's order time).
- **Storage metadata on journal lines (W1)**: keys starting with `@` belong to the store and are stripped before
  decoding (the fixtures' `@arr` convention). `@a` = arrival (epoch ms), omitted when it equals the record's own time
  (`t`: `u`; `f`: `a1`; `m`: `a`; `x`: `cr`, else `a`; `xv`: `a`; `d`: `ma`; `pol`: `since`; `acct`/`grp`: `mt`; `sug`:
  `cr`; `h`: `cr`). `@i` = the line's item tags (`StoredRecord.items`), omitted when they equal the record's own item
  (`t`, `f`, `m`, `d` with `it`, `sug`). Readers that ignore `@` keys see the record exactly as §2 encodes it. A line
  that doesn't decode is kept verbatim (never dropped by sealing, backup or restore) and counted.
- **Arrival months (W1)**: a line lives in the journal file of the UTC month it arrived in. Converted v1 records arrive
  at their own time (`@a` = `u` for trades, `a1` for fills), so a converted account spreads over its real months and
  older months load lazily like live data. Positions (`StoredRecord.position`) are `monthOrdinal << 40 | offset` in
  the month's stream; sealing a month writes its bytes verbatim, so positions never change.
- **Extra flags written by W1** (all in `ex`, all optional):
  - `est: 1` on a `t` and its `f` converted from a v1 offer that filled more than one unit without the exact average
    (`pE`, never in a released 1.x): `sp` is the floored average times the quantity, an estimate (off by at most q-1 gp).
  - `v1stuck: 1` on a `t` the converter closed as `CANCELLED`: v1 kept it active although a later order used its slot.
  - `v1dup: "<tradeId>"` on a `t` (and `x: true`, excluded) imported from the GE history that duplicates an order the
    plugin had already tracked (same item, side, filled quantity and gp within 14 days, or an earlier import of the
    same order within an hour).
  - `unobs: 1` on a `t` closed at login because its slot showed another offer (it ended while logged out, unobserved).
  - A `t` with `f: 0` and slot: an order that ran with nothing filled at a logout, for the other PCs (storage.md, "The same order?", 4).
    It has no `f` lines. `CANCELLED` when it ended with nothing. The site takes it like any other.
  - `col: <time>` on an ended `t`: when its slot was seen without it, or with the next order and nothing filled. Written at the logout, for
    the last order of each slot. A whole order just like it at a later login is another one then (sync.md, "One order, two PCs"). It
    changes nothing else, and the site keeps it as it came.
- **Fill quality on re-imports (W1)**: units 1.x recorded after the cutover (rollback) become `legacy` fills with
  `a0` = the trade's last known update and `a1` = the v1 offer's time.
- **Answers to §19 for W1**:
  - `acct`: the latest record in `account.json` (`account`) and in the journal (history of names). `pol` and `d`: in
    the journal, delivered by `loadHot` whatever their month. `grp`: `accounts/profile.jsonl` (profile journal, one
    per game root). `sug`: engine-owned whole-file cache through `AccountStore.writeFile` (rebuildable, never synced).
  - The coalescing buffer survives a crash in `slots.json` (rewritten atomically on every observation): on start the
    journal's own fills (not a counter) say what is covered and the rest is journaled with its exact time range; the
    login slot snapshot then turns units filled while logged out into an `offline` fill `[last logout, login]`.
  - Sealing keeps every line verbatim, unknown kinds and unreadable lines included; there is no other compaction.
