# v2 storage (W1)

Package `com.flippingutilities.v2.storage`. Journals of the records in [records.md](records.md), one store per
account, crash safe, readable by 1.x users' rollback path. No new dependencies; RuneLite's `Filepath` sandbox for
every file access, Gson tree API only (no `new Gson()`).

## Layout

```
<plugin dir>/                      game root (osrs; the hardcore folder is its own root)
  <rsn>.json                       v1 files: left in place, frozen at the upgrade (written only by the escape hatch)
  accounts/
    profile.jsonl, profile.lock    profile journal: account groups (grp)
    primary.lock, primary-request, journal.seq, folder-op, .clients/   several clients (multi-client.md)
    <accountHash>/
      account.json, account.json.bak  account state: account record, migration, v1 link, live seed, health counters (.bak: the previous version)
      account.lock                 byte 0: writer lease, byte 1: read/append guard, byte 2: player lease
      inbox-<n>.jsonl, inbox.ack   what the player recorded, and how far the writer journaled it (multi-client.md)
      journal-2026-12.jsonl        current month (append-only, plain)
      journal-2026-11.col          closed ("sealed") month: the same lines as columns, see "Closed months"
      index.json.gz                per closed month: size, items with their totals, what it can settle (changes on seal)
      lots.json.gz, totals.json.gz   W2 derived state (open lots + engine state; per-month totals), same position or rebuilt
      dead-<n>.json.gz             positions of journal lines sync replaced, when there are over 1,000 (below)
      order-ids.json.gz            the 1.x file's ids of orders from before March 2022 that another PC sent under other ones (sync.md)
      slots.json                   fill coalescing buffer (active trades, unflushed fills); not fsync'd
      session.json                 player-owned: last logout/seen, the GE tracker's slots, limit windows, session (below)
    <hash>.building-<ms>/          a conversion or restore being built (swapped in atomically)
    <hash>.before-restore-<ms>/    what a restore replaced; <hash>.replaced-<ms>/ what stood in the account's place during a swap
    <hash>.before-claim-<ms>/      what the account had before it took over a 1.x file (w3-migration.md, "A file under an old name")
    <hash>.before-unclaim-<ms>/    what it had before it gave that file back ("Giving a claimed file back" there)
    <hash>.rebuild-<ms>[-n]/       the history a rebuild moved aside, until its backup is read back (Copies 2.0 removes)
    stars.json, stars.lock         starred items per account (`StarStore`: read, changed and replaced under the lock)
    <hash>.old-format-<ms>/        a history of a 2.0 test build whose closed months nothing reads any more (never deleted)
    .pending/<hash>/<clientId>.json  offers of an account not open in that client yet (upgrading, rebuilding, read-only)
    .backups/                      automatic backups (RollingBackups)
    .1x/<hash>.json.gz             the account's 1.x file, compressed once nothing uses it (V1Archive, below)
    .1x/<hash>-<ms>.json.gz        a copy whose file was put back; <hash>-<ms>-since.json.gz: a file 1.x started meanwhile
    .1x/kept-<hash>-<ms>.json.gz   a copy of a file the account couldn't take over after all, when that file is gone; never read
    .1x/claimed-<hash>-<ms>.json.gz  a file under an old name as it was when the account took it over; never read, never deleted
    .1x/own-<hash>-<ms>.json.gz    the account's own file as it was then: a rebuild reads both; never deleted
```

`<ms>` is the clock's time, or the last such folder's of the account with one more `-n` when the clock was set back since: the names
give the order they were made in (`Asides`), and after a crash the last one is put back.

