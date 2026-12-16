# Recipe detector precision, 1.x recipes vs the v2 catalog

Catalog v1 (4ff2d9bdd597d448), 3371 recipes. Corpus: the 4 PoC files.

## A. Labeled: sales linked to recorded recipe flips

| recipes | labeled sales | detector fired (recall) | strict precision | lenient precision |
|---|---|---|---|---|
| 1.x (osrs-datasets) | 5,140 | 5,015 (97.6%) | 98.2% | 99.2% |
| 2.0 (catalog v1) | 5,140 | 5,018 (97.6%) | 98.3% | 98.5% |
| 1.x (osrs-datasets), best coverage | 5,140 | 5,015 (97.6%) | 98.2% | 99.1% |
| 2.0 (catalog v1), best coverage | 5,140 | 5,018 (97.6%) | 97.4% | 99.7% |

## B. Unlabeled: unknown or old-basis sales

| recipes | candidates | sale value |
|---|---|---|
| 1.x (osrs-datasets) | 7,434 | 729.30B |
| 2.0 (catalog v1) | 7,506 | 745.36B |
| 1.x (osrs-datasets), best coverage | 7,434 | 729.30B |
| 2.0 (catalog v1), best coverage | 7,506 | 745.36B |

Candidates only the v2 catalog finds: 72 (16.06B); only 1.x finds: 0 (0).

Top v2-only candidate recipes by sale value:

- Making Elysian spirit shield from a spirit shield: 13.06B
- Making Arcane spirit shield from a spirit shield: 2.77B
- Making Saradomin brew(4) from the unfinished potion: 113.08M
- Making Super restore(4) from the unfinished potion: 74.68M
- Making Accursed sceptre (au) from Thammaron's sceptre (u): 27.68M
- Making Super energy(4) from the herb: 1.75M
- Making Divine ranging potion(4): 165.03K
- Making Compost potion(4) from the unfinished potion: 3.57K
- Making Compost potion(4) from the herb: 891

Per-sale samples are real trades: run with `--samples` locally, never commit them.

## Reading the numbers

- **Precision target (>= 85%) holds** on both measures, for both catalogs and both selection rules.
- **Labeled, first match** (the analysis rule: the first recipe making the item whose inputs were bought): the v2
  catalog loses 0.7 points of lenient precision. The misses are almost all Torva piece sales that users recorded as
  repairs (`damaged piece + bandosian components -> piece`); the detector names "Making Torva full helm+Torva
  platebody+Torva platelegs" (breaking the set) instead, because that recipe now sorts first. 1.x had the same misses,
  fewer of them.
- **Labeled, best coverage** (pick the recipe whose bought inputs are closest to the amounts it needs, then the one
  with the most inputs): lenient precision goes to 99.7% for v2. Strict drops to 97.4% because decant-vs-chain and
  similar near-ties now pick a recipe with the same output and some shared inputs but not exactly the recorded set.
  The detector workstream should use this rule; the catalog is not the bottleneck.
- **Unlabeled**: v2 adds 72 candidates (16.06B) and loses none. Hand inspection of the 40-candidate local sample
  (run with `--samples`): every one is consistent with its recipe (the spirit-shield sigil chains, potions from the
  unfinished potion, Accursed sceptre (au) from the (u), divine potions) except about 5 small Compost potion(4)
  singles, which are doubtful (a few thousand gp in total). That is about 87.5% by count and over 99.9% by value.
