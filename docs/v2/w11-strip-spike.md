# W11 spike: where the offer setup strip goes

**Question.** The 2.0 offer setup strip (price/quantity chips + the outcome line) should preferably sit on the GE
"Set up offer" panel itself, so the values are visible before the user opens the price box. Is there room, and where?

**Answer.** Yes, but only in the bottom band beside Confirm. The strip therefore has two placements:

| Mode | When | Chips | Outcome line |
|---|---|---|---|
| Panel | setup panel open, no prompt | one per line, name left and exact value right: prices right of Confirm (4), quantities left of it, after the Back arrow | on top of Confirm |
| Chatbox | price/quantity prompt open | one row along the top of the chatbox (all chips of that prompt), the market line under it | bottom line of the chatbox, for the number that is typed |

`./gradlew renderInGame -Pout=<dir>` draws every surface over a rebuilt game screen (`GameScreen`: the widgets where the game's own
scripts put them, the real overlays on top). With `-Part=<dir of decoded game sprites>` it uses the game's art; that art and renders with
it stay out of this repository.

## Method (about half a day)

- Dumped interface 465 (GE offers) from the local game cache (`~/.runelite/jagexcache/oldschool/LIVE`) with
  RuneLite's cache library: static widget ids, positions, sizes, actions. Script in `scratch/w11-spike/Dump.java`
  (outside the repo).
- Measured the real panel on the `images/editor.png` screenshot (1.85× scale) for the parts the cs2 scripts build at
  runtime (quantity/price rows, total bar), which the cache dump can't show.
- No login: the dynamic layout has to be confirmed in the W6 live smoke test (checklist below).

## Geometry (window-relative, from the cache)

| Widget | Id | Box |
|---|---|---|
| GE window (`CONTENTS`) | 465:1 | 484×304 |
| Back arrow (`BACK`) | 465:4 | (17,257) 30×23, action "Back" |
| Setup panel (`SETUP`) | 465:26 | (6,40) 472×258 |
| Item description (`SETUP_DESC`) | 465:27 | (165,25) 284×64 inside the panel |
| Separator graphic (`SETUP_GRAPHIC4`) | 465:31 | y 178, 472×32 |
| Confirm (`SETUP_CONFIRM`) | 465:30 | (160,209) 152×40 |
| Total-price bar (dynamic) | — | ≈ y 171–190, measured on the screenshot |

Everything above y≈193 is taken by the game (offer type, icon, description, quantity and price rows with their
buttons, total bar). Below it, beside Confirm, the panel is empty: ≈110×62 left of Confirm (after the Back arrow) and
≈150×62 right of it. Four 14 px lines fit, 1 px apart, wide enough for "1,598,000,001" beside its name. The panel chips don't show keys:
hotkeys only work while the prompt is open.

**Text.** The RuneScape fonts draw their letters 2 px above the baseline, so a baseline guessed from the box or from
`FontMetrics` is off. `Letters` centres by the height of a capital (8 px small, 10 px regular and bold); every in-game text gets its
baseline there, and `InGameTextTest` counts the pixels.

## Options considered

1. **Panel bottom band (chosen for the panel).** Visible as soon as the offer screen opens, next to Confirm, covers
   nothing.
2. **Chatbox (chosen while the prompt is open).** 1.x drew its red "set to…" lines there; it's where the eye is while
   typing, and there's room for every chip of that prompt plus the market line.
3. A panel docked to the right of the GE window: rejected. It covers the game view in fixed mode and lands in random
   places in resizable mode.
4. Rewriting the game's widgets (adding buttons inside the panel): rejected. It's fragile against cs2 rebuilds, and an
   overlay makes the automation boundary easy to see.

## Interaction (and the automation boundary)

- **Prompt open:** a chip click or hotkey types the value into the prompt the user opened. The user presses Enter.
- **Panel:** a chip click only queues the value (the chip and the game's own "..." button light up, and the outcome line shows
  what it would give; a second click drops it). It's typed in when the user opens that prompt themselves. This is how 1.x's price chart click already worked.
- **Re-price** (outbid slot): marks the slot. When the user opens it, picks Modify offer and opens the price box, the
  undercut price is typed in.