Nothing v2 is written at the game root except `*.special.json` files (`selfcheck.special.json`, the recipe catalog):
1.x lists every other `*.json` there as an account, so a rollback must not find new ones (`V1FilesTest` lists every
game-root name and checks it against 1.x's rule). Folder names containing `.` are never accounts.

**Dead lines** (`JournalLedgerStore.DEAD`: results the site has under another id, or refused) stay in the journal, and no read returns
them. `account.json` lists up to 1,000 of them, because it is written after almost every trade. With more, all go to a new
`dead-<n>.json.gz` and `account.json` names it (`deadFile`). The file is there before the state that names it, and the two before it stay
for `account.json.bak`. If it can't be read, sync pulls the account's history again and compares it (`LedgerSync.reconcile`).

## Guarantees

- **Appends are one write under the exclusive guard**, so a crash leaves at worst a torn last line. The next writer
  (or the lease holder on start) repairs it: a last line that is a whole JSON object only missing its newline gets the
  newline; anything else is copied in full (streamed, any size) to `<file>.torn-<ms>`, then cut. Every whole line stays.
  Journals, inboxes and `profile.jsonl` share this policy (`JournalFile`).
- **An order's units are never less than its line says.** A fill that needs a recalculation is written after the order's line, so a kill
  in between leaves an order whose fills lack units. `slots.json` has them from before both lines, and the next start writes them
  (`FillCoalescer.recover`). When that file is gone or older too, the next offer that shows the order does: one that waited in a file, or
  the GE's (`FillCoalescer.complete`). Not when the order's last line is another PC's, nor while a pull runs or has overtaken fills of
  the order that aren't settled yet (sync.md): those fills come from the site. What was seen then stays in `slots.json` and is looked at
  after the pull, or at the next start.
- **Nothing is ever dropped**: a closed month gives every line back byte for byte, unknown kinds and unreadable lines
  included; there is no other compaction. Positions (`monthOrdinal << 40 | offset in the month's stream`)
  never change, with one exception: right after a v1 conversion, before the engine reads the account, `Repartition`
  rewrites the folder once so transactions sit in the months of their facts (see W3 below). It keeps every line's
  bytes except the arrival of the transaction lines it moves.
- **Sealing is crash safe at every step** ([Closed months](#closed-months), tested by crashing between each one, with and
  without the index).
- **A history is never replaced by an empty folder.** A folder is replaced in two renames, and a client can create it again in between
  by saving a file of the account. A folder without a month next to one that has some isn't the account (`Dirs.isThere`): it goes to
  `<hash>.replaced-<ms>` and the swap is tried again (up to 5 times; each rename also waits up to 2 s for a program that holds a
  file). If it still fails, the old folder goes back, at the latest at the next start, and an upgrade whose history isn't in place
  has failed (`Migrator.fileByMonth`), and the next start tries it again (`V2Runtime.retryNotInPlace`). What was recorded in such a folder reaches the history, once (`Replaced`): its orders wait as
  offers in `.pending/<hash>`, its `session.json` counts when it is newer.
  A rebuild or a restore that stopped between its renames is put back at the next start, or by the client that takes over
  (`V2Runtime.recoverAside`), unless the account was deleted since. When neither the new folder nor the old one can take the place,
  the account is closed: its offers wait, and its folder is tried again every minute (`bringBackAside`). Nothing opens an empty one, or
  upgrades its 1.x file again, also when the next start can't move it either (`closedForNow`). What stood beside an account when it was
  deleted is never put back (`DeletedAccounts.wasDeletedWith`: told by name, not by time).
- **Damage costs only what is damaged**: a closed month is made of row groups of up to 4,096 lines, each with its own
  CRC, so a damaged spot hides its own group only, and the other lines keep their positions; an unreadable `account.json` falls back to
  `.bak`, and an unreadable copy is kept as `<name>.unreadable-<crc>` before anything overwrites it;
  `index.json.gz`, `lots.json.gz`, `totals.json.gz` and `slots.json` are rebuilt from the journal.
- **Several clients** ([multi-client.md](multi-client.md)): the profile's writer holds every account's writer
  lease and is the only process that appends to journals and writes derived state. The client where an account is
  logged in holds its player lease and records into its `Inbox` (whole fsync'd batches, one writer per file). Other
  stores follow: `poll()` returns lines appended elsewhere once each, even when a seal races it (following is by
  stream offset), and marks where following starts from the month index, without decoding sealed months. A store
  that doesn't hold the lease re-reads `index.json.gz` when the writer changed it (a seal), so its offsets and appends
  never use a stale merged prefix. Taking a lease re-reads `account.json`/`index.json.gz` when another client wrote them
  meanwhile. A store marked `setFollowing(true)` never takes the lease quietly (the engine's derived-state save).
- **Corruption is counted** (`StorageHealth`): malformed lines, unknown kinds, invalid records, torn tails, damaged
  months, rebuilt indexes, unreadable state/lots, stale temps, newer schema, unreadable v1 files, recovered fills, failed
  seal checks. Line events count once per line per session; totals persist in `account.json` (`health`).
  `corruptionEvents()` is the number for the W10 self-check.
- **A newer schema is never written over**: a header, index or state with a newer version makes the store read-only. So
  does a month in a format this build doesn't know (a newer `.col` version, a month file with another extension): the
  account says "Written by a newer version" instead of showing a history with a hole. Copies people and tools leave
  (`.bak`, `.old`, `.partial`, `.damaged-<ms>`, `Months.COPY_SUFFIXES`) are ignored.
  `account.json` without `v` counts as the oldest schema. Derived files (`lots.json.gz`, `totals.json.gz`) in a newer format
  are ignored and rebuilt; a newer `slots.json` is kept as `slots.json.newer` and its fills recovered from the journal.

## session.json (player-owned, live tracker)

`accounts/<hash>/session.json` belongs to the client where the account is logged in (the **player lease**, byte 2 of
`account.lock`), like `slots.json` and the inbox: only `AccountStore.writePlayerFile` writes it, tmp + rename
(`AtomicFiles`), so a crash leaves the old file or the new one, plus at worst a `session.json.<n>.tmp` that readers
ignore and the writer's `Housekeeping` removes once it is stale (a player's temp may be a write in flight). Each
write reads the file, sets its own keys and keeps the others. It lives inside the account folder, never at the game
root, so 1.x (which lists every `*.json` there as an account) never sees it, and no v2 listing takes it for an account
(accounts are folders named by hash).

| key | written by | what |
|---|---|---|
| `lastLogoutAt`, `lastSeenAt` | `AccountRuntime.Player` (logout, minute heartbeat) | the bound for offline fills (multi-client.md) |
| `lv` | `SessionState.writeTo` | version of the keys below (1) |
| `slots` | the GE tracker | 8 entries, `null` or `{id, item, buy, total, price, createdAt?, seen, filled, spent, state, zero?, at?, ttff?}`: the order in the slot, its trade id, when it was placed (only when seen placed), first seen, last seen with nothing filled (`zero`), last activity (`at`, absent when it happened while logged out), ticks to first fill |
| `sessionStart`, `sessionMs` | the GE tracker | the session's start and its active time (counted while an offer is active and logged in, as 1.x did) |
| `aliases` | `AccountRuntime.Player` | `{"<tracker's id>": "<trade id>"}`: orders recorded under the id their first part has (a 1.x client's, another PC's); the newest 64 |
| `seeded` | the GE tracker | the upgrade's v1 seed was applied (once) |
| `placed` | `AccountRuntime.Player` | `{"<slot>": <time>}`: when an order was last seen being placed in each slot. All that is left of one that never filled; says that the slot was empty in between (rule 4) |
| `savedAt` | the GE tracker | when the tracker took this state (epoch ms): of a copy kept in memory and the file, the newer wins |

Writes: `V2Runtime.saveSession(hash, state)` on the ledger thread, about 2 s after the tracker changed and at least
once a minute while logged in (not fsync'd), and with the logout time in one fsync'd write at logout. Without the
lease (another client is still letting the account go) the state waits in memory and is written when the lease comes,
or kept for the next login in this client, where it is written only if it is newer than the file (`savedAt`: another
client may have played the account since; a stale copy is dropped). Reads: `V2Runtime.loadSession(hash)` at login, without the lease (the file
is only ever replaced whole). Anything unreadable is skipped and logged: a damaged file costs the restored slots,
never the login.

**Seed.** The upgrade stores the v1 file's session (`sessionStartTime`,
`accumulatedSessionTimeMillis`) in `account.json`, section `liveSeed` (`v2.migration.LiveSeed`, written by the
writer in `Migrator.finish`). The first load of the account's session applies it once (`SessionState.seededFrom`:
the tracker's own session wins) and sets `seeded`. When the account is upgraded at this very login, the
tracker starts unseeded and asks `V2Runtime.liveSeed` again after each runtime change until the account opens. The
v1 file's last offers are not the tracker's (their ids are not the history's), but the ones its history lacks are kept in the `v1`
section ("What a 1.x client records").

## API

| Class | Use |
|---|---|
| `ProfileStore(gameRoot, StoreOptions)` | `accounts()`, `account(hash)` (cached `AccountStore`), `closeAccount`, profile journal (`appendProfile`, `loadProfile`, raw `readProfileLines`/`mergeProfileLines`) |
| `AccountStore` | `tryAcquireLease()` (runs housekeeping), `append(records)` / `appendBatch(Append(record, arrivedAt, items))` (validated, all or nothing, returns positions), `loadHot(fromMonth)`, `loadRecent(n)` (tests only so far), `loadMonths(from, to)`, `loadItem(itemId)`, `loadAll`, `poll()`, `sealDue()` / `seal(m)`, `state()` + `saveState()`, `writeFile`/`readFile` (whole-file caches), `health()` |
| `FillCoalescer(store)` | `observe(snapshot, a0, a1, quality)`, `flushDue(now)` (10 s after a fill, records.md §8), `flushAll()` (logout), `recover()` (start), `openOrder` / `endOthers` / `reconcileLogin(slots, elsewhere, lastLogout, login)` ("The same order?") |
| `JournalLedgerStore(profile)` | W2's `LedgerStore`: append, loads, `saveDerived`/`loadDerived` (`lots.json.gz` + `totals.json.gz`, refused when their positions disagree, their `v` is newer, or a month before the position got lines since), profile records |
| `V1Converter.convert(profile, file, hash, name, game, extra)` | v1 file → journal (two passes, SHA-256 must match; the v1 file is only read) |
| `V1Sync(store, gameRoot, gson)` | `checkForExternalChanges()` (re-import 1.x changes), `importNow()`, `importOnce(file)`, `freeze()`, `confirm()` / `isConfirmedByUser()`, `writeNow(createIfMissing)` (the escape hatch: re-import first, then write 2.0's trades), pending deletions |
| `V1Files` | `scan(profile)` (v1 files listed exactly like 1.x, with `accountId` and link), `unclaimedFor(profile, hash, name)`, `attach(...)` (see Unclaimed files) |
| `BackupService` | `backup(profile, accounts, out)`, `inspect(source)` (the whole stream checked, nothing changed: restore preview), `restore(profile, source, only)` |
| `RollingBackups` | automatic backups in `accounts/.backups/` (gzip, fsync'd): `journal(profile, hash, reason)`, `v1File(profile, hash, file, reason)`, `v1Copy(profile, hash, sha256)`, `list`, `open` (gzip or plain), `prune` (the newest 2 readable ones per account and reason stay) |
| `V1Archive` | the v1 file kept compressed after 90 days: `prepare` / `replace`, `standsIn`, `source` (the file or the copy, for whatever reads it), `moveAll` (The 1.x file, compressed) |
| `V1BackupFile` | removes 1.x's own `<name>.backup.json` of an upgraded account (Copies 2.0 removes) |
| `CsvExporter.export(ledgerStore, account, journals, TRADES/FILLS/TRANSACTIONS, from, to, includeRemoved, out)` | RFC 4180 CSV, ISO-8601 UTC times, exact gp. A transaction row names its sell order (`sale_trade_id`), so the rows of one sale add up. A file has what is the account's own: its flips from whichever journal they are in (`journals`: `LedgerEngine.journalsOf`), each once, and none of another account's that its journal has |
| `StoreOptions` | clock, app version, fsync (on), seal grace (1 day), validate on read |

Threading: the ledger thread is the only caller (records.md §15), except `poll()` from the same thread and appends
from other processes. Calls do their IO inline.

### The same order?

The GE gives orders no id. Two sights of an offer (an event, a login, a 1.x snapshot, another client's) are one order or two by
**one rule**, `v2.model.SameOrder`, asked by everything that has to decide: the tracker (`TrackedSlot.continuedBy`), the player
(`AccountRuntime.Player`, `FillCoalescer.openOrder`), the login reconciliation (`FillCoalescer.reconcileLogin`), the 1.x import
(`V1Sync.continueOrders`), the overlay and the slot push. Two taken for one lose units; one taken for two counts them twice.

It rests on what the GE guarantees: an order keeps its slot, item, side, size and listed price; its fills and what they cost
only grow; it ends once; a slot holds one order at a time.

1. **The same id is the same order**, while its slot is watched. The tracker gives each order its own id. When an order turns
   out to be one recorded under another id, the pair is remembered (`session.json` `aliases`; `V1Sync` `aliases` for a 1.x
   client's ids).
   **An order ends once.** Across a logout the tracker keeps an id on what it saw last; the journal can know better. So the
   first look at a slot after a login always goes to the ledger, also when nothing seems to have changed, and
   `SameOrder.underItsId` compares it with the recorded order: it is that order, or something known of it (an older sight that
   waited in a file, its end shown again until it is collected), or another order. Another one is first seen now: rules 3
   and 4, and the tracker gets its id and forgets the first one's start (`RecordedAs`).
   So a sight of its end, from a file read late, isn't of an order that somebody saw running after that, or with more units
   (`SameOrder.endsOnce`), nor of one that got from fewer units to more than that at once (`V1Sync.Units`): the same was placed again.
2. **An order seen being placed, or with nothing filled, is another one than any that had fills before that** (the last time
   counts) (`SameOrder.placedAfter`). When the other was created doesn't matter: this order can have been seen starting earlier in
   another client. A 1.x file can hold one with nothing filled; it has no units, so whatever fits goes on with it.
3. **Any other is the slot's open order if it fits** (`SameOrder.fits`), else a new one. "Open" is what the journal says now, read
   again before it is used: the engine of a client that doesn't write can be behind.
4. **A slot holds one order.** Of the recorded orders, a slot can only still show the newest one, open or finished: an older one
   isn't continued, whatever its id, nor is one the tracker saw before that and nothing was recorded of. When another order is recorded in the slot, or a login shows another one or nothing, what was
   open there ended unseen: closed as cancelled with what is known, flagged `unobs`. If it shows again after all, it opens again.
   What a 1.x client saw **after** the login that found the slot without the order is another order, however alike
   (`V1Sync.endedBefore`); what it saw before that, or in the same millisecond, is the first one's.
   A login whose slots are all empty ends nothing, whoever recorded the open orders: the GE is more likely not loaded yet. An
   offer that nobody saw start, and that comes up to 90 seconds after a login found its slot without it, also at another login in
   that time, opens the order that login had ended (`FillCoalescer.endedByLogin`; for the ids the tracker gave,
   `GeOfferTracker.cleared`; the limit is `SameOrder.LATE_MS`). Offers come within a few ticks, a slow hop makes that seconds, and
   who logs out and in again because the GE looks empty needs most of a minute. Later than that, an offer with units at its first
   event was placed since and filled at once: another order.
   An order seen starting says so before its first fill (`GeOfferTracker.Result.placed`): it isn't recorded yet, but what was open
   in the slot is over from then on. Else a 1.x client that goes on with the new one would have its fills taken for the old one's.
   One that still has nothing filled at the logout, or when the client closes, is recorded then, with 0 units, when the account syncs
   (`Player.unfilled`): it can finish while nobody is logged in and be collected on another PC, which would only see an order that is
   over (6). Once per order; it ends the same way when its slot is left without it. With sync off nothing of it is recorded.
   One that a login took for over with nothing filled (its slot loaded late) counts as not recorded (`FillCoalescer.takenForOver`): it doesn't
   say that another order was in the slot, only the PC that saw it run goes on with it, and none just like it is recorded after it in that
   slot before it has units. It holds no
   units, so it is no trade anywhere: not on the item's page, in the counts, the spreadsheet, the limits or the review.
5. **A cancelled order that still grows is the same order**, within 5 ticks and without an empty slot in between: its last fill
   raced the cancel. (Not known to happen; counting it twice would be the harm.) Growing later than that, it is another order.
6. **An order first seen when it was over** (at a login) is recorded only when rule 3 finds it. Else nobody saw any of it, or it is
   journaled already: the game repeats offers until they are collected. The GE history import is for those. A 1.x file can say that
   somebody saw it run (`V1LastOffers`, below); then it is recorded.

| Case | Answer |
|---|---|
| The same offer placed again, the first ended on mobile, in 1.x or in the last session | two (2, 4) |
| Same slot and item, listed at another price while logged out | two (3) |
| An order placed in 2.0 goes on in a 1.x client, or the other way round | one (3). 1.x knows when an order was placed only if it saw that; a later start than ours makes two (2) |
| The order known here ended on another PC or in 1.x, and the same offer was placed again there, recorded there or not | two (1, 4), also when the second one shows exactly what was known of the first |
| An order seen placed here got its fills and its end elsewhere, and the same offer placed again there was over by the login | the first one as recorded there; the second one isn't recorded (6): nobody saw it run, and the other PC's lines can still bring it |
| An order with nothing filled in a 1.x file or among another PC's lines goes on here | one (2) |
| Placed on one PC, nothing filled at its logout, over by the next login on another PC | one, with all its units (2). Cancelled with nothing filled: nothing |
| The same, but the first PC crashed, was closed while offline, or logged out before its login had the other PCs' lines (some seconds), and wasn't played since | nothing (6): the second PC doesn't know that anybody saw it run |
| The same, but the first PC logged in once more with nothing filled yet, the game sent that slot after the login was complete, and it was taken for over | nothing (6): the site keeps that end, and one more line of it would be one more order for a PC that sees it finished |
| Nobody recorded how it ended, but another PC or 1.x recorded the one after it | two (4): the first one ended unseen |
| It ended elsewhere and waits to be collected | one (1) |
| Two PCs recorded it, each under its own id, because the second didn't have the first one's lines | two, and one once the account's writer has both (sync.md, "One order, two PCs") |
| It ended in 2.0, waits to be collected, and a 1.x client shows it; or the other way round, once or several times | one (1) |
| The same offer starts right after the login, before the GE is read (3 s) | two (2, 4): for the read's reconciliation a slot an order started in since the login is empty |
| The same, nothing of it fills, the client closes within those seconds, and a 1.x client goes on with it | two (4): the start alone ended the first one |
| Placed in 1.x with nothing filled, or found there part-filled, and over by the next login in 2.0 (the Hub updates the plugin overnight) | one, recorded (6), after an upgrade as after any visit to 1.x. Cancelled with nothing filled: nothing |
| The same, and the order before it in the slot was just like it | two (2) |
| An order part-filled at the upgrade ends in 2.0, 1.x drops it from its file, and the account is rebuilt | one: a trade the file lacks is carried over whole, with what the upgrade read of it |
| An order placed in 2.0 went on in a 1.x client, and the account is rebuilt from the 1.x file | one: the file's ids of 2.0's orders (`aliases`) are read as those orders' (`V1Source.orderIds`) and kept for the next import |
| An order is deleted while it runs (in 2.0, on the site or in 1.x), and fills further, also after a rebuild | one, and it stays deleted. What it fills is recorded: bringing it back on its item's page brings all of it |
| An offer that waited in a file is older than what its slot has now | recorded, and it ends nothing that came later |
| 2.0 went on with an order before it read the 1.x file that has it: the file was locked, or waited for a login under another name | one: the order 2.0 had in the slot when 1.x looked, or the first one it saw there since, if that was running already with as many units or more, and nothing came after it in the file (`V1Sync.wentOn`; a claim asks the same, `V1OpenOrders.goesOn`) |
| The same, but in the file the order had ended, and 2.0 saw it run or fill further since, or saw only fewer units | two (1): it was placed again. When 2.0 had the first one already, the first one's units are the file's, and 2.0's order is the second one from there on, also when both completed (2.0 looked next when the second had fewer units than the first one's end: `V1Sync.wentPast`) |
| The same, and 1.x or 2.0 saw something else in the slot in between, also when nothing of that filled | two (4): 1.x's `lastOffers`, and `placed` in `session.json`, say so |
| The same, but the first one ended on mobile, the next one was placed there too, and no client saw the slot in between | **one, and the first one's units are lost.** Nothing tells them apart, and one order that went on is the usual case |
| The same, but the order was over when that login showed it | one, and what filled after 1.x's last look is missing: nobody could say that it had run (6) |
| 1.x saved its file again while a login waited for the other PCs' lines | one: what that login showed is older than the file, and judged as such (`V1Sync.lastLook`) |
| It went on in 1.x and ended on mobile; a login in 2.0 finds the slot empty or with another order; then the same offer is placed in 1.x and gets further | two (4) |
| The offers of a login come only after the GE was read, or only this one's does | one (4) |
| The same, and the player logs out and in again before it came | one (4), within the 90 seconds. Later: two, its units so far count twice |
| It ended on mobile and a login found the slot without it; hours later in that session the same offer is placed, and its first event has units already | two (4) |
| The same, placed within 90 seconds of that login | **one, and the first one's units are lost**: it looks like an offer that comes late. An offer whose first event has nothing filled is always another one (2) |
| It ended on mobile, and nothing else was in the GE: every login finds all slots empty. Then the same offer is placed on mobile or in 1.x and gets further | **one, and the first one's units are lost**: an empty GE ends nothing (4), so the first one is still open here. The other guess would count every order twice whose GE loads late |
| This PC's clock is set back between two looks at an order | not known: what was seen before the change can seem later than what comes after it. Some of its units can count twice then, or be missing |
| Only this one's offer comes late, and the player leaves before it does and goes on in 1.x | not known: two |
| The clock of the PC with the 1.x client is ahead of the one with 2.0 | one, unless it is so far ahead that what 1.x saw before the login seems later than it: the lead has to be more than the time between the two. Then what it saw counts twice; if its file is read only after the login, what filled since is missing. The same with 2.0's clock ahead, and when the order had ended in 1.x before the login. No tolerance covers it (`SameOrder.RACE_MS` is for a fill that races a cancel) |
| Filled further while logged out, the tracker's state lost | one (3), with its first creation time |
| 1.x's order cancelled and listed again while logged out, same slot, item, size | **not always known.** 1.x doesn't save the listed price: two when what the first one paid rules the new price out (a buy never costs more than listed, a sale never brings less), else one, and the first one's units are lost. The other guess would count units twice |
| An order cancelled and the same one placed again, both on mobile | not known: one, the units of the first are missing until the GE history import |
| An order placed on another PC that was offline or crashed before it could push its lines | not known: two, until it is merged by hand. After any other switch of PCs a login's offers wait for the other one's lines ([sync.md](sync.md), "Switching PCs") |

**What a 1.x client records** (`NewOfferEventPipelineHandler.screenOfferEvent` of the release; `V1ClientSim.changed` plays it). It
keeps the last offer of each slot in its file. An offer in a slot without one only becomes that. Whatever a login shows that isn't
exactly that last offer is recorded, whoever placed it, also when it is over and waits to be collected: under a new id, and with the
start of the offer that was last in the slot. So:

- An offer placed there isn't in its history until something of it fills, nor one it found at a login until it changes. The upgrade
  and each import keep those, from the file's `lastOffers`, in the link (`lastOffers`: item, side, size, filled, when), also from a
  file under another name of the account, when 1.x looked at the slots later there than in any other, whichever it saved last (`V1LastOffers.isNewest`). The first
  look at a slot after a login is asked against them (`V1LastOffers.withStart`), when 1.x saw the offer after 2.0 last watched the
  account: if it can be that one further along, it was seen running, and with nothing filled then, any order that had fills by
  then is another one (rule 2). A look that waited for the other PCs' lines is judged by when the account was watched before
  **it**, not by a minute or a session since (`Player.watchedBefore`).
- An unknown snapshot is asked against the slot's open order (rule 3), then against its last order, also when that one ended
  (`V1Sync.endedBefore`, with `SameOrder.underItsId` as for a login in 2.0): the end of an order both clients see is one end.
- A start that is from before another order seen in the slot isn't this order's (`V1Sync.forgetForeignStarts`).
- When an offer comes, 1.x goes back over the item's offers of that slot and side and removes unfinished ones up to the last
  finished one. An order that was open in the file and is gone with the next such offer was dropped by 1.x; any other the file held
  at its last import and lacks now was removed by the user, who is asked (`V1Sync.droppedBy1x`; `imported` and `openThere` in the
  link say what the file held; a rebuild takes `openThere` along, as long as the account keeps the same 1.x file).

An import looks at every offer of the file (a restore imports all of them again), so each question is asked of the neighbours in the
slot only, by time (`Timeline`). `LargeImportTest` compares the time for a history with that for one four times as large.

`SwitchingClientsTest` plays every sequence of four visits of 2.0 and a 1.x client while one order starts, ends and waits to be
collected, then checks it again after a rebuild and from the compressed file.

`SameOrderTest` has a test for each case, `FirstLookTest` checks every combination of what decides the first look at a slot after a
login, and of an import from 1.x (what the tracker knew, what the journal says happened since and what it doesn't, what the slot
shows, what follows), every combination of the same offer placed right after a login (before or after the GE is read, how much of
it was watched, how the client closed, what follows), and all of them again after a rebuild, and `RandomPlayTest` plays all of them at random against a simulated game.

**Nothing waits in memory only.** GE events go to the ledger thread as they come, also while `session.json` is still being read
(`LoginTracking`); an offer that can't be recorded yet is in a file (`pending-*.json`, `.pending/`), also while sync recalculates
the account, or fetches what another PC did ([sync.md](sync.md), "Switching PCs"). The start of an order is saved in `session.json` at once: until its first fill nothing else has it. Before a 1.x
save is imported, fills a crashed player left in `slots.json` are journaled.

### Inside AccountStore

`AccountStore` is a façade: it keeps the public API, the leases and the whole-file methods, and hands the rest to one
package-private part per concern. Each file starts with who owns it and from which threads it runs.

| Class | Responsibility |
|---|---|
| `StoreContext` | What every part shares: folder, options, lock and lease owner, `StorageHealth`, `ItemResolver`, the read-only flag, line decoding (`decode`, counted once per line), file stamps |
| `AccountLock` | The leases and guards of `account.lock`: one open file per folder for all clients of this JVM. Java closes it when a thread is interrupted while it locks; the next use waits until it is closed (Linux drops all locks of the process on the file then), opens it again and takes the leases again |
| `StateFile` | `account.json` and `.bak`: load (falls back to the backup, keeps unreadable copies), save with backup rotation, change detection |
| `JournalCaches` | Owns the in-memory views the parts share and every invalidation of them, named for the event: `journalFilesChanged`, `plainRewritten`, `followIndex` (another writer sealed), `leaseTaken`, `reloaded`. Holds the plain journals' item indexes and the follow positions |
| `SealedIndex` | `index.json.gz` in memory (held by `JournalCaches`): load, save, `check` against the closed files, crash-left entries (`dropUnreplacedSeals`), stream base and merged prefix |
| `MonthListing` | The folder's journal files as last listed (held by `JournalCaches`) |
| `JournalWriter` | `appendBatch`/`appendLines` under the exclusive guard, headers, torn-tail repair |
| `MonthScanner` | The line reads the others build on: a month's stream or its closed part alone, filtered (`RowFilter`), and a month's stream end |
| `JournalReader` | The `load*`/`scan*` reads, item reads through the closed months that hold the item and the plain item indexes, `monthEnd`, `indexOf` |
| `Follower` | `poll`, `skipToEnd`, `relist`, and the positions of this store's own appends |
| `MonthBuild` | Builds a closed month and its index and checks it gives every line back (`Sealer`, `JournalBuilder`) |
| `Sealer` | `seal`/`sealDue`, `finishInterruptedSeals`, the `sealStepHook` crash-test hook |
| `Housekeeping` | What taking the lease does: stale temps, interrupted seals, torn tails, index check |

## Closed months

Package `v2.storage.columns`. A month is closed a day after it ends (`sealDue`), and by the upgrade and a restore for past
months. Its plain journal is replaced by `journal-YYYY-MM.col`, which holds the same lines as columns, about 2.5x smaller
than zipped text and faster to read. The current month stays an append-only text file.

**What must stay true: positions are bytes of the text.** Sync cursors, the 1.x mirror, followers and open lots remember
`monthOrdinal << 40 | offset`, where the offset counts the bytes of the month's lines as text. The file stores each
line's length in bytes, so every line comes back at its offset whatever its language, and late lines go on from
`bytes`.

### File layout, version 1

Numbers are varints: 7 bits per byte, low bits first; a *num* also carries its sign in the lowest bit (zigzag). CRCs are
CRC-32. Fixed-size numbers are little-endian.

```
"FUMC", version (1 byte)
directory      body size (4 bytes), body, CRC of the body (4 bytes)
row groups     one after the other, up to 4,096 lines each
directory      the same bytes again
directory size with its 8 bytes around the body (4 bytes), version (1 byte), "FUMC"

directory body    line count · bytes of the lines · size and CRC of the plain journal the last seal took in · group count
                  per group: lines · bytes of its lines · its bytes in this file (0: lines that were lost) · its CRC

row group         row count · rows that are facts · choices · results · not understood
                  item count, then the items its lines concern (sorted, each as a num from the previous one)
                  text count, then each text: size, UTF-8 (account ids, states, reasons, id prefixes)
                  id count
                  per column: size · size as stored (left out when the size is 0; the same: not deflated)
                  the columns, in the order of `Column`, each deflated on its own (raw deflate)
```

- **Rows.** `KIND` says how a line is stored: trade, fill and transaction rows have columns; every other line (choices,
  voids, movements, headers, recipe transactions, a record with a rare field, an unknown kind, anything unreadable) is
  text with its uuids taken out. A record takes the columns only when encoding it gives the line back byte for byte.
- **Lines the closing build didn't understand** (an unknown kind, a line that doesn't decode) are counted apart. A newer
  build may know them, so every read gets them whatever it asked for, decodes them, and decides then. The index counts them
  too, and never says of such a month that an item or a choice isn't in it.
- **Named values are frozen** (`ColumnValues`): columns hold only the states, types and methods that existed when version 1
  was made. A record with any other value is stored as text. Never add a value there: an older build with version 1 couldn't
  give the line back, and so couldn't back the month up or close it again. The same goes for a field the build doesn't know:
  its line is kept as text, where a newer build finds it (`est`, which 2.0 writes itself, is the exception).
- **Ids** are most of the size and don't compress. Each uuid is stored once per group (14 bytes, plus the 2 that hold
  its version bits in columns of their own); a use of an id is 0 for a new one or how many ids back it is.
- **Expected values.** A fill mostly repeats its trade, and a transaction's money and times follow from its fills, so these
  columns hold the difference to what `Facts` and `Legs` expect, nearly always 0. **These expectations are part of the
  format**, the 2025 GE tax rule in them included: changing one makes every closed month read wrong.
- **What a read skips.** Months by the index; groups by their item list, their kinds and their offsets; columns that no
  wanted row needs aren't decompressed (`LateColumn`). Choices are read without touching the trades.
- **What a reader doesn't trust.** Both directories must parse and add up to their own totals: an empty one (a file of
  zeros) or one that doesn't is damage, never an error, and the other is tried. Counts and sizes are bounded by the file's
  size before anything is allocated. A record whose text isn't as long as `LENGTH` says is reported as damage instead of being
  given back. A value columns shouldn't hold costs its own line only, and a group holding one is carried over as it is.
- **What else is part of the format.** Column rows are given back by encoding the record again, so **`RecordCodec`'s and
  `JournalLines.encode`'s output, and how `Shares.share` splits an amount, are part of version 1**. A new field is only
  written when it is set: then old lines still encode as they did, and a line with the field is stored as text until a version
  has a column for it.

`MonthFileFormatTest` reads a file made when version 1 was made: a column row for every field and value columns may hold
(`GoldenRows.EVERYTHING`), every record kind as text, and lines nobody understands. If it fails, the reader (or one of the classes above) changed. To change the format,
bump `MonthFile.VERSION` and add a reader for the old version, with its own file in that test.

### Sealing, step by step

Under the writer lease and the exclusive guard, so nobody appends or reads meanwhile (`Sealer.sealLocked`):

| | Step | What a crash after it leaves | Who puts it right |
|---|---|---|---|
| 1 | Repair a torn last line of the plain journal; read it and the current `.col`, if any | nothing new | - |
| 2 | Build the new file in memory: the current file's row groups as they are, then the plain lines. Read it back and compare every new line and its offset (text rows by their bytes, column rows by their record, which encodes to the line exactly) | nothing new | - |
| 3 | Write `journal-M.col.tmp`, fsync, read it back, compare | a `.tmp` file | removed when the lease is taken |
| 4 | Save `index.json.gz` (fsync, atomic replace, fsync of the folder): the month's new entry, with the size and CRC of the plain journal it takes in (`mergedBytes`, `mergedCrc`) and how long the closed lines were before (`closingOver`) | an entry about a file that isn't there | every open compares the entry with the file (size, CRC of its directory) and indexes what is there instead; `closingOver` says where late lines start when that file is damaged |
| 5 | Replace `journal-M.col` (atomic), fsync of the folder | the plain lines are in both files | `mergedBytes` and CRC match the start of the plain journal: readers skip that part, the lease holder deletes it |
| 6 | Delete the plain journal | an entry that still says "being closed" | cleared when the lease is taken |
| 7 | Save the index without `closingOver`, then `account.json` (`sealedThrough`) | - | - |

- **The file always says which plain journal it took in last** (its directory), and every read checks a plain journal next to
  it against that. So the lines don't come back twice when the index is lost after step 5, nor when a sync tool or an undelete
  puts the plain journal back months later.
- The folder is fsync'd on Linux and macOS, where a rename may otherwise reach the disk before the one it depends on. Windows
  can't, and NTFS journals renames in order.
- If step 2 finds a difference (a bug), the month is stored as text rows. If that differs too, or step 3 does, nothing changes:
  the month stays a plain journal, which everything reads, and `SEAL_VERIFY_FAILED` is counted.
- If step 5 fails (Windows: the file is held open), the old index entry is put back and the `.tmp` is deleted, as it is when
  step 3 fails (a full disk).
- If the plain journal can't be deleted in step 6 (an antivirus reads it), it is tried a few times, then left: reads skip what
  it repeats, and the next start or seal tries again. The account opens and records meanwhile.
- **Late lines** (a sync pull, a correction) go to a new plain journal next to the closed file. Its first byte is at
  `bytes`. Sealing again adds them as another group; a last group under 2,048 lines is written again with them, so they
  don't pile up.
- **Damage.** A group whose CRC is wrong is reported (`MONTH_DAMAGED`) and its lines are missing; the directory says how
  long they were, so later lines keep their offsets. Sealing again carries the damaged group over as it is. When both
  directories are damaged nothing can be found: the file is copied to `.damaged-<ms>` before the next seal, and the index
  says where late lines start. The same copy is made of a file that was cut short. No damage to a month's content keeps the
  account from opening.
- **A file that can't be read at all** (locked, a disk error) isn't damage: the lines are there. The start reads it again for
  about 2 s (`LockedReads`), then fails as a whole and writes nothing.

Followers read under the shared guard, so never during a seal. `poll()` goes on from its offset in the new file.

### Size and speed

Closed months and side files of the four real histories, against zipped text (whole-month groups would save another 7%;
groups of 2,048 lines cost 4% more):

| | Closed months | Index, lots, totals |
|---|---|---|
| Novitas, keep past | 17.6 → 7.2 MB | 3.1 → 0.25 MB |
| Novitas, recalculated | 17.7 → 7.3 MB | 7.1 → 1.3 MB |
| TakinaInoue | 1.05 → 0.58 MB | 0.58 → 0.11 MB |
| A big flip | 0.16 → 0.09 MB | 0.15 → 0.03 MB |

Uuids are 4.5 of Novitas's 7.2 MB. Reading an item with 13,800 lines takes 150 ms of CPU (it was 320), every line 0.75 s
(1.5 s). An item with few lines on a very large history is slower, 10 to 20 ms instead of 5 to 13, because its whole row
groups are decoded. Closing a month costs about 27 µs a line, most of it checking: 0.8 to 1.3 s for 35,000 lines.

**Before the release** 2.0 closed months as `.jsonl.gz`. No build reads those any more. An account that has one is moved to
`<hash>.old-format-<ms>` when the writer starts (`Dirs.recoverLeftovers`), with a log line, and is upgraded again from its
1.x file. If the folder can't be moved, the account stays read-only.

## v1 migration and rollback (W3)

- **Convert** (`V1Converter`): both `Instant` encodings (epoch millis and `{seconds,nanos}`); one trade + one `legacy`
  fill per distinct v1 order, best snapshot kept; order time from `tradeStartedAt` (or `firstSeenAt`) when known; floored averages flagged `est`
  (records.md §20); stuck orders closed (`v1stuck`); GE-history duplicates kept but excluded (`v1dup`), both also when a file is imported (`V1Converter.duplicatesOf`, `stuck`); v1 files of
  every plugin version read (missing fields, legacy ids). `account.json` records the migration report and the v1 link
  (name, size, mtime, SHA-256, mirror position).
- **Frozen file (WP1).** Once upgraded, the v1 file is frozen: `freeze()` records `migration.state = confirmed` and
  `frozenAt` (earlier 2.0 betas stop dual-writing on `confirmed`), and nothing writes it automatically. The user's
  "Looks right" is `confirmedAt` (`isConfirmedByUser()`); it changes nothing on disk.
- **Escape hatch** (`V1Sync.writeNow(createIfMissing)`, called by `V2Runtime.writeV1Copy` on request only): what 1.x
  saved since the last import is imported first, then trades journaled past the mirror cursor are written into
  `<rsn>.json` through 1.x's own `TradePersister` (same format and cost as a 1.x save: ~2 s for the largest corpus
  file). Nothing new → no write. The file is never written after an incomplete read; `createIfMissing` creates it for an
  account that has none (an account 2.0 started). Two things look different in 1.x then: an order that ran at the upgrade, that 1.x had
  dropped from the file and that ended in 2.0 is in it again, whole; and one that ended without another unit has the time it ended, not that
  of its last unit. The units and gp are right in both cases. 1.x pairs in the file's order, so its profit for that item can change.
- **Re-import**: when the v1 file's size/mtime (then SHA-256) moved, 1.x ran on it. Its new orders, extra fills
  (`legacy`, estimated when no exact average), closes, notes and exclusions are journaled; fields an older 1.x doesn't
  know are never cleared by their absence; trades deleted in 2.0 stay deleted. **A re-import never deletes**: trades
  missing from the file (that 2.0 had mirrored, or tombstoned) are kept in `v1.pendingDeletions` until the user picks
  "Keep them" (`keepPendingDeletions`) or reviews them trade by trade (`resolvePendingDeletions`: the ticked ones
  deleted after a backup; review m3). Kept trades aren't written back (the file is frozen; the escape hatch would). An empty, older or replaced file therefore costs nothing. What came from the file isn't written
  back to it. Round trip 2.0 → 1.x → 2.0 is tested to lose nothing (`V1SyncTest`, `V1RoundTripRegressionTest`).
- **Mirror cursor** (`v1.mirrored`): one stream offset per journal month, because positions are month-major, not in
  arrival order (a line appended to an older month, or one future-dated v1 offer, slipped past a single position).
  The conversion caps arrivals at the conversion time (`ConversionReport.futureDated`); older states with only
  `mirroredPos` are read as before, and one in a future month re-mirrors every month from the upgrade on.
  `isCurrent()`: the file exists, every month is mirrored to its end, nothing waits.
- **Transactions filed by month** (`Repartition`, run by `Migrator` after a conversion): the conversion journals the
  facts in their own months, but the transactions derived from them (the engine's first derivation, the frozen v1
  results of keep past) were all appended at upgrade time, so the upgrade month held the whole past (27 MB plain on
  Novitas). The migrator now runs the first derivation on a throwaway engine, then rewrites the folder once through
  `JournalBuilder`. Every line keeps its bytes, month and order. Transaction lines move to the latest arrival of the facts
  they reference, never before their own `closedAt` and never later than where they were. The v1 mirror point moves to the
  new end and derived state is dropped (the engine rebuilds it and adopts the stored transactions by content). The old
  folder is moved aside, then deleted. Skipped for accounts in a group, and for the preview's dry run.
- **Unclaimed files** (`V1Files`): a v1 file linked to no account is matched by its `accountId`, else by name. A 1.x
  client renamed the account while 2.0 wasn't running (it saves the history under the new name and deletes the old
  file): the writer's file scan attaches a file that records the account id; `V2Runtime.attachUnclaimed` looks the
  account up with `unclaimedFor` at its login otherwise (a file without an id also goes through the upgrade queue,
  which merges it into the open account at that login). `attachNow` imports it into the account's journal
  (`importOnce`, never deleting) while the linked file exists, and relinks the account to it (`attach`) when the linked
  file is gone. `RenamedWhileAwayTest`.
- **A file that was imported is the account's** (`ImportedFileTest`). `account.json` keeps its name, size and time (`imports`), as a claim
  does, and `V1Files.scan` answers for both: `linkedTo` while the file is as it was then, `takenBy` once 1.x saved it again. So it is
  offered to nobody, and no other account can claim it. What 1.x adds comes in within a minute, or at a login under its name. The note
  also has the file's last 20 finished orders and its open ones (`marks`, `V1Marks`): a file with none of those, and none of the account's
  trades, is somebody else's who has the name now, and waits for a login like any other. So is one that says it is another account's. A
  rebuild keeps the note. A restore of a backup from before the import keeps it without size and time: its trades come in once more, if
  the file is still that one. A deleted account's files are left alone, and are its own again when it is brought back. When the note is
  lost (`account.json` was read from its `.bak`), the file waits until the next login under its name, which brings nothing in twice. A
  file that can't be read at the login that says whose it is (half written, or held by another program) is that account's all the same,
  also when that login comes while the file is being read (`readAlready`), and comes in at the next look (`broughtIn`). Orders such a login shows as over, which nobody saw run, are judged again then
  (`Player.overAgain`): 1.x can have had them open. They are kept in `session.json` until the file is in (`overAtLogin`, the newest 32), so a
  restart, a crash or a rebuild meanwhile loses none, and the next order in such a slot is known to be another one, also when it is the same
  again, placed on mobile (`HeldFileTest`). A damaged file is read again when it changes. The good one can be put back with the same size
  and time (a copy tool, a sync client), so its SHA-256 is compared once a minute while it is damaged; the account's own file too
  (`V1Sync.lookAgain`, `V2Runtime.isAttached`). Known limits:
  - 2.0 is restarted while another program still holds the file: its trades can wait until the next login.
  - The computer's clock jumps by minutes while 1.x and 2.0 both have the order: when it was ahead at 1.x's save, the next order there can
    count twice, and when it was ahead in 2.0, some units can be missing after the next start.
  - Somebody else has the name now and 1.x goes on in the old holder's file: that player's trades go into the account that took it in, as
    with a claimed one.
  - Two accounts had the name one after the other. The second one's is deleted here, 1.x still saved its file after that, and the first
    one has the name again and logs in: the file goes into the first one. It doesn't say whose it is, and it waited for a login.
  - A deleted account that logs in before it is brought back starts a new history. Bringing it back is refused then, with a sentence that
    says how to restore the old one.

## Copies 2.0 removes

`ProfileCleanup` (`v2.runtime`) runs in the writer on the migration thread, behind the upgrades that wait: at start, after
an upgrade, a rebuild or a restore, and daily. A copy goes only after another one was read back in full. A step that
fails is logged and tried again; a crash between two steps leaves both copies, or a folder already renamed to
`<hash>.deleting-…` that the next run finishes. Accounts that aren't open, failed to upgrade or are being rebuilt are left
alone.

| Copy | Goes when |
|---|---|
| `<name>.backup.json` (1.x's own backup; 2.0 never writes it) | the account is upgraded, the v1 file is as 2.0 last read it (SHA-256), and a compressed copy of it in `.backups` reads back the same (one is made when 1.x saved the file since the upgrade). A backup holding a finished order or recipe flips the v1 file lacks (1.x never backs an emptied file up) is kept compressed first, as `<hash>-v1-1x-backup-<ms>.json.gz`, which nothing prunes. A 1.x client that writes the backup again is left alone for 30 days |
| `<hash>.rebuild-<ms>` | the rebuild finished and an automatic backup holds every journal line of the folder (compared month by month). It stays while it holds bytes 2.0 couldn't read (`.torn-`, `.damaged-`, `.unreadable-`), up to 30 days |
| `<hash>.before-restore-<ms>`, `<hash>.before-unclaim-<ms>` | 30 days, and an automatic backup holds all of it, or two newer ones took that backup's place |
| `<hash>.failed-<ms>`, `.stale-<ms>`, `.replaced-<ms>` | 30 days (made from the v1 file, which stays) |
| `<hash>.before-claim-<ms>` | never: the claim can be taken back at any time ([w3-migration.md](w3-migration.md), "Giving a claimed file back") |
| automatic backups | the newest 2 per account and reason that read back in full stay |

A folder with offers in its inbox that were never journaled always stays. What a `.replaced-` folder has was carried over; it goes
once the account's player has recorded it (`Replaced.isRecorded`). A client that closes stops the clean-up between two files, and
waits a second for that at most.

### The 1.x file, compressed

90 days after the user confirmed its upgrade (`V1Archive.AFTER_MS`), an account's `<name>.json` is replaced by
`accounts/.1x/<hash>.json.gz` (47 MB become 9 on the largest history, 3.2 MB become 0.7 on a normal one). It isn't in `.backups`, where older copies are pruned.
The cleanup writes the copy, compares it with the file byte for byte, then on the ledger thread puts it in place (on disk, its
folder too) and takes the file away: renamed first (`.1x/<hash>.leaving`), looked at again there, and only then deleted. A 1.x
save in between is found that way, and the file gets its name back.

It stays a file while: the user hasn't confirmed ("Looks right"; a merge with the history from osrs.cloud confirms nothing); it
changed in the last 90 days (1.x still saves it, or it was put back); it is read-only; it lacks trades of a copy that was put back; 1.x's `<name>.backup.json` is there; 2.0 hasn't read its last save; deletions wait for the user; a review is open;
another client plays the account; the upgrade failed or a rebuild runs.

**`.1x/<hash>.json.gz` being there is the state.** Nothing in the account's folder says so: a rebuild or a restore replaces that
folder. While it is there:

| | |
|---|---|
| "Review…", rebuild, a rebuild tried again, the stars, the anonymised export | read the copy (`V1Archive.source`). Nothing is written at the game root |
| A rename | the link takes the new name; the copy has the account's hash |
| The user copies the very same file back | it stays for another 90 days, like one 2.0 puts back (`V1Archive.putBackByHand`) |
| A 1.x client starts an empty file under the name | what it saves is imported. The older trades it lacks aren't deletions, and it is never compressed over the copy. A rebuild reads the copy; what 1.x recorded since is carried over like 2.0's own trades |
| "Restore the 1.x file" | written again from the copy and checked before it takes its name; a file 1.x started since is imported, then kept as `<hash>-<ms>-since.json.gz`. The copy becomes `<hash>-<ms>.json.gz`. 90 days later the file goes again |
| A 1.x client that was open during a restore saves its own, shorter copy over the file | the copy stands in again (`V1Archive.fuller`: it has finished orders or recipe flips the file lacks, those deleted in 2.0 aside), so the file is treated as one 1.x started since, and nothing it lacks was deleted. A notice says so and offers to restore again. A client that did load the restored file is known by the file's `lastModifiedAt` (kept as `stamp0`): what the copy has and its save lacks was removed there, and waits for the user as a deletion. Reviews and rebuilds compare the two themselves too (`fullSource`) |
| Another account takes the name | the login settles it: an account that logs in under a name has it, and the 1.x file under it. The one that had it before gives it up when its file is kept compressed (the copy has its id, so it needs no name): its link becomes `<name> (earlier).json`, a name no player can have, until its own next login (`V2Runtime.settleName`). "Restore the 1.x file" works meanwhile, under that name. An account whose file isn't compressed keeps the name: that file is its own. A file that is linked to another account, or has another one's id in it, is never imported, moved or written over (`V1Files.isAnothers`). Rebuilds keep the link, and so does restoring a backup. What 1.x saves for the new holder under the name before its first login here under it can't be told apart: the earlier account imports it, and the new one too at its login, so "All accounts" counts those trades twice |
| No copy can be read, and the file lacks trades 2.0 has from it | a rebuild is refused before anything moves (`V1Sync.missingFrom`): it would drop them. Accounts whose history osrs.cloud has too are not checked, it comes back from there |
| "Write my 2.0 trades into it" | restores it first. If 1.x started another file meanwhile, every trade is written (`mirroredPos` 0): what was mirrored was said of that one |
| The account is deleted | its copies go to `.deleted` with it |

A stop between two steps leaves the file and the copy, equal: the next cleanup finishes. A stop while it is put back leaves
both too: the copy still stands in, so nothing looks deleted, and restoring again finishes. What was taken aside (`.leaving`,
`.replaced`) gets its name back at the next cleanup, unless it is what was compressed (`V1Archive.settle`). When 1.x saved another file under the name meanwhile, the one set aside is imported, then kept as a `-since` copy.

**Going back to 1.x after that:** an older version of the plugin finds no file and starts an empty history. Restore it first.

## Notes for W2, W3, W7

- W2: `JournalLedgerStore` passes every engine fixture equal to the plain ledger, in one session and reopening store and
  engine after every line (`JournalEngineFixturesTest`). Items: pass `StoredRecord.items` as the engine does; when null,
  the record's own item is used (`t`, `f`, `m`, `d` with `it`, `sug`). `saveDerived` is skipped when another client
  holds the lease. New `DerivedState` fields need a line in `JournalLedgerStore` (a test fails until then).
- W3: call `FillCoalescer.recover()` then `reconcileLogin(...)` at login, `observe(...)` on every offer event,
  `flushDue(now)` from a timer, `flushAll()` on logout/shutdown (a failed trade stays buffered and is re-read from
  the journal before its retry, so a write that landed but threw never reuses a fill seq); `V1Files.unclaimedFor` at login
  (wired: `V2Runtime.attachUnclaimed`); `V1Sync.checkForExternalChanges()` from the writer's 2 s check (1.x saves);
  `V1Sync.writeNow` only from the escape hatch; `sealDue()` once a day from the lease holder.
- W7: sync payloads are records without `@` keys (`RecordCodec`); remote lines go through `append` like local ones.

## Performance notes (perf follow-up, docs/v2/perf-followup.md)

- **Month list cache**: the lease holder caches the month listing (`months()`, `isSealed`, the plain/sealed flags of
  `loadItem`). It refreshes when an append creates a month file, on seal, lease changes, cut prefix and close, and when
  the current month's plain file appears without the cache knowing it (another client). Followers walk the folder.
- **`slots.json` is not fsync'd.** What makes a fill saved is its journal line (appended and fsync'd). The file only
  carries fills still buffered. A process crash keeps it (OS cache); after a power loss `recover()` falls back to the
  journal and the login reconcile records the buffered units as an offline fill.
- **Period totals skip months**: each month index records the earliest `closedAt` of its transactions, the months those
  `closedAt` fall in, its voids and unreadable lines. `loadSettling` skips closed months that can't hold a
  transaction closed in the partial range (no void, no unreadable line). A month's header line doesn't count as
  unreadable. In the same way item reads skip months without the item, and `loadHot` skips months without a choice.
- **Lines decode without a JSON tree** (`FastLines`): trades, fills, transactions and decisions exactly as the codec
  writes them are read straight from the text, about 5x faster. Anything else (an escape, an unknown key, damage) goes to
  the general decoder, so a line never means something else. `FastLinesTest` compares both on every fixture, on random
  and on damaged records, and fails when a field is added to one of these records but not to `FastLines`.
- **The account store's `ItemResolver` is bounded** (64k entries). Lines carry their items (`@i`). The resolver only
  places old lines that don't; past the bound it forgets and those lines go to item 0, which every item read includes.

## Measured (corpus, Windows desktop, JDK 11, other load on the machine)

The table is from before months were stored as columns ([Size and speed](#size-and-speed) has the current sizes).

| Account | v1 file | Journal on disk | Convert | Cold open | Cold last 3 data months | Cold top item history | Cold full load |
|---|---|---|---|---|---|---|---|
| Novitas (179,429 offers) | 47.1 MB | 11.5 MB (41 months, 40 sealed) | 6.3–10.3 s | 0.49 s | 3,904 lines, 0.16 s | item 566: 11,586 lines, 0.52 s | 358,859 lines, 3.1 s |
| TakinaInoue (7,920) | 3.2 MB | 0.6 MB | 0.5 s | 0.21 s | 6,024 lines, 0.14 s | 904 lines, 0.05 s | 0.17 s |
| Pak hem (276) | 0.1 MB | 0.03 MB | 0.1 s | 0.18 s | 206 lines, 0.05 s | 140 lines, 0.05 s | 0.03 s |
| A big flip (1,493) | 0.4 MB | 0.1 MB | 0.35 s | 0.32 s | 9 lines, 0.03 s | 550 lines, 0.10 s | 0.16 s |

Cold = fresh JVM (OS file cache warm). Save (trade + fill, one fsync'd append): p50 3–4.5 ms, p95 3.3–6.7 ms. Fill
coalescing: 50 partial fills → 2 journal lines; `observe` (slots.json rewrite) ~6–9 ms. Escape hatch write: 2.0 s rewrite on
Novitas (35 ms – 112 ms on the others), 6–25 ms when there is nothing new. Backup: Novitas 11.2 MB gzip in 4.7 s.
Re-run: `./gradlew test --tests '*StorageTimingsTest'` (needs `scratch/v2-poc/data`, or `V2_CORPUS=<dir>`).
