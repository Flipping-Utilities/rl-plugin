# Recipes in 2.0 (W8)

The recipe catalog: what a recipe is, how ids stay stable, how the catalog is built, shipped, refreshed and migrated.
Code: `com.flippingutilities.v2.recipes`, builder and published catalog:
[Flipping-Utilities/osrs-datasets](https://github.com/Flipping-Utilities/osrs-datasets), precision report:
[recipe-detector-eval.md](recipe-detector-eval.md).

## 1. Model

A recipe turns N items into N items (`CatalogRecipe`):

```jsonc
{"id": "r:1734.1745>1135", "name": "Making Green d'hide body", "family": "make",
 "in":  [{"id": 1745, "q": 3}, {"id": 1734, "q": 0.2}],     // thread: 1 per 5 uses (#35)
 "out": [{"id": 1135, "q": 1}]}
```

| field | meaning |
|---|---|
| `id` | stable id ([§2](#2-ids)) |
| `name`, `family` | display; family is one of `decant`, `potion`, `make`, `set`, `dismantle`, `repair`, `torva`, `sigil`, `rune`, `custom` |
| `in`, `out` | components `{id, q, byproduct?}`. `q` is an exact rational (`Qty`): a JSON number when the decimal terminates (`0.2`, `1.5`), else a string `"2/3"` (#78) |
| `byproduct` | outputs only: produced alongside the main output, amount not fixed by the recipe (fish offcuts, #70). Never an input, never the only output; optional when matching amounts |
| `flexible` | the amounts vary per craft (Aether runes, #61; upstream recipes seen with several ratios). Matching only requires each item to be present |
| `note` | shown to the user (e.g. "Amounts vary; also seen: ...") |
| `legacy` | 1.x recipe keys this recipe replaced (quantity fixes), for looking up old recipe flips |

- **Coins** (995) are an ordinary component on either side: an input (sigil attunement fees, Abbot Langley's 1.5M) or an
  output (alching, #80). `RecipeFlip` counts coins in as expense and coins out as revenue.
- **Fractional** amounts are exact; the integer view used by the 1.x screens multiplies every amount by the LCM of the
  denominators (`integerMultiplier`), so thread 0.2 becomes "5 bodies need 1 thread".
- **Matching amounts** (`RecipeConsumption.fits`): integer recipes need the same whole number of batches for every
  non-coin, non-by-product item; fractional recipes need the per-item batch intervals `((a−1)/q, (a+1)/q)` to overlap
  (the game rounds); flexible recipes need every item > 0.

### Chains

`RecipeChains` composes recipes into one flat recipe, e.g. a Torva platebody from damaged + Bandos chestplate, or an
Elysian spirit shield from a spirit shield. `flatten(rootId, choices, wholeRuns)`:

- `choices` maps an intermediate item to the recipe id that makes it; unspecified items stay leaves.
- Demand propagates as exact `Qty`; with `wholeRuns` each intermediate is crafted in whole batches and the surplus
  becomes a by-product output.
- **Cycle protection**: an item already on the current path, a choice that consumes a root output, or depth > 8 is
  rejected (`ChainException`), never looped.
- Result id: `chain:<rootId>|<item>=<recipeId>,...` (choices sorted), so the same tree always has the same id.

The common chains are also **curated as flat recipes** in the catalog (Torva from Bandos pieces, sigil shields from a
spirit shield, potions from the herb), so the detector and the 1.x screens see them without building trees.

## 2. Ids

| prefix | example | rule |
|---|---|---|
| `r:` | `r:1734.1745>1135` | catalog recipe: sorted distinct input item ids `>` sorted distinct output ids, joined with `.` |
| `c:` | `c:3fa94c01d2` | custom recipe: 10 hex chars, random for new ones, `sha1(v1Key + "#" + name)` for migrated 1.x recipes (stable across re-migration) |
| `chain:` | `chain:r:...>26384\|26394=r:...` | flattened tree ([§1](#chains)) |

- Ids come from **item sets, not quantities**: fixing an amount (thread 1 → 0.2) keeps the id. Two recipes with the same
  item sets but different ratios cannot coexist; the builder keeps one (curated wins, then the smallest proportional
  variant, then the first, marked `flexible` with a note).
- A removed or renamed id must get an **alias** (`aliases: {"old": "new" | null}`); aliases are permanent and resolved
  with loop protection (`RecipeCatalog.resolve`). The builder refuses to drop ids without one (`--allow-removals`).
- **Legacy 1.x keys** (`id:qty,...|id:qty`) keep working: `RecipeHandler.findRecipeByKey` resolves the current key or a
  recipe's `legacy` key. An old key keeps its **old quantities** (so stored recipe flips keep their meaning) with the
  fixed recipe's name; new flips use the fixed key, so they land in a new group.

### In records

`docs/v2/records.md` (M1, frozen) has no recipe id field yet: a `recipe` transaction stores the tree (`tree`, item ids
and units) and its legs. W8 proposes, for the engine workstream to add in a later schema version:

- transaction `rid`: the recipe id (`r:`, `c:` or `chain:`), and `cv`: the catalog version it was resolved against;
- tree node `r`: the recipe id chosen for that node (the chain choice), so expand/collapse and re-matching replay.

The legs stay the source of truth for amounts; `rid` + `cv` only say which recipe the user meant.

## 3. Catalog file

`src/main/resources/com/flippingutilities/v2/recipes/catalog.json`, one recipe per line (diff-friendly, LF):

```jsonc
{"format": 1, "game": "osrs", "version": 1, "builtAt": "...", "hash": "4ff2d9bdd597d448",
 "sources": ["osrs-datasets/recipes.json@e67b7e884a55", ...], "counts": {"decant": 718, ...},
 "aliases": {}, "potions": [{"name": "Prayer potion", "doses": [{"id": 143, "dose": 1}, ...]}],
 "recipes": [ ... ]}
```

- `format` changes only for incompatible changes; the plugin rejects formats it does not know.
- `version` is an integer bumped by the builder whenever the content `hash` changes. The plugin never replaces its
  compiled-in catalog with a lower version.
- `potions` lists dose groups (decanting, dose-aware detection).
- `RecipeCatalog.parse` checks the format, game and version (a mismatch fails the file), then each entry on its own
  (review M23): per-recipe problems, duplicate ids, and bounds (quantities ≤ 1M units / 10B coins, denominators ≤ 10,000,
  a whole batch ≤ 1M units of any input, ≤ 32 components a side, item ids < 2^20). A bad recipe or potion group (doses
  1..16, at least two, no item or dose twice, no item in two groups) is dropped and listed in `getProblems()`; the rest
  stays usable. A file with no valid recipe fails. A downloaded catalog never replaces one with a higher version.

**In memory** the recipes are packed into number arrays (`PackedRecipes`, 0.4 MB with the lookups), and `CatalogReader`
fills them straight from the file, one recipe at a time. The `CatalogRecipe`s that `RecipeCatalog` hands out are made when
asked for (the last 64 items' are remembered for the detectors), so compare them with `equals`, and don't keep the whole
list. A new field on `CatalogRecipe` must be added to both classes; `PackedRecipesTest` compares every recipe and lookup
with a plain Gson read of the file. The recipe flip screens' 1.x views are made on demand too (`RecipeHandler`).

## 4. Builder

The catalog is built and published in **[Flipping-Utilities/osrs-datasets](https://github.com/Flipping-Utilities/osrs-datasets)**,
next to the upstream `recipes.json` / `potions.json` it reads: `build_catalog.py` (Python stdlib), `curated.json`, the
built `catalog.json` at the repo root, and a CI check (`build_catalog.py --check` plus builder tests) that fails when
the committed `catalog.json` is stale. Its README covers refreshing the upstream data, editing `curated.json`,
rebuilding and publishing. `sources` lists the git blob ids of the three inputs (a commit sha can't be used: the
catalog is committed together with them).

Fixes applied to the upstream data:

| issue | fix |
|---|---|
| #35 | thread counts 1/5 per craft |
| #61 | Aether rune is curated as flexible (`rune` family) |
| #27 | new curated recipe: Accursed sceptre (au) from Thammaron's sceptre (u) + Skull of Vet'ion |
| #43 | potions from the unfinished potion and from the herb (3- and 4-dose, with vials), generated for every potion |
| #70 | fish-offcut recipes mark the other outputs as by-products |
| #80 | coins allowed on both sides |
| — | elemental runes dropped only from spell recipes (1.x dropped them everywhere); zero-quantity components dropped; untradeable ingredients (crystal dust, snake weed) left out |

Generated families: decants for every ordered dose pair (LCM amounts), potion chains, divine potions. Curated:
Torva repairs and flattened Torva-from-Bandos recipes, sigil shields and their spirit-shield chains (incl. Abbot
Langley's coin variants), Aether runes, the Accursed sceptre, Sanfew serum.

Builder checks:

- **Ids are never removed silently**: an id of the committed catalog that disappears needs an alias in `curated.json`,
  or the build fails (`--allow-removals` overrides).
- **Aliases are permanent** (an old id keeps resolving), except an alias whose id is back in the catalog: it resolves by
  itself and the alias goes. An alias naming an id that is in the catalog is an error.
- **Direction warnings** flag an upstream take-apart (`dismantle`/`set`, one input) that looks reversed: some recipe
  assembles the input from the outputs plus items the take-apart doesn't give back. Each must be checked by hand and
  either kept or listed in `drop`. Curated recipes were checked and are never flagged. With catalog version 3 there are
  none left and `drop` is empty.
- The sigils: Abbot Langley takes a sigil off its blessed spirit shield, and the shield is destroyed. "Creating
  Arcane/Elysian/Spectral sigil" (spirit shield → sigil, `dismantle`) are curated in that direction. Version 2 had dropped
  the upstream Arcane one as reversed and aliased its id; version 3 restores it (1.x flips of it import as they are, see
  [recalc-gap.md](recalc-gap.md)).
- Upstream rows with no tradeable component left, or with an item on both sides, are skipped and listed (35 at
  catalog version 3; none is a GE recipe).

Updating: change the data in osrs-datasets, rebuild, open a PR there (CI checks it), merge to `master` (that publishes
it, [§5](#5-loading-and-publishing)). For the next plugin release, refresh the compiled-in copy here
([§5](#5-loading-and-publishing)) and run `./gradlew test` (golden tests per family).

## 5. Loading and publishing

1. **Compiled-in** (first run, offline): `RecipeCatalogService.loadBundled`, resource
   `src/main/resources/com/flippingutilities/v2/recipes/catalog.json`, a byte-for-byte copy of the published file.
2. **Remote**: `https://raw.githubusercontent.com/Flipping-Utilities/osrs-datasets/master/catalog.json` (GitHub raw,
   `Cache-Control: max-age=300`). Public data in a public repository: no osrs.cloud account, no consent gate
   (`OsrsCloudAccess` stays for real osrs.cloud requests). Disclosed in the README (Plugin Hub third-party rule).
   - Checked at startup, at most once per 6 h (counted from the last fetch, persisted), with the plugin's OkHttp client
     and User-Agent (`FlippingUtilities - discord.gg/flipping`).
   - Conditional with `If-None-Match`. GitHub raw answers gzip requests (OkHttp always asks for gzip) with a weak ETag
     (`W/"<sha256>"`) and honours it: an unchanged file is a `304` (checked live, 2026-12-16). A cache older than the
     compiled-in catalog (after a plugin update) is re-downloaded in full.
   - Cached in the plugin directory: `recipe-catalog.special.json` + `recipe-catalog.meta.special.json` (etag, version,
     fetchedAt), written atomically. Max 8 MB. The next session starts from the cached copy when it is newer than the
     compiled-in one, without a request.
   - Any error (network, status, parse, validation, lower version) keeps the current catalog.
3. Listeners (`RecipeHandler.setCatalog`) rebuild the lookups when the catalog changes.

Publishing a new catalog: merge it to osrs-datasets `master`; plugins pick it up within about 6 h. Before a plugin
release, `./gradlew refreshRecipeCatalog` (optionally `-PcatalogRef=<branch|tag|commit>`) downloads the published file
into the resources and refuses a non-catalog or a lower version; commit it. The task is not part of the build: the
Plugin Hub builds offline from the committed file. A content change in osrs-datasets always bumps `version`, so a
downloaded catalog replaces the compiled-in one only when it is newer.

## 6. Custom recipes

- Owned by `v2.recipes.RecipeService`, stored in the profile options (`accountwide.json`, edited as a JSON tree by
  `v2.settings.ProfileOptions`, so fields it doesn't know survive): v2 form in `customRecipes`, with a **v1 mirror** in
  `localRecipes` (integer view) so a rollback to 1.x keeps them. A save that changes nothing doesn't rewrite the file;
  another client's recipes are picked up when the file changes (`reloadIfChanged`). Both lists are written in one
  change (`ProfileOptions.putAll`).
- **A released 1.x client rewrites accountwide.json from its own fields**, dropping `customRecipes` (and 2.0's
  `shouldAddV2Options`, the insta notice keys and the options' `keyCode`/`modifiers`). `ProfileOptions` keeps them:
  a 1.x save taken in while 2.0 runs keeps this client's values and writes them back; at the next start they come
  back from `profile-options.special.json` (2.0's copy of its keys and the options, written with every save; 1.x
  never touches a `.special.json`). Recipes a 1.x client added to `localRecipes` are taken in; a recipe it deleted or
  renamed there is not mirrored back (the 2.0 list is the source of truth).
- **A recipe removed or edited in 2.0 stays that way** while a 1.x client that read the old one is still open: its next save
  has the old recipe again. `removedRecipes` (also only 2.0's, the last 200) holds the 1.x keys of what was removed or
  edited away; those entries aren't taken in and the mirror is written again without them. Making the same recipe again in
  2.0 clears its key. Making it again in 1.x, with the same name, doesn't: 2.0 can't tell that from the stale save.
- An unreadable accountwide.json is copied to `accountwide.corrupt-<ms>.backup.json` before 2.0 first writes it.
- `RecipeService` also holds the catalog (`catalog()`, updated by `RecipeCatalogService` listeners); the ledger's
  recipe lookups (`CatalogRecipes` in `V2Integration`), Unresolved and the 1.x `RecipeHandler` all read it.
- Migration (`V1Recipes.migrate`) runs on load: every 1.x local recipe not already represented (same key + name) gets a
  `c:` id derived from its key and name, family `custom`.
- 2.0 editor: About › "Custom recipes…" (`v2.ui.recipes.CustomRecipesScreen`, source `RecipeEditor`). A name,
  inputs and outputs with amounts as text (whole, decimal or a fraction: `3`, `0.2`, `2/3`), the *Amounts vary*
  (flexible) flag, and an item search (the sidebar's `ItemCatalog`: tradeable items) adding a line as an input or an
  output. An edited recipe keeps its id, so transactions made with it still point at it. Save and Remove show a toast
  with Undo. `RecipeEditor.problem` gives one short reason a draft can't be saved (no name, no input or output, a bad
  amount, the same item on both sides, or the recipe's own `problems()`).
- Classic editor (until WP5 removes it): item search covers **every item** (#69: exact name, prefix, word prefix, then
  contains; tradeable first; ids with `4151` / `id:4151`; noted and untradeable items on request), fractional amounts,
  by-product outputs and the *Amounts vary* (flexible) flag. The 2.0 editor has no by-product toggle and searches
  tradeable items only.
