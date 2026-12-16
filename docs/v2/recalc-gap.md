# Recalculation gap: 1.x all time vs 2.0 recalculate

Novitas (179,429 orders) shows **25,542,626,410** all time in 1.x. 2.0's "recalculate" gave **4,078,488,945**. This
page explains the difference with numbers, lists what was fixed, and gives what is left. Numbers come from the four
corpus accounts in `scratch/v2-poc/data/` (read-only copies). Only aggregates and item names appear here.

How to reproduce:

- `RECALC_GAP=1 RECALC_GAP_OUT=<file> ./gradlew test --tests '*RecalcGapReport*'` runs each account through the
  recalculating upgrade and replays its journal into one plain ledger. Per account it prints totals by kind, missing
  buys, the rule-by-rule chain below, and a per-item table. `GAP_ITEMS=<ids>` adds v1 and v2 recipe shapes for those
  items.
- `MigrationCorpusTest` pins the results.

## Summary

| account | v1 all time | 2.0 before | 2.0 after | after − v1 | missing-buy units before → after |
|---|---:|---:|---:|---:|---:|
| Novitas | 25,542,626,410 | 4,078,488,945 | **29,288,833,245** | +3,746,206,835 (+14.7%) | 2,625,123 → 2,625,249 |
| TakinaInoue | 1,621,772,465 | 1,370,357,799 | **1,615,119,202** | −6,653,263 (−0.4%) | 1,067,245 → 1,064,248 |
| A big flip | 594,710,597 | 569,257,088 | **596,996,323** | +2,285,726 (+0.4%) | 5,501,484 → 5,501,470 |
| Pak hem | 0 | 0 | **0** | 0 | 2,232,018,397 → 2,232,018,397 |

- **Before:** 9 recipe decisions were refused on Novitas, 10 on Takina and 1 on A big flip. 52 Novitas recipe
  transactions had an unknown cost.
- **After:** no decision is refused. One Novitas recipe has an unknown cost (below).
- **Keep past** (hybrid) still equals v1 exactly on every account.
- **Pak hem** has no completed flip in 1.x either: every sale in the file has no matching buy.

## Where the gap came from

The whole Novitas gap was the import of 1.x recipe flips:

| part | v1 | 2.0 before | difference |
|---|---:|---:|---:|
| recipe flips | +5,008,320,094 | −20,168,997,330 | **−25,177,317,424** |
| plain flips (v1 "items") | +20,534,306,316 | +24,247,486,275 | +3,713,179,959 |
| all time | 25,542,626,410 | 4,078,488,945 | −21,464,137,465 |

1.x records each recipe flip as-is. A flip names, for every input and output item, the offers it consumed and how many
units from each. The old import kept only the item counts. Each sale became a recipe decision whose ingredient nodes
named no lots, so the engine took **the oldest open lots of each ingredient, causal to the sale**. That went wrong in
three ways:

1. **Wrong (older, dearer) lots.** Old lots cost more, and plain sales of the same items had already matched them.
2. **No lot at all** when v1 used a buy placed after the sale. That gave an unknown cost, or a refused decision.
3. **Competition between recipes and flips** for the same units. Plain flips and recipe ingredients pulled the same
   lots in a different order than v1.

### Torva, item by item

The three Torva pieces are repaired from a damaged piece plus Bandosian components (or coins). Before the fix, their
recipe part went from v1's +2.03B to −26.8B:

| item | v1 recipe | 2.0 recipe before | 2.0 recipe after |
|---|---:|---:|---:|
| Torva platebody | 814,681,722 | −11,457,159,760 | 807,631,953 |
| Torva platelegs | 644,388,932 | −9,769,751,696 | 644,388,932 |
| Torva full helm | 569,544,831 | −5,599,926,553 | 569,544,831 |

Take "Torva platebody (damaged) ×1 + Bandosian components ×2 → Torva platebody ×1", the most common shape:

- **v1:** 217 flips, cost 80.46B, profit +623.7M.
- **Before:** 197 decisions in that shape cost 79.24B for 74.04B of proceeds, a loss of −5.97B. Per sale, the lots
  FIFO picked cost about 32M more than the ones v1 recorded. The oldest damaged pieces and components date from the
  release months, when they cost far more.
- **Before, the other 20 sales:** they had lost a component (no lot was left when they sold), so they showed up in
  other shapes. Some of those had no lot at all and an unknown cost: 6 decisions at cost 0.
