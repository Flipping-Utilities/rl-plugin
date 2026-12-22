# W11 spike: where the offer setup strip goes

**Question.** The 2.0 offer setup strip (price/quantity chips + the outcome line) should preferably sit on the GE
"Set up offer" panel itself, so the values are visible before the user opens the price box. Is there room, and where?

**Answer.** Yes, but only in the bottom band beside Confirm. The strip therefore has two placements:

| Mode | When | Chips | Outcome line |
|---|---|---|---|
| Panel | setup panel open, no prompt | up to 6: 2×2 right of Confirm, 1×2 left of it (after the Back arrow) | in the free right part of the total-price bar |
| Chatbox | price/quantity prompt open | one row along the top of the chatbox (all chips of that prompt) | bottom line of the chatbox, with the market line under the chips |

Renders: [panel sell](renders/w11/03-offer-panel-sell.png), [panel buy](renders/w11/06-offer-panel-buy-repriced.png),
[prompt sell](renders/w11/04-offer-prompt-sell.png), [prompt buy](renders/w11/05-offer-prompt-buy.png).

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
≈150×62 right of it. Two rows of 27 px chips fit; chips are 64–73 px wide, enough for "15,209,999" in the small font
once the key badge is dropped (hotkeys only work while the prompt is open, so the panel chips don't show keys).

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
- **Panel:** a chip click only queues the value (the chip turns gold, and the outcome line shows what it would give).
  It's typed in when the user opens that prompt themselves. This is how 1.x's price chart click already worked.
- **Re-price** (outbid slot): marks the slot. When the user opens it, picks Modify offer and opens the price box, the
  undercut price is typed in.
- The plugin never clicks, opens menus or interfaces, presses Enter, or confirms an offer. `GeClient.setPromptValue`
  is the only write, and it's documented there.

## Robustness

Placement is computed every frame from the widgets actually on screen (`StripLayout`, unit tested on the cache
geometry). The band starts below the lowest "N coins" text in the panel, and every visible widget with an action in
the band (the Back arrow, any new button) is avoided. If Jagex moves things, the strip gets fewer rows or none rather
than covering a button. The chatbox placement doesn't depend on the panel at all.

## Legibility rules (UI polish, after the iteration-0 review)

- **Colours by surface (`Palette`).** Text on the beige opaque chatbox and GE search uses OSRS's chat colours
  (`#004E00` gain, `#800000` loss, black, `#5A5040` muted, no shadow). The HUD, the strip plates and the transparent
  chatbox keep the bright set with a shadow. `Palette.chatbox(client)` picks by the "Transparent chatbox" setting, so
  chat flip lines and the search line are 4.5:1 or better on either. Disabled chips use `#A09888`.
- **Every number says what it is.** The search line reads `margin +95.8K · 5 left · last +1.01M`.
- **Hotkeys.** Every key is the same badge on its chip (underlined letters read as stray underlines), and the
  market row says once what they do ("Press O, P, E, T or U to fill"). A chip with no value for the item ("Last
  sell" before any sale) is left out; its key stays bound. The default key set is unchanged (it is the user's data
  and matches 1.x).
- **Slot tooltip (`SlotTooltip`).** Drawn by the slot overlay, anchored under the hovered slot (above it when there is
  no room), clamped to the canvas and wrapped at 320 px, so it never covers that slot's Re-price tag or runs off screen.
- **Panel outcome.** The "Sell 2 @ … = +511,600" line sits in its own plate, right-aligned in the total bar, at least
  14 px from the game's total.
- **Chart markers.** Fill dots are inset by their radius + 2 px, so "your offer, just now" stays whole at the edge.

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
  while logged out (`Quality.OFFLINE`, fill range from the last logout); they wait in `GeRecorder` until the
  tracker is ready (its `session.json` is read on the ledger thread), then are applied in order.
- **`v2.runtime.GeRecorder`** decides when an event counts and for whom: logins, logouts, hops, what waits for the tracker
  or for 2.0 to start, seasonal worlds (their GE is ignored), and the GE read 3 s after login, which also brings in the
  slots when the plugin is turned on while logged in (no event is sent then). `OfferRecordingTest` runs it against a
  simulated game, single situations and random play: every unit seen is journaled once.
- **An order begun elsewhere.** A 1.x client on the profile, or another PC, can have recorded the first part of an order.
  Its trade is open in the journal but unknown to this profile's coalescer; a slot that continues it (same slot, item,
  side, size and price, never less filled) adopts it (`AccountRuntime.Player.adoptOpen`), so its first units count once.
  The tracker then takes over the trade's id, and `session.json` remembers the pair (`aliases`).
  - **Known limit:** 1.x doesn't save the listed price. An order it began, cancelled and listed again while logged out
    (same slot, item and size), is told apart only when what the first one paid rules the new price out (a buy never
    costs more than listed, a sale never brings less). Otherwise the two count as one order and the first one's units are
    lost. It can only happen right after a 1.x client was used, and the other guess would count units twice
    (`OfferRecordingTest.anOfferFrom1xListedAgainWhileLoggedOutIsToldApartByWhatItPaid`).
