# W3 migration and runtime integration

Status: in progress (branch `v2/w3-integration`). This page grows with the stream.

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