- **After:** every shape matches v1 flip for flip, cost and profit. The one exception is a single platebody sale with
  an unknown cost (−7,049,769 against v1). 1.x consumed 3 units of one offer in two flips; the second time no lot is
  left.

### The other top items

The table compares v1 with the recalculated account after the fix, per item. "v1 items" is the 1.x header's
list-order matching of the units recipes didn't consume.

| item | v1 items | v1 recipe | 2.0 flips | 2.0 recipe | missing units | why the flips differ |
|---|---:|---:|---:|---:|---:|---|
| Elysian spirit shield | −4,207,697,691 | 880,296,835 | 239,390,603 | 880,296,835 | 634 | v1 pairs early sales with buys made years later at higher prices; 2.0 leaves out the 634 units sold before any buy (+829.5M) and pairs the rest causally (+3.62B) |
| Arcane spirit shield | −1,884,983,198 | 270,469,616 | 517,042,615 | 270,469,616 | 982 | same pattern (+757.0M missing, +1.65B pairing) |
| Webweaver bow (u) | 1,653,979,779 | 324,295,100 | 53,425,771 | 324,295,100 | 2,244 | the reverse: v1 credits 2,244 units sold before their buy with a profit (−1.30B when left out) |
| Torva platebody | 2,086,178,653 | 814,681,722 | 1,480,488,402 | 807,631,953 | 3 | causal FIFO pairs differently (−614M) |
| Torva platelegs | 1,671,715,942 | 644,388,932 | 1,346,391,266 | 644,388,932 | 6 | causal pairing (−329M) |
| Bandosian components | 293,137,777 | 0 | −9,427,802 | 0 | 104 | v1 credits 104 units sold before their buy (−262.5M) |
| Venator bow (uncharged) | −234,450,256 | 78,506,312 | 61,836,079 | 78,506,312 | 820 | units sold before any buy lost money in v1's pairing (+128.9M) |

Every recipe total now equals v1's except Torva platebody (above). The remaining differences are in plain flips and
come from the two rules in the next section.

## Decomposition

Each step changes one rule, starting from the 1.x header ("items" part), and the recipe part comes on top:

- **S0** is v1's list-order matching: the first N bought against the first N sold, N = min(bought, sold), with
  recipe-consumed units removed.
- **S1** does the same matching in time order.
- **S2** is causal FIFO: buys are usable from when they were placed, and sales are matched at their last update. Its
  effect is split into units left out (sold with no buy before them) and re-pairing.
- **S3** applies the per-fill tax (`Tax.fillTax`).
- **S4** runs causal FIFO on the converted fills: duplicates, estimates and GE imports as the converter keeps them.
- **engine** is the engine's flip transactions.

| part | Novitas | TakinaInoue | A big flip |
|---|---:|---:|---:|
| recipe flips (2.0 recipe − v1 recipe) | −7,049,769 | −2,064,914 | +383,848 |
| set / ornament / repair conversions | inside recipe flips (1.x records them as recipe flips) | inside | inside |
| missing buys: units sold before any buy, left out | +119,288,989 | −5,976,770 | −61,961,097 |
| per-fill tax vs v1 tax (S2 → S3) | 0 | 0 | 0 |
| FIFO vs v1 matching: causal re-pairing (S1 → S2, net of the line above) | +3,633,970,409 | +1,388,421 | +30,584,537 |
| list order vs time order (S0 → S1) | 0 | 0 | 0 |
| other: converter (S3 → S4) | −2,794 | 0 | +33,662,286 |
| other: engine vs plain FIFO on fills | 0 | 0 | −383,848 |
| **total (after − v1)** | **+3,746,206,835** | **−6,653,263** | **+2,285,726** |

Notes:

- **Recipe flips.**
  - *Novitas:* one platebody sale. 1.x consumed 3 units of one offer twice; the second flip finds no lot, so its cost is
    unknown.
  - *Takina:* 10 orders were consumed twice by 1.x, once as a GE-history import and once as the tracked order. On the
    second use, the 4,776 units its refs no longer hold come from FIFO lots (`explicitShort`).
  - *A big flip:* +383,848 moves between flips and recipes, with the opposite sign on the engine line. A set broken into
    pieces gives its other pieces co-product lots weighted by v1's proceeds, while 1.x splits per piece sold.
- **Tax.** v1's post-tax prices already equal the per-fill tax on every corpus account.
- **Converter on A big flip.**
  - +33.66M: three GE-history imports repeat orders the plugin tracked (`v1dup`). 1.x counts both copies; 2.0 keeps the
    tracked order (Elder maul +22.9M, Toxic blowpipe (empty) +10.7M).
  - Novitas −2,794 gp is rounding in converted totals.
