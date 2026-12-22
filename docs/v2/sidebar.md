# 2.0 sidebar (W5)

The side panel behind the Flipping Utilities nav button. It replaces the 1.x tabs with two tabs, **Trade** and
**Profit**, plus drill-in pages. "Classic sidebar" in the plugin settings switches back to the 1.x panel at any time.

Renders of every screen at 225 and 242 px are in [`renders/w5/`](renders/w5/). Regenerate them with
`./gradlew renderSidebar`, which uses the sample data and needs no client or network.

## Screens

| Screen | Class | Mockup |
|---|---|---|
| Shell: account row, profile, search / GE chip, tabs, toast | `SidebarPanel` | 07 |
| Trade tab: session strip, 8 slots, watchlist | `TradeTab` | 07-A |
| What's new card and migration banner | `FirstRunCards` | 07-D |
| Profit tab: tiles, periods, summary, bars, items / recipes | `ProfitTab` | 07-B, 09-A |
| Holdings | `HoldingsScreen` | 09-B/C |
| Unresolved list and detail | `UnresolvedScreen`, `UnresolvedDetailScreen` | 09-D/E/F |
| Item page | `ItemScreen` | 07-C |
| Change pairing | `SwapScreen` | 02-A |
| Search results | `SearchScreen` | 07 (#54) |
| About: community links, classic switch, slot shapes | `AboutScreen` | B5 |
| Offer setup hotkeys (About › "Offer setup hotkeys…") | `offer.OfferSetupScreen` | 1.x offer editor |
| Custom recipes (About › "Custom recipes…") | `recipes.CustomRecipesScreen` | 1.x recipe editor |
| GE history: untracked trades (opens with the in-game GE history) | `geimport.GeImportScreen` | 1.x GE history panel |

## Seams

Screens only see the view-model interfaces in `com.flippingutilities.v2.ui.model`, bundled in `SidebarSources`.
Two implementations exist:

- `v2.ui.sample.SampleSidebarData` (test sources): the mockup data, with working edits and undo. It drives the renders
  and tests (`SampleSurfaces` adds the ported screens' sources).
- `v2.runtime.LedgerSidebarSource` (2.0 only, since the 1.x retirement): the running ledger (`V2Runtime`) plus a
  `LiveSnapshotProvider`. It is the plugin's `LiveSource`, `LedgerSource`, `SidebarActions` and `MigrationSource`;
  W4's `UnresolvedWiring` wraps the ledger and the actions. Accounts not upgraded yet show empty numbers. The 1.x
  adapter `v2.ui.v1.V1SidebarSource` is no longer wired (WP5 deletes it).

| Interface | What it serves | Plugin source |
|---|---|---|
| `LiveSource.trade` | Session strip, slots, watchlist | `LedgerSidebarSource`: slots and session from the injected `LiveSnapshotProvider` (WP2's `LedgerLiveProvider`, keyed by account hash, through `LiveLoop.snapshots()` so a game switch's new provider is followed), today's profit from the ledger totals, watchlist = the 8 most recently traded items + stars |
| `LedgerSource` | Accounts, period profit, holdings, item History, search | `LedgerSidebarSource` over the ledger snapshot and `AccountStore` scans |
| `UnresolvedSource` | Unresolved groups, detail, preview | `UnresolvedWiring` (W4) |
| `MigrationSource` | What's new, migration banner, confirm | `LedgerSidebarSource` (runtime statuses) |
| `SidebarActions` | Edits: each returns a toast and an undo | `LedgerSidebarSource` (+ W4's resolve actions): hide history before…, star, reset session (the logged-in account's GE tracker, `V2Integration.resetSession`; undo restores the previous start and counted time while it is still logged in) |
| `OfferSetupSource` | Offer setup hotkeys | `v2.settings.ProfileOfferSetup` over `ProfileOptions.options` (accountwide.json); undo restores the previous list |
| `RecipeEditorSource` | Custom recipes | `v2.recipes.RecipeEditor` over `RecipeService` |
| `GeImportSource` | GE history untracked trades | `v2.runtime.GeHistoryImporter` |

A source left at its `NONE` default hides its About entry (`available()`).

**Sessions.** The sidebar and the in-game HUD show one session: the logged-in account's comes from the live snapshot
(the GE tracker's `session.json` start, `SessionTotals.startMs`), and it is also the "Session" period of All while
someone is logged in. Another account alone uses its saved `session.json` start; All with nobody logged in uses the
latest saved start (the last session played). Only the logged-in account's session can be reset (another account's
file is written by the client playing it); its undo fails with "Log in on that account to undo" after a logout.

### Data the sources share (WP3)

- **`AccountDirectory`** (`v2.runtime`): the accounts 2.0 knows, from the runtime statuses (upgraded, converting,
  waiting for their login with the note "Sets up at its next login"), the logged-in one first. It replaces the 1.x
  `AccountData` lookups: account names in the sidebar, Unresolved and the Data screen (`LedgerDataModel`: CSV through
  `V2Runtime.exportCsv`, delete through `V2Runtime.deleteAccount`, migration rows from the statuses).
- **`ItemNames`** (`v2.runtime`): item names from RuneLite's tradeable item list, then the client thread for the rest,
  cached; any thread.
- **Stars** are per account, in `accounts/stars.json` (`v2.storage.StarStore`, wired by `v2.runtime.Stars`): item, its
  name and its GE search code ("1" by default; typing it in the GE search lists the logged-in account's stars under it).
  An account's 1.x favourites are read from its 1.x file once (`V1Favourites`). Every edit reads, changes and replaces the
  file under a lock, so clients on one profile never write over each other's stars; others show within 10 seconds.
  Starring with All selected stars the item on every account.
- **GE history import.** When the in-game GE history opens with the 2.0 sidebar shown, its entries are captured on the
  client thread (`SidebarV2.showGeHistory`) and the screen opens. Each entry is matched against the account's recent
  finished trades as a multiset (`GeHistoryDedup`: item, side, quantity, price each); the ticked untracked ones are
  written with `V2Runtime.importTrades(hash, trades)` (source `import`, a COMPLETE trade + one OFFLINE fill each,
  journaled on the ledger thread, ids deduped). The match is run again right before writing, and a tab's entries keep
  their ids, so a double click adds nothing. The classic sidebar keeps its 1.x panel.

Actions the source doesn't support are hidden, not greyed out (`SidebarActions.supports`). Today that covers Move
to…, Mark as gone, Unresolved ✓/✕ and choices, and Change pairing. They appear once W2/W4 supply a source that
supports them.

### For W2 (ledger)

Implement `LedgerSource` and `SidebarActions` over the journals:

- `profit` reads period totals from the index; `holdings` reads lots grouped by pool (`Pool` FLIP / MERCH / PERSONAL
  map to `MoveTarget` FLIP / INVEST / KEPT; USED is "Used up").
- `item` returns one page of the item's transactions, newest first (`ItemQuery.PAGE_SIZE` = 20). It sets
  `HistoryEntry.swappable` on sales that can change pairing and attaches an `InlineFix` to missing-buy rows.
- Every action writes one decision and returns `ActionResult.done(message, undo)`. The undo reverts that decision.
  `previewMove` and `previewSwap` must not write anything.
- `version` (in `SidebarSources`) must be O(1): a journal generation counter is ideal.

### For W3 (migration)

Implement `MigrationSource`. `firstRun` returns the What's new flag and the banner (`v1AllTime` and `v2AllTime`, and
`large` when "Review…" should open the wizard instead of the item list). `confirm` ends dual-write for the scoped
accounts. Until it's confirmed, the banner note says the old file keeps being updated.

### For W4 (Unresolved)

Implement `UnresolvedSource` (`unresolved`, `detail`, `preview`) and the RESOLVE actions (`acceptGuess`, `dismiss`,
`acceptAllSure`, `applyChoice`). Confidence uses `v2.model.Confidence`. `UnresolvedSnapshot.newCount` drives the red
dot on the Profit tab.

Done in W4 (`v2.ui.unresolved.UnresolvedSidebar`, see [w4-unresolved.md](w4-unresolved.md)). It also added default
methods: `UnresolvedSource.older/resolved/rule/markSeen` and `SidebarActions.applyChoice(…, alsoPast)`, `answerOlder`,
`undoResolved`, with two screens (`UnresolvedOlderScreen`, `UnresolvedResolvedScreen`). Wrap the ledger source and the
actions with `sidebar.ledger(…)` / `sidebar.actions(…)` to get the Profit tile counts and History inline fixes.

### For W11 (live)

The v1 adapter already maps `LiveSnapshot` onto `TradeSnapshot`:

- `SlotView.state(now, idleMs)` gives the state shape;
- `SessionTotals` gives session profit and gp/h;
- `Position` gives held, break-even and if-sold-now;
- `LimitInfo` gives `5/8 · resets 2h14`;
- `MarketPrices` gives the margin after tax and the 24h volume.

`LiveLoop.idleMs()` was made public for this. Once W2 lands, `LiveSource` can move to its own small class unchanged.

## Threading

- **Worker threads.** Reads (`SidebarController.load`) run on a two-thread pool (`flipping-sidebar-read-N`), so a slow
  item page or custom range doesn't hold up the next read. Edits run on `flipping-sidebar`. The EDT only binds
  immutable snapshots to components.
- **Coalesced loads.** `SidebarController.load(key, …)` coalesces per key, so a burst of updates queues at most one
  rerun per screen.
- **Stale results.** Each load records the account scope and a generation. The EDT drops a result whose scope changed
  while it was read, or one read before a ledger snapshot (`invalidate()`), then reads again. After a restart, a slow
  read for the previous account can't show under the new account's label.
- **Edits.** Edits run on the worker. The toast and the refresh then happen on the EDT.
- **Polling.** A 1 s Swing timer runs only while the panel is showing. It compares `sources.version` and refreshes the
  visible screen when the data changed, and also once a minute so relative times stay current.
- **Ledger reads.** `LedgerSidebarSource` reads through the runtime (`engine.read`/`submit` on the ledger thread) from
  the sidebar's workers, never from the EDT or the client thread; journal scans (recent trades, all-time totals) are
  cached per ledger generation.
- **EDT budget.** EDT binds slower than 16 ms are logged at debug level. `SidebarPanelTest` checks that warm refreshes
  of Trade, Profit and Holdings stay under 16 ms. The first build of a screen is slower: it creates its row
  components, and this happens once.

## Interaction rules, and where they live

- **Undo instead of confirms.** `Toast` shows for 10 s; the timer pauses while the pointer is over it. Its message
  wraps instead of cutting off (the profit change it reports is the part that matters) and Undo keeps a fixed slot on
  the right. The data screen uses the same toast, also pinned to the bottom. Only account deletion confirms (Data
  screen: export first, and an "Also delete its 1.x file" checkbox).
- **No layout shift.** Numbers use `Txt.reserve(sample)` widths. Rows are reconciled by key (`KeyedList`), so a refresh
  keeps scroll, focus, expanded rows, the period and the page.
- **One number formatter.** `UiFormat` handles K/M/B with an explicit +/- and "—" for unknown (#127).
  - The RuneScape fonts have no "−" glyph, so negatives use "-".
  - `->` inside text is painted as an arrow (`Seg`).
- **Colour is never the only cue.** Slot states are shapes (`Glyph`), confidence is written out, the logged-in ring is
  filled, and the selected radio has a dot. Stale (yellow) item prices come with a line saying how old they are.
- **Contrast.** Secondary text (`Theme.DIM`, `Theme.MUTED`) passes WCAG AA (4.5:1) on `BG` and `CARD`; `Theme.FAINT`
  is for placeholders and disabled controls only. `WrapText` adds 3 px between lines (about 1.25x).
- **Never cut off what the user decides on.** Unresolved rows, toasts, choice labels and item names wrap; only
  secondary list text (slot and watchlist rows) may end in "…", with the full text in the tooltip.
- **One set of components.** `SectionHeader` for headings (regular, light grey: green means profit), `ItemHeader`,
  `MetricGrid` (2x2), `ChipBar.fill` (segmented ranges and periods), `Disclosure` ("Market details ›", "Why? ›") and
  `RadioCard` rows with a one-line consequence, shared by the sidebar, the decision screen and the setup wizard.
- **Persisted view state.** `SidebarViewState` is saved to the hidden `sidebarState` config key: tab, account,
  periods, sort, expanded watchlist rows, filters, What's new seen, the slot legend dismissed, and hidden-history
  cut-offs.

## Deviations from the mockups

- **Painted glyphs.** The RuneScape fonts have no ✓ ▼ ● ★ ‹ › ⋯ − → glyphs, so these are drawn in code.
- **Change pairing (02-A).**
  - There is no "Pin this match" checkbox. A pairing chosen by hand is a decision, and every decision is kept by
    re-matches, so a separate pin adds nothing.
  - The flip/reverse labels are coloured words rather than boxed tags, to fit 225 px.
- **Unresolved rows.** Three short lines: item icon, name and (grey, right) amount sold; the guess with its profit
  change; then the confidence as plain dots and a word (●●● sure, ●●○ likely, ●○○ maybe; no box, it is not a
  control) with one fixed-width outlined button on the right: "Use" with a guess, "Answer" without (the line then
  says "No guess yet"). The whole card is the one target that opens the sale (pick another answer, or don't count
  it); there is no separate chevron. Only the bulk "Accept N sure guesses" is a filled primary.
  A group shows its 3 biggest sales, then "Show N more (gp)" (a group of 4 shows all 4). The detail has ‹ › around
  "3 of 11" to step through the list in its order without going back; "What we saw" leads with its first sentence and
  folds the rest under "Why we ask". Changed after the iteration-3 review (a full-width primary per card made 10+
  equal buttons and about 1,470 px of scroll for 11 sales), and after the iteration-4 review (a boxed chip that read
  as a text field, buttons of two widths, a chevron next to them).
- **One font per line.** A "{Kept}" marker in a sub-line is drawn in the line's own font, in the bright text colour
  (colour is the emphasis); only the "You chose" summary's after-column uses bold numerals.
- **Projections are not money.** A buy's slot figure is "est -3.80M" in neutral grey (sidebar and in game: it is what
  the buy would make if it filled and resold at the wiki price now), and a negative watchlist margin is grey. Green
  and red stay for realised profit and a sell's own result.
- **Slot rows.** No legend and no B/S chip: the sub-line says the side and the state in words ("Sell · outbid by
  1.20M", "Buy · done 50/50", "Sell · idle 47m · 2/5", "Buy · best price · 1/3"), with a shorter form at 225 px; the
  shape repeats the state for scanning, the tooltip has the price. Before the first offer, the stat strip shows "—"
  with "These start with your first offer this session."
- **Holdings.** Filters are one chip row (All · Flip · Invest · Kept · Long-held); the dropdown only sorts. "Move
  to…" is a sub-view that replaces the list (back arrow returns), not a panel nested in the opened row.
- **Profit tab.** One menu: the "More" period chip holds the extra periods, custom range, Reset session and the
  hide-history actions. Before the first sale, a greyed week of bars says "Your first sale fills this in" with the
  three steps that fill it.
- **Header.** The account ring (filled when logged in), the osrs.cloud profile button and a labelled "About" button
  (it was a bare "…"); the item page's menu is a labelled "More" button.
- **Decision detail.** The primary button says "Apply" and the summary above it says what was chosen ("You chose: It
  was my Kept bow", source casing kept). Skip fills the row alone or shares it with "Always do this…"; the footnote about
  rules only shows with that button, and the rule box has a real "Also apply to N earlier sales" checkbox (disabled
  when none match).
- **Item page.** There is one item page, `ItemScreen`, reached from search, rows, slots, chat links and the GE chip.
  The proof-of-concept lookup (`ui.itemview.ItemLookupPanel` / `ItemPagePanel`), which nothing in the plugin opened
  any more, was removed; `./gradlew renderItemView` renders `ItemScreen`'s edge states instead (loading, error, no
  history, long name, data that stops early). Layout: header ("Members · limit 8", or "limit 3/8 · resets 2h14"
  while a window runs), "Market" with the 2×2 grid (Buy / Sell / Margin / Vol; Buy = what you pay) and "Market
  details ›", the 1d / 1w / 1m / 1y range, the chart, its legend and the price source, then "Your history".
  - The chart uses the chart series colours below, the same as the in-game chart. A fixed two-column legend names the lines (sell price / buy price, as in the Market grid), the break-even line and your buys /
    sells (only the marks on screen). The volume band says "vol" in the axis column and its busiest bar's trades per
    bar time ("max 161 / 3h"). Stretches with no price data are hatched and labelled "no data". The hover says
    "no trade" instead of "-".
  - History: profit for the period, the counts by kind and the holdings by kind first; then the last 7 days by day
    and older entries by week, folded unless something in them needs an answer. A plain flip is one line
    ("2 @ 14.42M → 15.20M · 2d   +952K"); other kinds keep the two-line card. A day header has no total over a
    single entry, and says "1 not counted" (with a tooltip) instead of "?" when a sale is missing its buy.
  - While the history loads it says "Loading your history…", never "you haven't traded this item".
- **Colour roles: each hue has exactly one meaning** (`Theme.GAIN / LOSS / SELECT / WARN / INFO / NEUTRAL`, the
  same roles in the Data screen, which uses `Theme` and `FlatButton` too, and the in-game `SlotRenderer` /
  `Palette`; About shows the key):

  | Role | Colour | Used for | Never used for |
  |---|---|---|---|
  | `GAIN` / `LOSS` | green / red | signed amounts only (+1.20M, -46.0K), and red for a failure message | states, counts, cards, buttons, categories |
  | `SELECT` | brand orange | what you selected or focused: tab underline, chosen chip, radio dot and outline, opened-row edge, stepper's current step | text, warnings |
  | `WARN` | amber | needs a look: outbid, idle, stale price, long-held, missing buy, the Unresolved count and Profit tab badge, "review and confirm" | errors, selection |
  | `INFO` | blue | information and links: "checking…", info cards, text links, primary buttons, the "Recommended" tag | money, warnings, states |
  | `NEUTRAL` | grey / white | best price (grey diamond), done: collect (white disc with a check; the only check), confidence (dot meter), history kinds, holding buckets, labels and secondary text | — |

  Consequences: a card is never tinted by its money (the item page's Holding card is neutral, only its P/L number is
  coloured); before → after previews are plain text with the changed value bold; the profit bars are one gain green
  told apart by pattern (flips solid, recipes hatched, investments outlined) with losses red, and today's bar has a
  grey frame (not the selection orange); toasts are neutral; the watchlist star is neutral; a done slot is white, not
  blue. Changed after the iteration-2 and iteration-3 reviews (gold, blue, green and red each carried 3-5 meanings).

  **Chart series** (item chart, in-game offer chart, classic sidebar chart; `CustomColors.CHART_*`): chart-only hues
  that never borrow a role.

  | Series | Colour | Mark |
  |---|---|---|
  | sell price (instant buy, the high line) | green #00c800 | solid line |
  | buy price (instant sell, the low line) | red #c80000 | dashed line (long dashes; item page) |
  | break-even | pink #ff8fc8 | dashed line |
  | your average cost (in-game) | warm grey | dashed line |
  | your offer (in-game) | cyan | dashed line |
  | you bought / you sold | white with a black outline | ▲ / ▼ triangle (the shape is the side) |
  | volume | green (buys) / red (sells), translucent | bars |

  The price lines and volume keep the familiar green/red (owner's call, as on the wiki and in 1.x): the one place
  green/red is not money. On the item page the buy price line is dashed, so the two lines differ by shape too. Orange stays for the selection and amber for warnings; fills are white triangles.
- **Disabled controls.** A disabled button has no fill, a faint outline and faint text, whatever its style, with the
  reason next to it or in its tooltip; a primary is disabled until its choice is made (Move to… Apply). An option
  that isn't offered stays in its radio list as a disabled radio with its reason ("Used up (not offered)").
- **One name for the old system: "1.x".** The 1.x file, 1.x history, "marked 1.x"; "classic sidebar" only names the
  1.x layout of the sidebar.
- **Secondary text.** `Theme.MUTED` / `DIM` / `LABEL` are #b0b0b0 (about 7:1 on `BG` and `CARD`). Row sub-lines use
  the regular font when they fit (`ItemRow.setSub(full, shorter)` tries a shorter form first) and fall back to the
  small font; metadata lines hold at most three items, the rest goes to the tooltip.
- **Toast placement.** The toast sits at the bottom of the panel, not inline in the list, so it never pushes rows
  down.
- **First launch.** One card at a time: What's new first; the profit confirmation (with the "until you confirm" note
  inside it) replaces it once dismissed, so the slots stay near the top.
- **Profit periods.** The period chips are one segmented row that shares the width, so "More" never wraps alone at
  225 px.
- **Tabs on drill-ins.** The tabs are hidden on drill-in pages, which have a back header instead. The search field
  stays visible.
- **Plugin settings button.** About doesn't open RuneLite's settings: plugins have no API for that. It says where to
  find them instead.
