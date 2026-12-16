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