- **Re-pairing.** This is where 1.x and 2.0 differ by design. 1.x pairs the first N sold with the first N bought
  whatever their times, so a 2021 sale can be paid by a 2024 buy. 2.0 only lets a sale take units bought before it.
  On Novitas, prices of the big items rose over the years, so v1's pairing turned early sales into losses against
  later, dearer buys: Elysian spirit shield −4.21B in v1, +0.24B in 2.0.

## Import fixes

Each recalculated 1.x recipe flip becomes recipe decisions with the same inputs, outputs, quantities and times. The
units v1 consumed go through `V1Baseline.ConsumptionCursor`, the same placement the 1.x header uses.

| case | handling | test |
|---|---|---|
| ingredients | one leaf per buy the flip consumed, holding exactly the units v1 took from it (the decision's `refs`). The engine takes only those units ([records.md §6.3](records.md#63-recipe-trees), explicit-lot leaves) | `RecipeImportTest.aRecipeUsesTheBuysV1Recorded`, `decisionsNameTheExactBuys`, `ExplicitLotsTest` |
| several flips on one buy, the rest flipped | each recipe takes its own units; the rest stays a plain lot | `flipsSharingABuyTakeOnlyTheirUnits` |
| partial / merged offers, a flip sold in several offers | one decision per output sale. Ingredients and coin cost are shared by units with conserving shares | `aFlipSoldInSeveralOffers` |
| duplicate ids: a consumed GE-history import that repeats a tracked order | points at the tracked order (`redirectedImports`: Novitas 1, Takina 8, A big flip 0) | `aRecipeOnAGeHistoryImportUsesTheTrackedOrder` |
| units consumed twice by 1.x | the first decision gets them; the second takes FIFO lots and counts `explicitShort` | `ExplicitLotsTest.aRefConsumedTwiceFallsBackToFifo` |
| ingredients bought after the sale (1.x doesn't check time) | the decision arrives with its last ingredient, capped at the 1.x file's last save | `ingredientsBoughtAfterTheSale` |
| sets and dismantles (several output items) | one decision on the main sale, with the other pieces as co-products weighted by their v1 proceeds. Filed under every piece's item, so per-item rebuilds see it | `aSetTakenApartFilesItsCoProducts` |
| item id changes, deleted or excluded trades | a consumed offer that isn't a usable buy of that item becomes a FIFO leaf (`recipeFifoUnits`: 0 on the corpus) | build summary |
| made / produced items not sold | an output part without a usable sale makes no decision (`recipeOutputsDropped`: Takina 3) | build summary |
| an ingredient of the product's own item | dropped from the tree, which may not contain cycles (`recipeCycleUnits`: 0 on the corpus) | build summary |

Each upgrade's `account.json` records these counters under `migration.build`.

## Catalog fixes

These are in [recipes.md §4](recipes.md#4-builder). Restoring the sigils doesn't change the recalculated numbers: the
import uses 1.x's own flips, not the catalog.

- **Sigils restored.** "Creating Arcane sigil" (Arcane spirit shield → Arcane sigil) is real: Abbot Langley removes
  the sigil and destroys the blessed spirit shield. Version 2 had dropped it as reversed. Catalog version 3 has the
  Arcane, Elysian and Spectral ones in that direction, and the alias is gone.
- **Builder rules.**
  - An alias naming an id that is in the catalog is an error.
  - An alias whose id is back in the catalog may go.
  - Direction warnings (the take-apart check) skip curated recipes.
- **What's left.** No direction warnings remain and the drop list is empty. The 35 upstream rows the builder skips
  have no tradeable component or have the same item on both sides.
- **Not yet published.** The remote catalog (cache-mapping `src/recipes/catalog.json`) still needs version 3.

## What 2.0 still does differently

These differences are by design, and they explain the +3.75B on Novitas:

- Sales without a buy before them are **missing buys**. They are left out of profit and listed in Unresolved.
- Matching is **causal FIFO**. 1.x pairs in list order regardless of time.
- 1.x counts a GE-history import and the tracked order it repeats **twice**. 2.0 counts it once.
- A set's other pieces are costed by **co-product weight**, not per piece sold.

Large accounts (2,000+ orders) whose recalculation stays within 10% of 1.x now upgrade silently: TakinaInoue
(−0.4%) no longer opens the setup window. Novitas (+14.7%) still opens it, as before.
