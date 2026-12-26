# 2.0 sidebar (W5)

The side panel behind the Flipping Utilities nav button. It replaces the 1.x tabs with two tabs, **Trade** and
**Profit**, plus drill-in pages. The 1.x panel is gone.

Renders of every screen at 225 and 242 px are in [`renders/w5/`](renders/w5/). Regenerate them with
`./gradlew renderSidebar`, which uses the sample data and needs no client or network.

## Screens

| Screen | Class | Mockup |
|---|---|---|
| Shell: account row with the osrs.cloud sign-in, tabs and search in one line (or the GE chip), toast | `SidebarPanel` | 07 |
| Trade tab: offers by what they need, watchlist table, session bar at the bottom | `TradeTab`, `OfferList`, `WatchTable` | 07-A |
| First start: 1.x history found, loading, loaded or not readable, where everything went, what's new, a new user's steps | `FirstRunCards` with `WhereGuide` | 07-D |
| 1.x next to 2.0: how the past counts (a window) | `MigrationWizard` | |
| Profit tab: period, answer (profit, small print, chart), items and recipes, what is still out | `ProfitTab`, `ProfitText` (its words), `PeriodMenu` | 07-B, 09-A |
| Holdings | `HoldingsScreen` with `HoldingText` (its words and figures), `HoldingDetail` (an opened row) | 09-B/C |
| To review: list, one question, one kind together, from before 2.0, your answers | `UnresolvedScreen`, `UnresolvedDetailScreen`, `UnresolvedGroupScreen`, `UnresolvedOlderScreen`, `UnresolvedResolvedScreen` (words: `UnresolvedWords`) | 09-D/E/F |
| Item page | `ItemScreen` with `ItemWords` (its words and figures), `ItemChart`, `ItemList` | 07-C |
| Change pairing | `SwapScreen` | 02-A |
| Delete a trade, undo a recipe (an opened row) | `TakeBackScreen` | - |
| Made from parts (an opened sale) | `MakeFromScreen` | - |
| Search results | `SearchScreen` | 07 (#54) |
| Settings (the gear): every place with settings, links, what the colours mean | `SettingsScreen` | w9 |
| osrs.cloud: sign-in, sync state, what is sent | `CloudScreen` with `CloudWords` | w9 |
| Backup and data, with the 1.x history of an old name | `DataScreen` | w9 |
| Offer hotkeys (Settings › Offer hotkeys) | `offer.OfferSetupScreen` | 1.x offer editor |
| Custom recipes (Settings › Custom recipes) | `recipes.CustomRecipesScreen` | 1.x recipe editor |
| GE history: untracked trades (opens with the in-game GE history) | `geimport.GeImportScreen` | 1.x GE history panel |

## Seams

Screens only see the view-model interfaces in `com.flippingutilities.v2.ui.model`, bundled in `SidebarSources`.
Two implementations exist:

- `v2.ui.sample.SampleSidebarData` (test sources): the mockup data, with working edits and undo. It drives the renders
  and tests (`SampleSurfaces` adds the ported screens' sources).
- `v2.runtime.LedgerSidebarSource` (2.0 only, since the 1.x retirement): the running ledger (`V2Runtime`) plus a
  `LiveSnapshotProvider`. It is the plugin's `LiveSource`, `LedgerSource`, `SidebarActions` and `MigrationSource`;
  W4's `UnresolvedWiring` wraps the ledger and the actions. Accounts not upgraded yet show empty numbers.

| Interface | What it serves | Plugin source |
|---|---|---|
| `LiveSource.trade` | Session strip, slots, watchlist | `LedgerSidebarSource`: slots and session from the injected `LiveSnapshotProvider` (WP2's `LedgerLiveProvider`, keyed by account hash, through `LiveLoop.snapshots()` so a game switch's new provider is followed), today's profit from the ledger totals, watchlist = the 8 most recently traded items + stars |
| `LedgerSource` | Accounts, period profit, holdings, item History, search | `LedgerSidebarSource` over the ledger snapshot and `AccountStore` scans |
| `UnresolvedSource` | Unresolved groups, detail, preview | `UnresolvedWiring` (W4) |
| `MigrationSource` | First start (`FirstRunState`), "Got it", try a failed upgrade again | `LedgerSidebarSource` (runtime statuses) |
| `SidebarActions` | Edits: each returns a toast and an undo | `LedgerSidebarSource` (+ W4's resolve actions): hide history before…, star, reset session (the logged-in account's GE tracker, `V2Integration.resetSession`; undo restores the previous start and counted time while it is still logged in) |
| `OfferSetupSource` | Offer setup hotkeys | `v2.settings.ProfileOfferSetup` over `ProfileOptions.options` (accountwide.json); undo restores the previous list |
| `RecipeEditorSource` | Custom recipes | `v2.recipes.RecipeEditor` over `RecipeService` |
| `GeImportSource` | GE history untracked trades | `v2.runtime.GeHistoryImporter` |

Pages are built the first time they show (`SidebarPanel.screen`), and none before the sidebar is first opened: building them
all took most of a second on the EDT at start. A page must not need to exist to hear of something: it asks when it is built.

A source left at its `NONE` default hides its row in Settings (`available()`).

**Sessions.** The sidebar and the in-game HUD show one session: the logged-in account's comes from the live snapshot
(the GE tracker's `session.json` start, `SessionTotals.startMs`), and it is also the "Session" period of All while
someone is logged in. Another account alone uses its saved `session.json` start; All with nobody logged in uses the
latest saved start (the last session played). Only the logged-in account's session can be reset (another account's
file is written by the client playing it); its undo fails with "Log in on that account to undo" after a logout.
A session lasts until it is reset, and an upgrade carries 1.x's over, so it can be years old. The snapshot has two months
of sales; what the session sold before them is read once (`LedgerEngine.oldSales`) and read again when
`LedgerSnapshot.oldVersions` says an old month changed. Sales without a buy have no transaction, so
`LedgerEngine.salesMissingBuys` counts them for "2 not counted" ("some not counted" when they go back further than that),
here and in the Profit tab without those whose buy can still come (`V2Runtime.salesMissingBuys`).

### Data the sources share (WP3)

- **`AccountDirectory`** (`v2.runtime`): the accounts 2.0 knows, from the runtime statuses (upgraded, converting,
  waiting for their login with the note "Its 1.x history is safe (N offers). Log in to load it"), the logged-in one first. It replaces the 1.x
  `AccountData` lookups: account names in the sidebar, Unresolved and the Data screen (`LedgerDataSource`). Look accounts up by
  hash: a name can have belonged to another account. `hashOf(name)` answers with the account that has the name now.
- **`ItemNames`** (`v2.runtime`): item names from RuneLite's tradeable item list, then the client thread for the rest,
  cached; any thread.
- **Stars** are per account, in `accounts/stars.json` (`v2.storage.StarStore`, wired by `v2.runtime.Stars`): item, its
  name and its GE search code ("1" by default; typing it in the GE search lists the logged-in account's stars under it).
  An account's 1.x favourites are read from its 1.x file once (`V1Favourites`). Every edit reads, changes and replaces the
  file under a lock, so clients on one profile never write over each other's stars; others show within 10 seconds.
  Starring with All selected stars the item on every account. The code is changed from the item page's More menu or an
  opened watchlist row ("GE search code…", `SearchCode`).
- **Taking a trade back** (`v2.runtime.TradeEdits`). An opened row has "Delete a trade…": one of the trades the row is
  made of, the user picks which, sees profit, units held and units left without a buy before and after, and gets an Undo.
  It writes a `DELETE_TRADE` decision, nothing is erased, so it works from any client and for trades of any origin (recorded,
  imported from 1.x, pulled from another PC). A deleted trade stays a "deleted" row of the same list: open it to
  bring it back. That takes back every such decision about the trade, and the `del` and `x` of its own record: a sync v1 client or the site's
  trade editor marks it there, and the site refuses results with units of such a trade whatever a decision says. A trade that
  repeats another one (`v1dup`) never counted and has no "deleted" row. Both are dated after
  what they change, also when that came from a PC whose clock is ahead, so they win everywhere. For a recipe the first choice takes the recipe itself apart (its decision is reverted).
  Results kept as 1.x had them can't change: the row says so. Sales without a known buy are rows too ("no buy"), so
  that a wrong one can go; deleting a flip's buy makes its sale one. While its buy can still be recorded the row says "buy
  on its way" instead (`BUY_COMING`), and neither the tab's badge nor the group's "not counted" has it.
- **What a sale is counted against** (`v2.runtime.SaleEdits`). An opened sale has "Change pairing…" (the buy after it instead of
  the one before: `SWAP_REVERSE` / `SWAP_REGULAR`) and, when a recipe makes the item, "Made from parts…" (a `RECIPE` decision with the
  recipe's id). A row can stand for several parts of one offer: they change together, in one undoable step. The preview is worked
  out by the engine over all of them, so it also says what happens to the buy that is freed (it moves to Kept), to units that
  now wait for a buy and to other flips.
- **GE history import.** When the in-game GE history opens, its entries are captured on the
  client thread (`SidebarV2.showGeHistory`) and the screen opens. Each entry is matched against the account's recent
  finished trades as a multiset (`GeHistoryDedup`: item, side, quantity, price each); the ticked untracked ones are
  written with `V2Runtime.importTrades(hash, trades)` (source `import`, a COMPLETE trade + one OFFLINE fill each,
  journaled on the ledger thread, ids deduped). The match is run again right before writing, and a tab's entries keep
  their ids, so a double click adds nothing.

Actions the source doesn't support are hidden, not greyed out (`SidebarActions.supports`). Today that covers Move
to…, Mark as gone, Unresolved ✓/✕ and choices, and Change pairing. They appear once W2/W4 supply a source that
supports them.

### For W2 (ledger)

Implement `LedgerSource` and `SidebarActions` over the journals:

- `profit` reads period totals from the index; `holdings` reads lots grouped by pool (`Pool` FLIP / MERCH / PERSONAL
  map to `MoveTarget` FLIP / INVEST / KEPT; USED is "Used up").
- `item` answers an `ItemQuery` (period, kind, results or GE offers, what is open): totals over the whole period, and rows only for
  the open groups (`ItemQuery.GROUP_ROWS` = 20 at a time). `v2.runtime.ItemPages` keeps an item's history between refreshes and
  reads the journal again only when the item changed. It sets `HistoryEntry.swappable` on sales that can change pairing and
  attaches an `InlineFix` to rows without a buy.
- Every action writes one decision and returns `ActionResult.done(message, undo)`. The undo reverts that decision.
  `previewMove` and `previewSwap` must not write anything.
- `version` (in `SidebarSources`) must be O(1): a journal generation counter is ideal.

### For W3 (migration)

`MigrationSource.firstRun` says where every 1.x history in view is (`FirstRunState`: `mine`, `waiting`, `notices`, whether
2.0's guide was seen, and what osrs.cloud gets when it is on). `confirm` is "Got it": it hides the card, nothing on disk
changes. `retry` tries a failed upgrade again. The card (`FirstRunCards`):

- **No released 1.x wrote the account id into its file**, so every upgrade starts with a file that waits for its account's
  login. The card says so before anybody has logged in: what was found (offers, since when, the total 1.x showed) and
  that logging in loads it. Until then no page may look like a new user's: Profit and Holdings say "X isn't loaded yet".
- **Loading** shows the offers converted of all of them and only moves forward. **Loaded** shows 1.x's total next to
  2.0's when they differ, and by how much; "Compare with 1.x" opens the window.
- **A file that doesn't load** is named, with "Try again" and "Get help" (copies the details). New trades count meanwhile.
- **Somebody new** (`FirstRunState.isNewUser`: no 1.x file at all) gets the first steps instead.

`./gradlew renderUpgrade` renders every state over real upgrades (`UpgradeScenes`: made-up 1.x files in a temporary
folder); `FirstStartTest` checks what they say.

### For W4 (Unresolved)

Implement `UnresolvedSource` (`unresolved`, `detail`, `preview`) and the RESOLVE actions (`acceptGuess`, `dismiss`,
`acceptAllSure`, `applyChoice`). Confidence uses `v2.model.Confidence`. `UnresolvedSnapshot.newCount` drives the red
dot on the Profit tab.

Done in W4 (`v2.ui.unresolved.UnresolvedSidebar`, see [w4-unresolved.md](w4-unresolved.md)). It also added default
methods: `UnresolvedSource.older/resolved/rule/markSeen` and `SidebarActions.applyChoice(…, alsoPast)`, `answerGroup`,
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
- **Failures.** Whatever a load, edit or undo throws, an `Error` too, frees its key and is logged. The page says so at its
  top (`Screen.load`) until that load works again; what has no page says it in a toast, once.
- **The client.** These threads never touch the client: of `ItemManager` only `search("")` and `getImage` work here. Ask
  on the client thread for the rest, as `BuyLimitSizes` and `ItemNames` do. `SearchThreadTest` runs the search over the real
  item manager with a client that throws off its thread.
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
  the right. Only restoring a backup and deleting an account ask first, once, under the row that was pressed
  (`DataScreen`), and both have an undo.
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
  `PriceRow` (the item page's price table), `ResultLine` (a heading or row of its list), `ChipBar.fill` (segmented ranges and periods), `Disclosure` ("Market details ›", "Why? ›") and
  `RadioCard` rows with a one-line consequence, shared by the sidebar, the decision screen and the setup wizard.
- **Persisted view state.** `SidebarViewState` is saved to the hidden `sidebarState` config key: tab, account,
  periods, sort, expanded watchlist rows, folded watchlist parts and their order, filters, What's new seen, the slot legend dismissed, and hidden-history
  cut-offs.

## Deviations from the mockups

- **Painted glyphs.** The RuneScape fonts have no ✓ ▼ ● ★ ‹ › ⋯ − → glyphs, so these are drawn in code.
- **Change pairing (02-A).** There is only the other way to go, so the page has one button and no choice: "Now" and "After the change",
  each with what the sale is paired with and its profit, then a sentence on what happens to the buy it was paired with. No "Pin this
  match": a pairing chosen by hand is a decision, and every decision is kept by re-matches.
- **Sales to review.** The list asks and is answered in it. A row (`ReviewRow`, 34 px) has the item and what it sold for;
  under it our guess as a question ("One you kept?"), what a yes does to profit, and one small "Yes", always in the same
  place. The question has a long and a short form; the profit is never cut. The row itself opens the question's page, for
  another answer: its arrow says so. A row without a guess, or whose change isn't known, has no button. "same profit" is a
  change that is known to be none. How sure we are is in the row's full text (tooltip, screen readers), not in dots.
  - Each kind shows its 5 biggest. Its heading ("Answer all 75 ›") and "See 70 smaller, 373M" both open the page of that
    kind (`UnresolvedGroupScreen`): the answers they all have, then every row, 50 at a time, those with a guess first. The
    guesses are picked beforehand, so what they do is on screen at once.
  - "Yes to N sure recipes" shows from two sure guesses on: one is its own row's Yes. After an answer nothing can be
    answered for half a second (`ClickGuard`): the next row moves up under the pointer.
  - What was sold before 2.0 (optional) and the answers given (undo any) are pinned under the list (`ReviewBar`); a toast
    takes their place.
- **One font per line.** A "{Kept}" marker in a sub-line is drawn in the line's own font, in the bright text colour
  (colour is the emphasis); only the "You chose" summary's after-column uses bold numerals.
- **Projections are not money.** A buy's slot figure is "est -3.80M" in neutral grey (sidebar and in game: it is what
  the buy would make if it filled and resold at the wiki price now), and a negative watchlist margin is grey. Green
  and red stay for realised profit and a sell's own result.
- **Offers.** Grouped, not in slot order: "Needs a look" (outbid or undercut first, then idle), "Collect" (finished) and "Running",
  each with its count; the free slots stand in the Running heading, as bright as its title (a heading of their own only while nothing
  runs). The GE slot's number stays at the left of the row, the fill is a bar along its bottom, under the words. At the right, always in
  the same place: what it makes, and under it a time that says what it measures ("last fill 47m", "47m ago" without the room, "placed 38m"
  while nothing filled, "2m ago" once finished). Every row has the edge and the shape of its state. An offer that needs a look has three lines: the reason
  ("Outbid by 12.0K" on a buy, "Undercut by 12.0K" on a sell, "Idle 22m, not outbid"), then side, fill and the two prices ("Sell 2/5 at 1.742M, wiki 1.730M").
  From 30 minutes on, the age of the wiki price takes the verdict's place ("Idle 22m, wiki 41m old"). A running one says how its price stands ("in range", "overcut"), a finished one what it did ("Sold 1"), and its heading says what
  collecting brings ("frees 2 slots"). Real profit reads "made", a projection always "est", an unknown one says why; a
  long name gives way in the middle, never its variant ("Scythe o… (uncharged)"). The tooltip and the accessible name say what
  an estimate rests on. The game's own slots say the same, from the same `SlotRow` and `OfferText` (w11-strip-spike.md).
- **Session bar.** Pinned at the bottom of the Trade tab, out of the offers' way: session profit over what it comes from
  ("3 flips in 2h59, +544K/h"), and today over "all sessions". A toast takes its place, so no row above is sliced. "2 not counted" opens the sales whose buy is missing.
- **Watchlist.** Two parts that fold, starred always first, then recent. Under the name, in columns at fixed places at
  least 8 px apart: what is left of the GE limit in words ("6 left", "limit hit", "limit 8" while untouched), when it starts over,
  the 24 h volume and the margin. The "Vol 24h" and "Margin" headings sort both parts, what can't be bought now (limit
  hit, old price) last; again: latest first. A sorted list follows the prices, but holds still while the
  pointer is over it (`WatchOrder`). The fold arrow
  stands by the part's name, the sort marks by the columns. Prices older than 30 minutes say so in amber and their margin loses
  its green. A margin is a quote, not a result: green when it is good and fresh, else neutral (below zero, old; the
  item page does the same), and dimmed with the volume when the limit is hit. For an account that isn't playing here only the plain
  GE limit shows: what is left of it isn't known.
- **Height.** Fixed mode gives the sidebar 503 px. A normal evening (6 offers) shows four watched items there, eight
  offers show two. Rows are painted by baseline and counted in pixels; check the `-fold` renders of
  `./gradlew renderTrade` before making any of them taller.
- **Holdings.** What is held, what it cost, and what selling it now would make.
  - **Strip:** All, Flip, Invest, Kept, Over 30d. The card under it (`HoldingTotal`) follows it: cost, "if sold now" after tax, ROI.
    Kept items are in no profit, so "All" leaves them out and says so. What isn't in a figure stands under it: items
    without a known buy, without a price, or with an old one.
  - **Rows** (`ItemLine`): name and gain, then "4 for 104M, 2d" and the ROI. Gains are grey: green and red are for
    money already made. An unknown buy shows "cost unknown" and what it is worth, never a cost of 0; without a price there is no
    gain. Amber: held over 30 days to flip, no price, or a price older than 30 minutes.
  - **Order:** the first heading is its menu. "Biggest first" is by cost, or by worth when the cost is unknown.
  - **An opened row** has the breakeven, the price behind the figures and its last buys, and asks Move… and Gone… in place.
    Escape goes back one step at a time: the question, the row, the page. Both take part of a stack and can be undone; "New buys
    too" also files what is bought later.
  - The same holding shows the same figures here, on the item page and in the Profit tab (`HoldingsTest`).
- **Search.** A name typed in full comes first, then what the player holds or traded, then other names with a word that begins with it,
  busiest first, then the rest. Short names work (`ItemMatch`: "bcp", "ags", "d claws"). A misspelled word gets the closest names, said
  to be that. Up, Down and Enter do it all from the field. With one or two letters only names that begin with them go ahead
  for being the player's: a letter begins a word of nearly everything.
- **Profit tab.** Period, answer, list, and what is still out, in that order.
  - **Period** (`PeriodBar`): Today, Week, 30d and All in one strip; its last part opens the only menu (session, last
    hours, yesterday, last week, month, year, typed hours or days, dates, Reset session, hide history) and takes the name of what was picked there.
  - **Answer** (`ProfitAnswer`): one card of one height. "+3.75M made this week", flips and ROI, "after 8.59M tax", then what
    isn't in it. A line that comes or goes takes its room from the chart, so the list never moves. "2 sales not counted" is
    amber and a link only when the Unresolved queue can hold them all; else it is grey and says why ("sold without a buy":
    drops, bonds). With older history hidden, the first line says since when ("made since 1 Dec") and has "Show all".
  - **Chart** (`ProfitChart`): one bar per step for what it made in all; the best and the worst carry their value, in place of
    a scale, and up to three bars each do. Pointing at a step (or the arrow keys) shows its date, value and what of it came
    from recipes and investments, in the axis row. Every step opens as the period, down to five minutes, with a link back;
    Escape goes back too. A step cut by the period ("30d" begins in the middle of a day) says "from 18:00" and opens as
    exactly that part (`Period.SPAN`). Opened steps aren't kept in the view state, the chosen period is. The axis names the
    first step, then round ones (January by its year when there are several); every second weekday is enough.
  - **List** (`ListHeading`, `ProfitLine`): items and recipes together, since only then the rows add up to the profit. The
    heading has their number (gains and losses apart in its tooltip) and the order. "Biggest first" sorts by size, gain or loss: what
    explains the total is on top and a big loss can't hide at the end. "Recipes only" is in the same menu; the heading then
    says "Recipes +3.06M" with a cross. Under a profit stands its ROI; the tax of a row is in its tooltip.
  - **Still out** (`StillOutBar`): stock at cost over what selling it now would make, and the sales to review, of any day, over what they
    sold for "in all", pinned where the Trade tab has its session; a toast takes its place there too. Not profit, so not in the answer.
- **Header.** Two lines on every page, so nothing below moves: the account (a ring, filled when logged in; "logged out"
  in words where it fits), osrs.cloud (a cloud with how it does in a word: "Sign in", "Synced", amber "Offline"...) and Settings (a gear); then the tabs and
  the search beside them. With all accounts, the first offers heading,
  the session bar and an opened item say whose they are ("on Novitas"). The item page has a star and a "…" menu (search code, prices on the web).
- **One question.** "Question 1 of 12" with ‹ › to go through the list. Then the item, the question, what is known, and the
  answers (`AnswerRow`, radio rows) with what each does to profit at the right. `ChangeCard` right under them has exactly
  what the picked answer changes, or what is missing. "Apply" works only once that change is on screen, and goes on to
  the next question. "Always do this" shows for answers that can be a rule; ticked, it says what the rule does.
  On a kind's page the exact figure takes the place of the estimate ("about +107M") on the picked answer.
- **Item page.** There is one item page, `ItemScreen`, reached from search, rows, slots, chat links and the GE chip. It answers, in
  this order and within 503 px: does it pay to flip now and at which prices, how did it go before, what do I hold.
  - Header: name, star, "…" menu, and what is left of the GE limit ("5 of 8 left, resets 2h14") or "limit 8".
  - One table with Buy, Sell and Profit in the same columns: "Wiki now" (bold; with the age and the volume), "Last flip" and "Average" of
    the chosen period. The average leaves when it would only repeat the last flip. Under the first: what buying the rest of the
    limit would make ("Flip the 5 left, est +1.62M"). A price of 30 minutes or older is amber, the row says "Wiki price" instead
    of "now", and there is no such estimate.
  - "Holding 2 at 14.65M" counts Flip stock only; what is kept or invested is named after it. The break-even price is rounded up,
    never down: selling at the price shown must not lose.
  - Tabs: Chart, Results (with the number of sales without a buy), GE offers. An item never traded has only the chart.
  - Results: the last 7 days, then weeks, then months; every heading has its total and folds, one row opens at a time for its exact
    figures and what can be done with it. Parts of one offer are one row. A part of a recipe shows where it went ("1 used for Armadyl
    godsword") without money: the profit is on the page of what was made. GE offers has the total quantities and average prices.
  - The chart uses the chart series colours below, the same as the in-game chart. The legend names only what is drawn. Your
    trades close together on one side are one mark (`ItemChart.marks`). The price axis has as many decimals as its steps need
    (`TimeSeriesChart.axisLabel`), also on the other charts. The volume band says "vol" in the axis column and its busiest bar's
    trades per bar time ("max 161 / 3h"). Stretches with no price data are hatched and labelled "no data". The hover says "no
    trade" instead of "-".
  - `./gradlew renderItem` renders it and the pages behind it over a real ledger (`ItemScenes`); `renderItemView` renders its loading,
    error and empty states.
- **Colour roles: each hue has exactly one meaning** (`Theme.GAIN / LOSS / SELECT / WARN / INFO / NEUTRAL`, the
  same roles in the Data screen, which uses `Theme` and `FlatButton` too, and the in-game `SlotFace` /
  `Palette`; Settings shows the key):

  | Role | Colour | Used for | Never used for |
  |---|---|---|---|
  | `GAIN` / `LOSS` | bright green / red | signed amounts only (+1.20M, -46.0K), and red for a failure message | states, counts, cards, buttons, categories |
  | `SELECT` | brand orange | what you selected or focused: tab underline, chosen chip, radio dot and outline, opened-row edge, stepper's current step | text, warnings |
  | `WARN` | amber | needs a look: the heading of those offers, stale price, long-held, missing buy, sales to review and the Profit tab badge, "review and confirm" | errors, selection |
  | `INFO` | blue | information and links: "checking…", info cards, text links, primary buttons, the "Recommended" tag | money, warnings, states |
  | `NEUTRAL` | grey / white | confidence (dot meter), history kinds, holding buckets, labels and secondary text | — |

  **The states of an offer** have hues of their own, muted ones, in one place: `SlotLook` (shape, colour and the colour of
  the words). Slots, session box, tooltips, sidebar rows and the list in Settings all draw from it, so changing a colour there
  changes it everywhere. An amount never takes a state's colour: a loss on an overcut offer is red, an estimate grey.
  `SlotLookTest` holds the shapes apart, the colours apart for red-green colour blindness, and the words readable.

  | State | Shape | Colour | When |
  |---|---|---|---|
  | outbid, undercut | arrow down | red | the wiki price moved past the offer |
  | in range | two bars | blue | between the two wiki prices |
  | overcut | arrow up | green | a buy above both wiki prices, a sell below both; idle wins over it |
  | idle | moon | lilac | nothing filled for the time set in the settings |
  | finished | tick | gold | waiting to be collected |
  | no wiki price | question mark | grey (the game's own border) | nothing to compare with |

  Consequences: a card is never tinted by its money (the item page's Holding card is neutral, only its P/L number is
  coloured); before → after previews are plain text with the changed value bold; the profit bars are green above the line and red below it,
  and today's label is brighter (not the selection orange); toasts are neutral; the watchlist star is neutral. Changed after the iteration-2 and iteration-3 reviews (gold, blue, green and red each carried 3-5 meanings).

  **Chart series** (item chart, in-game offer chart; `CustomColors.CHART_*`): chart-only hues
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
- **One name for the old system: "1.x".** The 1.x file, 1.x history, "marked 1.x".
- **Secondary text.** `Theme.MUTED` / `DIM` / `LABEL` are #b0b0b0 (about 7:1 on `BG` and `CARD`). Row sub-lines use
  the small font; metadata lines hold at most three items, the rest goes to the tooltip.
- **Toast placement.** The toast sits at the bottom of the panel, not inline in the list, so it never pushes rows
  down.
- **First launch.** One card on top of the Trade tab, with one title that answers "is my history here?". The guide (where is it
  now, new in 2.0) is open while there is nothing else to look at and folded above somebody's offers, so the slots stay near
  the top. "Got it" ends it.
- **Tabs on drill-ins.** The tabs stay on drill-in pages, and beside a search, without the underline: a
  press goes back to that tab. The GE chip takes the search's place beside them.
- **In-game options.** Settings opens RuneLite's own page of the plugin (`FlippingPlugin.openPluginSettings`); what it holds isn't
  copied into the sidebar, so every option has one place (`w9-settings.md`).
- **osrs.cloud, Backup and data.** The osrs.cloud page starts with a `StatusCard`: how it does, what to do about it; then a switch for each
  account of this computer (`CloudAccounts`; also above "Sign in", so the names are read before anything is sent) and for each
  thing sent. Backup and data has a `SettingRow` for each thing to do, which does it or unfolds what it needs, one at a time; the pressed row
  says what is running. A row whose title ends with "…" opens a window and has no arrow.