- **Trade ids.** Minted when an order is seen being placed, or first seen with fills; restored from `session.json`
  across restarts. An event continues the slot's order only if it is the same order (item, side, size and listed
  price when both are known, fills and spent never go back, not finished); a new order in a slot never takes a finished order's id. A fill that races a
  cancel (same price, within 2 ticks) still continues it. The runtime's coalescer continuation
  (`AccountRuntime.Player.continued`) is the backstop when the tracker lost an order (no session file); it and the
  login reconciliation also leave an order listed at another price alone (cancelled and listed again on mobile).
- **Limits** are counted from what 2.0 recorded, not kept: `V2Runtime.recentBuys` (the account's journal of the last
  48 hours, then every line written or followed, plus the fills the coalescer still buffers) gives the buys, and
  `v2.live.BuyWindow` the running 4 h window. **Session**: start and active time (counted while an offer is active and logged in, as 1.x did), kept
  across restarts until "Reset session" (`GeRecorder.resetSession`).
- **`v2.live.LedgerLiveProvider`** (replaces `V1LiveSnapshotAdapter`, `LedgerLiveOverlay`, `OpenLotReplay`):
  positions are the ledger's flip-pool open lots (Investments and Kept left out), last buy/sell, chart dots and the
  last flip come from `LedgerSnapshot.lastPrices` (hot window: the last 2 months), the session's profit from the
  ledger's transactions closed since the session start. The snapshot is keyed by **account hash**. [Flip] lines: the
  live loop reports each finished sell; once the ledger has that trade, its transactions make the `SaleResult` (units
  no transaction covers are the missing buy), reported once; one the ledger never records is dropped after 60 s.
- **Options** come through `v2.ingame.LiveOptions` (`LiveLoop.setOptions`); the default is
  `v2.settings.ProfileOptions` (accountwide.json as a JSON tree, set with `LiveLoop.setOptions`).
- A login during a hardcore/regular history switch waits for the new runtime (`GeRecorder.resume`): the
  tracker starts from the account's `session.json` and the runtime gets its login, instead of an empty tracker.
- The 1.x pipeline (`NewOfferEventPipelineHandler`) still runs for its in-memory copy (classic panels, the sidebar's
  1.x source, sync v1); nothing live reads it.

## To confirm in the W6 live smoke test

- [ ] The total-price text is a dynamic child of `SETUP` matching `^[\d,]+ coins$`, and its bar ends above y≈193.
- [ ] The chips don't cover anything in fixed, resizable, and stretched mode (mouse hit-testing in stretched mode).
- [ ] The prompt modes are 30 (price, long input) and 7 (quantity), and Modify offer opens the same panel.
- [ ] The slot footer (bottom 13 px of each 115×110 slot) doesn't hide the game's price text; otherwise turn the
  footer off by default.
- [ ] GE search results are background, name, icon triples (the same layout RuneLite's GE plugin assumes), and the
  search line fits below the name.