- The plugin never clicks, opens menus or interfaces, presses Enter, or confirms an offer. `GeClient.setPromptValue`
  is the only write, and it's documented there.

## Robustness

Placement is computed every frame from the widgets actually on screen (`StripLayout`, unit tested on the cache
geometry). The band starts below the lowest "N coins" text in the panel, and every visible widget with an action in
the band (the Back arrow, any new button) is avoided. If Jagex moves things, the strip gets fewer rows or none rather
than covering a button. The chatbox placement doesn't depend on the panel at all.

## What the game shows, and the sidebar's words

- **One source.** A slot (`SlotFace`, `SlotTooltip`), its border (`SlotStateDrawer.border`), the quick-look tooltip, the idle/outbid chat
  lines and the notifications take their words and figures from the sidebar's own `SlotRow` + `OfferText`; the session box from
  `SessionText`; numbers from `UiFormat`. Change a word there, and it changes in both places.
- **A slot** has a shape and the time since the last fill in its title, and on its progress bar one figure: how far the wiki price moved
  past it ("by 12.0K"), else what it makes ("+972K if sold", "est +21.0M", "made +1.01M") or why that is unknown ("missing buy", "no wiki
  price"). The bar's fill goes on in a thin line below; the game's price, the item and the name stay clear.
- **Borders:** the colour of the offer's state, the game's own without a wiki price. One set of images (`ge-sprites/yellow`), coloured by
  `GeSpriteLoader.Border` from `SlotLook`, which also has the shapes (see "The states of an offer" in sidebar.md).
- **Buttons and price rows** are slabs of the interface's stone (`Stone`): raised, lighter under the mouse, pressed in once chosen.
- **Nothing made up.** An old wiki price shows its age and no exact distance; a sale of more than is held says "1 missing buy" instead of a
  part of the profit; a buy at an unknown price makes the profit unknown, not higher; "est" for a buy, "if sold" for a sell.
- **"buy on its way"** stands where "missing buy" would as long as the buy can still be recorded (`BuysOnTheWay`, below), and nothing has
  to be pressed for it to be right again.
- **The tooltip** (`SlotTooltip`) stands under the slot (above it when there is no room), inside the canvas; the last line says what a
  re-price makes. Nothing is shown and nothing can be pressed under an open menu, and only the left button presses (`ClickOverlay`).
- **The session box** isn't drawn while the GE window lies over its place (fixed mode).
- **Search line:** margin, limit left, last flip, as many as fit. The margin is grey when the price is old or the limit is hit. A name on two
  lines keeps the room; the margin goes beside its last word when it fits.
- **Colours by surface (`Palette`).** Text on the beige opaque chatbox and GE search uses OSRS's chat colours (`#004E00` gain, `#800000` loss,
  black, `#5A5040` muted, no shadow); the rest has the sidebar's colours with a shadow. `Palette.chatbox(client)` picks by the "Transparent
  chatbox" setting, so both are 4.5:1 or better.
- **Hotkeys.** Every key is a badge on its chip in the prompt. A chip with nothing to fill in ("Last sell" before any sale, no limit left)
  is left out; its key stays bound.

## Drawing costs

Overlays run every frame, so each surface is kept as an image (`ChartLayer`) and drawn again only when what it says changes; words are worked
out once a second at most, or when a new snapshot comes. `./gradlew renderInGame -Pbench` prints time and bytes per frame. No surface reads a
file or the network while drawing.

## Live pipeline (2.0, no 1.x data)

```
GrandExchangeOfferChanged ─► GeRecorder.offerChanged ─────► GeOfferTracker (client thread, one per login)
                                                               │ Result: trade snapshot, quality, slot, completedLive
                     ┌─────────────────────────────────────────┼────────────────────────────┐
                     ▼                                         ▼                            ▼
   V2Runtime.observe (ledger thread: coalescer, inbox)   LiveLoop.onTracked          session.json (saveSession)
                     │                                   slots, [Flip] wait,
                     ▼                                   completion notification
   LedgerSnapshot (positions, recent, lastPrices), recentBuys ─► LedgerLiveProvider (own thread) ─► LiveSnapshot ─► surfaces
```

