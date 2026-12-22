# 2.0 sidebar (W5)

The side panel behind the Flipping Utilities nav button. It replaces the 1.x tabs with two tabs, **Trade** and
**Profit**, plus drill-in pages. "Classic sidebar" in the plugin settings switches back to the 1.x panel at any time.

Renders of every screen at 225 and 242 px are in [`renders/w5/`](renders/w5/). Regenerate them with
`./gradlew renderSidebar`, which uses the sample data and needs no client or network.

## Screens

| Screen | Class | Mockup |
|---|---|---|
| Shell: account row with the osrs.cloud sign-in, tabs and search in one line (or the GE chip), toast | `SidebarPanel` | 07 |
| Trade tab: offers by what they need, watchlist table, session bar at the bottom | `TradeTab`, `OfferList`, `WatchTable` | 07-A |
| What's new card and migration banner | `FirstRunCards` | 07-D |
| Profit tab: tiles, periods, summary, bars, items / recipes | `ProfitTab` | 07-B, 09-A |
| Holdings | `HoldingsScreen` | 09-B/C |
| Unresolved list and detail | `UnresolvedScreen`, `UnresolvedDetailScreen` | 09-D/E/F |
| Item page | `ItemScreen` | 07-C |
| Change pairing | `SwapScreen` | 02-A |
| Search results | `SearchScreen` | 07 (#54) |
| About: community links, classic switch, slot shapes | `AboutScreen` | B5 |

## Seams

Screens only see the view-model interfaces in `com.flippingutilities.v2.ui.model`, bundled in `SidebarSources`.
Two implementations exist today:

- `v2.ui.sample.SampleSidebarData` (test sources): the mockup data, with working edits and undo. It drives the renders
  and tests.
- `v2.ui.v1.V1SidebarSource`: the 1.x account files plus W11's `LiveSnapshot`. This is what the plugin uses.

| Interface | Owner | What it serves | Today (v1 adapter) |
|---|---|---|---|
| `LiveSource.trade` | W11 | Session strip, slots, watchlist | `LiveSnapshot` slots, session, positions, limits, market, plus the 1.x trades for recent and starred items |
| `LedgerSource` | W2 | Accounts, period profit, holdings, item History, search | FIFO v2 (`FlipCalculator`) per account, cached per data change; holdings from `LiveSnapshot` positions; all "Flip stock" |
| `UnresolvedSource` | W4 | Unresolved groups, detail, preview | `NONE`: the tile and list stay hidden |
| `MigrationSource` | W3 | What's new, migration banner, confirm | `NONE` |
| `SidebarActions` | W2 | Edits: each returns a toast and an undo | Reset session (1.x `startNewSession`), Hide history before… (view filter), Star (1.x favourite) |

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
- **1.x lists.** The 1.x lists are mutated on the client thread. The adapter copies them and retries once on a
  concurrent modification. These are the same reads the 1.x panels already make.
- **EDT budget.** EDT binds slower than 16 ms are logged at debug level. `SidebarPanelTest` checks that warm refreshes
  of Trade, Profit and Holdings stay under 16 ms. The first build of a screen is slower: it creates its row
  components, and this happens once.

## Interaction rules, and where they live

- **Undo instead of confirms.** `Toast` shows for 10 s; the timer pauses while the pointer is over it. Its message
  wraps instead of cutting off (the profit change it reports is the part that matters) and Undo keeps a fixed slot on
  the right. The data screen uses the same toast, also pinned to the bottom. Only account deletion would confirm, and
  it stays in the classic panel for now.
- **Offers don't move under the pointer.** `OfferList` groups the offers by what they need. While the pointer moves over
  the list (and up to 3 s after it stops) a changed offer keeps its place and only its words change; the list
  rearranges when the pointer leaves. An offer that is placed or collected shows at once.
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
  secondary list text may end in "…", with the full text in the tooltip. Offers and watched items don't even do that:
  their lines come in a long and a short form (`OfferText`), and only a name that doesn't fit in the small font either
  is cut, never in its brackets: they make it another item (`ItemName`: "Scythe of vi… (uncharged)"). A number and a
  state ("best price") are never cut; the time gives way first.
- **One set of components.** `SectionHeader` for headings (regular, light grey: green means profit), `ItemHeader`,
  `MetricGrid` (2x2), `ChipBar.fill` (segmented ranges and periods), `Disclosure` ("Market details ›", "Why? ›") and
  `RadioCard` rows with a one-line consequence, shared by the sidebar, the decision screen and the setup wizard.
- **Persisted view state.** `SidebarViewState` is saved to the hidden `sidebarState` config key: tab, account,
  periods, sort, expanded watchlist rows, folded watchlist parts and their order, filters, What's new seen, the slot legend dismissed, and hidden-history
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
- **Offers.** Grouped, not in slot order: "Needs a look" (outbid first, then idle), "Collect" (finished) and "Running",
  each with its count; the free slots stand in the Running heading, as bright as its title (a heading of their own only while nothing
  runs). The GE slot's number stays at the left of the row, the fill is a bar along its bottom, under the words. At the right, always in
  the same place: what it makes, and under it a time that says what it measures ("last fill 47m", "47m ago" without the room, "placed 38m"
  while nothing filled, "2m ago" once finished). An offer that needs a look has an amber edge and three lines: the reason
  ("Outbid by 12.0K", "Idle 22m, not outbid"), then side, fill and the two prices ("Sell 2/5 at 1.742M, wiki 1.730M").
  From 30 minutes on, the age of the wiki price takes the verdict's place ("Idle 22m, wiki 41m old"). A finished one has a white edge ("Sold 1"), and its heading says what
  collecting brings ("frees 2 slots"). Real profit reads "made", a projection always "est", an unknown one says why; a
  long name gives way in the middle, never its variant ("Scythe o… (uncharged)"). The tooltip and the accessible name say what
  an estimate rests on.
- **Session bar.** Pinned at the bottom of the Trade tab, out of the offers' way: session profit over what it comes from
  ("3 flips in 2h59, +544K/h"), and today over "all sessions". A toast takes its place, so no row above is sliced. "2 not counted" opens the sales whose buy is missing.
- **Watchlist.** Two parts that fold, starred always first, then recent. Under the name, in columns at fixed places at
  least 8 px apart: what is left of the GE limit in words ("6 left", "limit hit", "limit 8" while untouched), when it starts over,
  the 24 h volume and the margin. The "Vol 24h" and "Margin" headings sort both parts, what can't be bought now (limit
  hit, old price) last; again: latest first. A sorted list follows the prices, but holds still while the
  pointer is over it (`WatchOrder`). The fold arrow
  stands by the part's name, the sort marks by the columns. Prices older than 30 minutes say so in amber and their margin loses
  its green. A margin is a quote, not a result: green when it is good and fresh, else neutral (below zero, old; the
  item page's grid does the same), and dimmed with the volume when the limit is hit. For an account that isn't playing here only the plain
  GE limit shows: what is left of it isn't known.
- **Height.** Fixed mode gives the sidebar 503 px. A normal evening (6 offers) shows four watched items there, eight
  offers show two. Rows are painted by baseline and counted in pixels; check the `-fold` renders of
  `./gradlew renderTrade` before making any of them taller.
- **Holdings.** Filters are one chip row (All · Flip · Invest · Kept · Long-held); the dropdown only sorts. "Move
  to…" is a sub-view that replaces the list (back arrow returns), not a panel nested in the opened row.
- **Profit tab.** One menu: the "More" period chip holds the extra periods, custom range, Reset session and the
  hide-history actions. Before the first sale, a greyed week of bars says "Your first sale fills this in" with the
  three steps that fill it.
- **Header.** Two lines on every page, so nothing below moves: the account (a ring, filled when logged in; "logged out"
  in words where it fits), osrs.cloud (a cloud with "Sign in" or, filled, "Signed in") and About (ⓘ); then the tabs and
  the search beside them. With all accounts, the first offers heading,
  the session bar and an opened item say whose they are ("on Novitas"). The item page's menu is a labelled "More" button.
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
- **First launch.** What's new is folded to its title, one line and two buttons; "Show me" opens it. One card at a time: What's new first; the profit confirmation (with the "until you confirm" note
  inside it) replaces it once dismissed, so the slots stay near the top.
- **Profit periods.** The period chips are one segmented row that shares the width, so "More" never wraps alone at
  225 px.
- **Tabs on drill-ins.** The tabs stay on drill-in pages, and beside a search, without the underline: a
  press goes back to that tab. The GE chip takes the search's place beside them.
- **Plugin settings button.** About doesn't open RuneLite's settings: plugins have no API for that. It says where to
  find them instead.