- **`v2.live.GeOfferTracker`** screens what the game sends, as 1.x's pipeline did: seasonal worlds (in
  `V2Integration`), empty slots before login, the duplicate of every event, the redundant event before a completion,
  and an empty slot after login clears it (a collect). Empties while the game isn't logged in (a world hop, a loading
  screen) aren't collects (`GeRecorder.offline`, as RuneLite's GrandExchangePlugin); should one get through,
  the slot's order is remembered and the order the game sends again takes it back, so a finished uncollected order is
  never journaled twice. A few seconds after login the tracker drops the orders of slots the GE shows empty
  (collected while logged out), so session time stops counting. Events before the login completed, or at its tick, happened
  while logged out (`Quality.OFFLINE`, fill range from the last logout).
- **`v2.runtime.LoginTracking`** has the tracker of a login while the ledger thread reads its `session.json`: events are
  tracked and recorded there, in order, and the client thread takes the tracker over once that is done with all of them.
- **`v2.runtime.GeRecorder`** decides when an event counts and for whom: logins, logouts, hops, what waits for
  2.0 to start, seasonal worlds (their GE is ignored), and the GE read 3 s after login, which also brings in the
  slots when the plugin is turned on while logged in (no event is sent then). `OfferRecordingTest` runs it against a
  simulated game, single situations and random play: every unit seen is journaled once.
- **Trade ids.** Minted when an order is seen being placed, or first seen with fills; restored from `session.json` across
  restarts. What continues which order: storage.md, "The same order?".
- **Limits** are counted from what 2.0 recorded, not kept: `V2Runtime.recentBuys` (the account's journal of the last
  48 hours, then every line written or followed, plus the fills the coalescer still buffers) gives the buys, and
  `v2.live.BuyWindow` the running 4 h window. **Session**: start and active time (counted while an offer is active and logged in, as 1.x did), kept
  across restarts until "Reset session" (`GeRecorder.resetSession`).
- **`v2.live.LedgerLiveProvider`**:
  positions are the ledger's flip-pool open lots (Investments and Kept left out), last buy/sell, chart dots and the
  last flip come from `LedgerSnapshot.lastPrices` (hot window: the last 2 months), the session's profit from the
  ledger's transactions closed since the session start. The snapshot is keyed by **account hash**. [Flip] lines: the
  live loop reports each finished sell; once the ledger has that trade, its transactions make the `SaleResult` (units
  no transaction covers are the missing buy), reported once; one the ledger never records is dropped after 60 s.
  A line can't be taken back, so one with a missing buy waits while that can still come.
- **`BuysOnTheWay`** (`V2Runtime.buysOnTheWay`, made by `BuyWaits`) says which buys the ledger can still get. All of the
  account's: it is being upgraded or rebuilt, its offers wait for another PC's lines, or a login's pull goes on after
  those 15 s. One item's: the buy is in the ledger thread's queue, waits for the player lease or a write, or is in the
  inbox. For an offer being set up, also an item's running buys, if they have the units that are missing. Read it **before** the ledger's snapshot: a buy that
  lands in between shows as both, never as neither. It always ends: a pull and a line in the inbox count for 2 minutes.
  The item page ("buy on its way" row) and the review (`Options.buyMayCome`) ask the same for sales since the login.
- **Options** come through `v2.ingame.LiveOptions` (`LiveLoop.setOptions`); the default is
  `v2.settings.ProfileOptions` (accountwide.json as a JSON tree, set with `LiveLoop.setOptions`).
- A login during a hardcore/regular history switch waits for the new runtime (`GeRecorder.resume`): the
  tracker starts from the account's `session.json` and the runtime gets its login, instead of an empty tracker.

## To confirm in the W6 live smoke test

- [ ] The total-price text is a dynamic child of `SETUP` matching `^[\d,]+ coins$`, and its bar ends above y≈193.
- [ ] The chips don't cover anything in fixed, resizable, and stretched mode (mouse hit-testing in stretched mode).
- [ ] The prompt modes are 30 (price, long input) and 7 (quantity), and Modify offer opens the same panel.
- [ ] The figure sits on the slot's progress bar (75 px below the slot's top, 13 px high) in every mode.
- [ ] GE search results are background, name, icon triples (the same layout RuneLite's GE plugin assumes), and the
  search line fits below the name.
