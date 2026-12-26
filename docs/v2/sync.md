# v2 sync client (W7)

The plugin's side of sync v2: the local ledger (records.md) and prices.osrs.cloud kept in step, with several PCs on
one site account. The site's side and the wire contract are in prices.osrs.cloud `docs/player-sync.md` ("Sync v2").

Sync v2 is the plugin's only trade sync. It runs whenever **"Sync trades" is on and the user is signed in** to
osrs.cloud (`SyncV2Wiring.enabled`); the site's `minClient` is the kill switch. Sync v1 (`/api/sync/v1` trades and the
flip-preference channel) is gone from the plugin: 2.0's hybrid cutover travels as the account record's `fz` (below).

| class | role |
| --- | --- |
| `v2.sync.SyncV2Engine` | The client loop: hello/resync, push, leases per account, pull, pull-before-match, local mode, backoff, the first sync's spread. `tick()` on the osrs.cloud thread, `recorded()` on a new offer, `requestSync()` to ask the site for news, `syncNow()` when the user asks, `logout()` at stop and sign-out. |
| `v2.sync.SyncLedger` | **The seam**: outbox per phase, acks, unsent lines, remote apply (and what was held), writer flags, follow mode, dropping derived lines, resend all. |
| `v2.runtime.LedgerSync` | `SyncLedger` over the running `V2Runtime`: the journal is the outbox. |
| `controller.SyncV2Wiring` | Ticks the engine, the gate, the site JWT as token, cursor file `sync-v2.json` and `sync-v2.pulled` next to the journals, a synchronous last push at stop. Attached to the `OsrsCloudSession` as its `SyncControl` while it runs. |
| `v2.sync.HttpSyncTransport` | `/api/sync/v2` over OkHttp. Each pushed line carries its arrival time `@a` and items `@i` (unknown keys: stored and returned by the site), so another PC replays it exactly where this one did. |
| `osrscloud.OsrsCloudSession` | The sign-in (device login, `osrscloud.special.json`, the JWT: `SiteAuth`), the osrs.cloud thread, the live slot push, and what the UI reads: `isLoggedIn`, `syncStatus`, `syncNow`, a status listener. |

## The site knows whether the game is open

Offers and trades only go up when they change, so the site couldn't tell an offer that sits idle from a game closed two
hours ago. It shows "from 2h ago, game closed" from these:

- **While trades sync**, the lease tells: it is renewed every few minutes ([How often](#how-often-it-calls-the-site)) with
  `playing` = the account is logged in here, and released at logout and at stop; after a crash it expires (3 to 5 minutes). An account leased only because its work waits for a
  writer says `playing: false`. No request was added for this.
- **For a user who shares only the live slots** (`jobs.OsrsCloudSlots`), a slot push says it: unchanged slots are repeated
  every 5 minutes with `playing: true`, and sent once with `playing: false` at logout. RuneLite closed while logged in
  says nothing: the site counts the game as open for 12 minutes after the last push. Nothing at all with "Share live GE
  slots" off.

Live slots go to `POST {site}/api/sync/v1/slots` with the sync JWT, for the regular game only: the site refuses hardcore
ones, so they aren't sent.

## On, off, sign-in and sign-out

- **Gate**: `SyncV2Wiring.enabled` = `syncTrades && signed in`. The wiring exists for every runtime (when osrs.cloud is
  available) and idles while the gate is closed. The old hidden `syncV2` key is unset by `ConfigMigration` v3.
- **Signed in at the start**: the runtime starts in follow mode (`V2Runtime.enableSyncFollow`), as before.
- **Signed out at the start**: no follow mode. The ledger writes every account as without sync, and the engine touches
  nothing (no local mode, no ledger reads). At a later sign-in, the next tick goes local (the accounts played here keep
  writing), turns follow mode on (`SyncLedger.startFollowing`, on the ledger thread), and the round settles the leases
  exactly as when coming back online: derived lines made meanwhile go up if this PC gets the lease, or die if another
  device holds it (`MultiPcSyncTest.signedOutAtStartThenSignsIn`).
- **Sign-out** (`OsrsCloudSession.logout`, on the osrs.cloud thread): first `SyncControl.signingOut` = `engine.logout()`,
  a last push and every lease released while the JWT is still valid, so another PC writes at once; then the session is
  dropped. The next tick finds the gate closed and goes local. A session the site refused (401 on the exchange) can't
  push: its leases expire after one TTL.
- **"Sync trades" turned off**: the next tick goes local; the leases expire.
- **Too old**: a `minClient` above this version, 426, `CLIENT_TOO_OLD` or `UPGRADE_REQUIRED` leave the PC in local mode
  for an hour (status `INCOMPATIBLE`, shown in the login panel).

**First sync of an install (release load).** At a release every signed-in user's first v2 upload would start within
minutes of the Hub update. So when the plugin starts signed in with sync on and this game was never synced here (pull
cursor 0), the first round waits a random delay of up to `FIRST_SYNC_SPREAD_MS` (10 minutes), in local mode meanwhile
(status `IDLE`, "first sync in N min"). "Sync now" and a sign-in skip it; a restart before it ran out draws again;
once a round ran, the upload goes on round after round as usual. Plugin Hub 1.x has no osrs.cloud sign-in, so the
signed-in users at the 2.0 release are the 2.0 beta testers; everyone else uploads when they first sign in, which
spreads itself. The site's own bounds (`RATE_LIMITED`, `SYNC_BUSY` with `Retry-After`, honoured by the backoff) stay
the backstop.

## Every account of this computer

An account needs no login to be synced: a 1.x history upgraded here counts as played here (`playedHere`), so its trades, its
results and its name go up by themselves.

- **Whose file is it?** The account id 1.x wrote into the file. An old file has none: then the one character RuneLite knows by the
  file's name on this computer (`V2Runtime.Host.characters`, the RuneLite profiles; `characterNamed`). Two characters with the name,
  or a login of this session that says otherwise: nobody. Such a file is **listed as unknown and nothing of it is sent**; it waits for
  its character's login, or for the player to say whose it is.
- **A name proves less than a login.** A file matched by its name doesn't join an account that has a file of its own (only a login does
  that), and doesn't bring back one that was deleted here. If another character turns out to have the name, by logging in, an
  upgrade that runs is stopped and the file goes to that character (`takeBack`), which is switched off too if the player had switched the
  name off and that character isn't synced here yet (`offWithItsName`). If it was upgraded and the site doesn't have it yet, the account is kept here until the player switches it on
  (`keepWrongName`). What the site has stays there.
- **A file another account took over** (`V2Runtime.claim`, on another PC) is that account's, whatever name RuneLite's list has for it. A
  1.x order has the same trade id on every PC, so some of the file's trades tell: 20 from all over it (`V1Source.someTrades`), as 1.x puts
  a new item at the front and two copies of a file can have others there. If they came from the site already, the file isn't
  upgraded for the name and waits as unknown (`isOthersAlready`). If they came after the upgrade, the account made of the file stays on
  this computer (`isItsOwn`, asked once after its first complete pull and before anything of it goes up). The account's folder has those
  trades for that (`migration.byName`), also after its past is counted another way or a backup is restored.
- **Such an account can be somebody's that plays** (an `Alt.json` that was made by copying `Main.json`). Once it has something of its own,
  a trade recorded here or a history on the site, and the player switches it on, it stays on (`migration.own` = `keptOn`): its own trades
  and their results go up. With nothing of its own it is switched off again. A login under the name of the file says that the file is the
  account's, whenever it comes: the account is then as one whose file waited for that login, and if it went off by itself it goes on
  again. What the player switched off stays off.
- **A trade that two accounts of this computer have goes up as one's only** (`SharedTrades`), as the site keeps it as the account's that
  sends it first, for good. It doesn't matter whether that other one is on the site, waits to go up, is still being upgraded or is switched
  off. Whose it is: the one the site has it of; else the one whose id its file named (`migration.named`); else the one that has trades from
  1.x of its own besides, when the other one has none: that one is the copy. The other one's lines of these trades, and the results made
  of them, are put with the refused ones without being sent, and its sync section says of whom they are (`sharedWith`). They still count
  here, and so does a sale of units that only the copy has, whose result the site can't take.
  - Both have trades of their own, or neither has: neither sends the shared ones (`doubt`), everything else of both goes up, and the page
    says so under both names. The player deletes one of the two or switches it off, and they go as the other one's by themselves. That
    stays so when it is switched on again. An account that went off by itself (above) is no answer.
  - The answer counts on every PC with both files: one that asks too, and gets the trades from the site as one account's, takes that for
    the answer (`told`, until its own lines went) and stops asking. So does one where the player said something else without a connection:
    what it sent as the other one's is refused, and its results of those trades go as the site has it.
  - The site can have a part as one's and a part as the other's (two PCs sent parts of the file). Each part stays as it is there. So when
    it was known whose the trades are, one that comes in as the other one's tells nothing of the rest: only the account's lines are looked
    at again (`sharedAgain`). If nothing tells whose the rest is, the player is asked.
  - A result of 1.x that names no trades can be one of a file that isn't upgraded yet: it waits until that file is, or is gone
    (`Whose.LATER`), and nothing else waits for it.
  - 1.x writes the account's name to an item when it first sees it, and never again (`migration.recordedAs`). So a copy of `Main.json`
    still says Main. That alone doesn't settle it, as a name can move to another account, but it can't be against the answer: the one
    with trades of its own isn't taken for the original when its items say the other one's name. The player is asked then too.
  - The released 1.x writes no account id, so at a first upgrade no file names its account.
  - Deleted on this computer and never on the site: the shared trades go as the one's that is left. If the site has the deleted one
    (`there`), they stay its own; switching the account that is left off and on tries once more.
  - A file that waits for its character's login: an account with the same trades sends them when it has trades of its own and the file has
    none, as after a rename, when the player copied the file to the new name and went on; or when the file has
    the account's own name. When RuneLite knows the name as another character's, the items' names count here too. Otherwise the account's
    row asks: "Renamed?" adds the file to it, or a login to the other character makes that an account, and the two are compared as above.
    A file that is missing in two rounds in a row counts as gone, and the account with the copy sends the trades.
  - A file whose upgrade failed: the same, and the account's row says so. When the file names its account, the trades are that one's and
    wait for its upgrade. Of a damaged file, what can be read before the damage is compared.
  - An account that can't be opened now (`heldAside`, or its folder can't be read): what is known to be shared with it waits, and the row
    says so. Known limit: when it couldn't be opened from the start, nothing tells that it has the same trades.
  - The row of an account whose shared trades the site has as another one's says that they are synced as that one's.
  - An order from before 1.x had ids can have taken the id the site has it under (`OldOrders`, below). The copy in the other
    account still has the old one, so it counts under both. While an account gets those ids, the other one's copies wait. Limit: is the
    account they belong to switched off here, nobody looks for it on the site, and the copies can go as the other one's.
  - What the site refuses all the same because it has the trade as another account's is refused for good (`isAnothers`), when that one is
    here and has it. A result made of a purchase that isn't there yet is sent again until it is.
  - A trade that an account gave back with its 1.x file isn't its own any more, whatever the site or its journal had of it before
    ("Trades given back").
- **Known limits.** Such an account counts twice on that computer, its stock too (w2-engine.md, "Two accounts with the same trades"). The way out when nothing of it is its own: log out, delete it on that
  computer, and switch it on again; what osrs.cloud has of it comes back. The delete warns when it takes trades that osrs.cloud doesn't
  have (`LedgerSync.unsentTrades`). And if the PC that took the file over
  was offline, and the second one sent the file for its name first, the site has the trades as the other account's and refuses them for
  the right one: the first PC counts them for both.
- **A login doesn't wait**: its own file is upgraded next, and its trades are recorded meanwhile.
- **Played accounts first.** `LedgerSync.pending` takes the accounts played now, then the others in their own lane: at most `LANE`
  (2,000) lines a round, one round per 5 s tick while there are more (`laneFull`). Results of an account go once its facts were
  offered. A history of 400,000 lines takes about 20 minutes, and goes on where it stopped after a restart.

**Kept on this computer.** The osrs.cloud page names every account before the player signs in, each with a switch, all on.

- `accounts/not-synced.json` (`LeftOut`) has the ones that are off. It is written at the press, not when the ledger has time. A 1.x file that was switched off under its name and waits for a login is in it by its file name. It is this computer's choice: another one that has the account
  syncs it. If the file is there but can't be read, no account is sent and the round fails.
- `SyncV2Host.leftOut` is read at every tick, and again right before each page of a push, the last one at a logout or stop too. So from
  the press on no request with a line of the account starts; one on its way may finish, and what the site confirms is noted. Live offers
  are looked at the same way (`OsrsCloudSlots`). An account that is off is written here as without sync (local mode, only for that
  account), its lease is released, nothing of it goes up or comes down, its login waits for nobody, and the live slots
  aren't sent (`SlotSenderJob`).
- **Switched on again**, it pulls the account from rev 0 like a new folder (`pull` is removed), then sends what is new.
  Results made meanwhile go up if this PC gets the lease, or give way to the other PC's.
- **An item bought on an account that is off, sold on one that is synced** ("Bought on Alt"): the sale's trade goes up, its result stays
  here, because the site would refuse a result whose purchase it doesn't have. It counts here, and the page says how many wait
  (`linkedWaiting`). Section key `linked` holds them. Once the other account is switched on and all of it is on the site, they go, whichever
  others are still off (`stillLinked`: each line is looked at again when an account goes off or comes back).
- **"Synced" waits for all of it.** After each round `SyncLedger.sending` names the accounts with something due that didn't go: results
  due again, more than one round takes, an account that is coming back, sales that waited for it. While there are any, the page says
  "Syncing", and when they changed the next round starts at once. Not among them: what waits for a set time after a refusal, and what
  waits for an account that is still off. `derivedWaiting` is only noted for an account that was looked at: one passed over because its
  history isn't complete yet is asked again, or its results would wait here until a restart.
- **A line about an account that is off can be in another one's journal**: a choice made without sync is written with its result in the
  journal of the account it was made on. So a line waits when the account it names is off, not only its journal's
  (`waitsForItsAccount`), and goes when that one is switched on.
- An account all of whose lines were pulled, never played here, stays that: no switch sends it (`playedHere`). So folders of
  accounts that were removed on the site don't go up again.
- **Off, and gone from the site** ("An account removed on the site"): the two don't touch each other. Off and on again brings nothing
  back. "Send again" pressed while it is off counts from the moment it is on.

**Trades pushed by sync v1.** Only 2.0 beta builds had sync v1 (no Plugin Hub release did). What such a build pushes
lands in the site's `trades` table, which the v2 pull reads (same rev sequence, the v1 uuid as id), so 2.0 PCs get its
facts. It has no fill: the site makes legacy fills only for accounts no 2.0 client ever leased (its site pass), so on an
account 2.0 writes the trade adds no transaction anywhere (`MultiPcSyncTest.aTradePushedBy1xReachesA2xPcThroughTheV2Pull`,
fake site only).

## Switching PCs

The GE tells a login what is in the slots, not who put it there. An order placed on another PC a minute ago would be a new one
here until that PC's lines come, and then count twice. So:

- **A logout asks for a round** right after its last fills are journaled (`V2Runtime.OtherPcs.push`), at once, not at the next 5 s
  tick. Orders that run with nothing filled go up too, with 0 units (storage.md, "The same order?", 4). A client that is closed while
  the account plays records those before sync's last push (`V2Runtime.beforeLastPush`).
- **A login asks for a pull** (`OtherPcs.pull`, `SyncV2Engine.nextPull`), and what the account's GE shows waits in
  `accounts/.pending` until that round has everything the site has, or failed, at most 15 s (`V2Runtime.OTHER_PCS_MS`). Then it is
  recorded in the order it was seen, with the times it was seen. All of it waits, not only orders this PC doesn't know: one it knows
  may have gone on there (the same fill would be recorded twice) or ended there (it would be closed as "ended unseen").
- **No wait** when there is nothing to wait for: signed out, sync off, backing off after a failure.
- **Before an install's first sync** (its random delay): a login asks the site once whether it has anything of this user (`hello`, one
  small request). If it has, another PC synced before: the first sync starts at once and the login waits for it. If not, the upload
  keeps its delay. A logout ends the delay too, so that another PC finds what was done here.
- One client of a PC syncs. It sends another client's last fills as soon as that one let the account go. The others wait for its round: it sees their login within seconds, and `accounts/sync-v2.pulled` says when
  the last round that pulled everything began, and the last round that didn't fail (`PulledFile`): most rounds ask the site
  nothing, so only the second says whether anybody syncs here just now.
- Meanwhile the slots show what the GE shows (the tracker doesn't wait). Profit, limits and holdings change once, when the
  offers are recorded.
- A client that stops or crashes during the wait keeps the offers in `.pending`. The next start waits for a pull of its own before it
  records them (`V2Runtime.expectOtherPcs`, the same 15 s). A client that is still open here asks for a new pull before it records
  what the closed one left (`V2Runtime.foldOthersWaiting`). So does a client that is closing when the pull is over, unless it writes the
  journal itself: it doesn't read the pulled lines any more (`V2Runtime.leavesThemWaiting`).
- The GE history can't be added from meanwhile ("Still syncing"): what waits looks untracked there.

Where an order placed on another PC is recorded here before its lines come, it counts twice until both PCs have synced ("One order, two
PCs"):

- the other PC was offline, crashed or was signed out before it pushed, or the site refused its version as too old (so the
  osrs.cloud page asks to restart RuneLite on every PC before signing in);
- this PC is signed out, has sync off, or waits to retry after a failure (5 s to 5 minutes);
- the site takes longer than the 15 s;
- a rebuild, putting the 1.x file back or "Write my 2.0 trades" is asked for within the few seconds in which what a closed client
  left waits for a pull: it is recorded at once then, because these need all of the history.

An order that was over before this PC knew of it isn't recorded at all then, and stays that way: its line comes later, but nobody looks
at the offer again after it is collected. Of one that had some units filled on the other PC the rest is
missing. It takes the same cases, and a PC that syncs for the first time with a long history: pulling 20,000 orders took 8 s on one
PC with the site's handler, 60,000 took 30 s. When the lines come before the offer is collected, the next login counts all of it.

## An account with a new folder

The pull position is the profile's: every line the site had up to a rev was applied here. An account that gets another folder
(deleted and opened again, restored, rebuilt, upgraded again, first seen) doesn't have those lines. So its history is pulled again
from rev 0, as a repair does (`held`), and until it has all of it nothing of it goes up and this PC doesn't write its results.

- **The mark is in the folder**: `account.json`, section `sync`, `pull`. Missing: a folder sync hasn't seen. `held`: pulled again as a
  held account. `cursor`: the profile's own pull, which is at 0, covers it. `whole`: it has everything. A new folder has no mark by
  itself, so a crash between the folder and the pull forgets nothing. A folder that is set aside loses its mark first
  (`V2Runtime.folderOperation`), so it is pulled again if it ever comes back. A restore takes the mark out of the backup's state
  (`BackupService`).
- `SyncV2Engine.pullNewFoldersAgain` puts such accounts at 0 at the start of a round, and again after the pull (another PC's lines
  can have created one). An install's first pull isn't done twice.
- **Offers wait** as after a login, at most 15 s, and results until the pull is complete (`V2Runtime.pullAgain`). With sync off or the
  site not reachable nothing waits: the account goes on with what it has.
- **What was recorded without the site's lines is put right after the pull.** Missing purchases: the results are recalculated. An
  order that went on: this PC numbered its next fill as if the ones the site has weren't there. The site's fills stand, this PC's
  under those numbers are dropped, and what it saw beyond them becomes one more fill (`LedgerSync.overtaken`: 100 before the backup,
  300 on the site since, 1,000 seen here: a fill of 600). Until the last page is in,
  the order's fills are fewer than its line says, and nothing is recorded for it: an offer the game shows in between is kept in
  `slots.json` and looked at after the pull, also when the pull breaks off or RuneLite is closed (`FillCoalescer.waits`). A client that
  doesn't sync reads what sync says and the order's lines one after the other, and the other client can finish between the two: it reads
  both again then (`FillCoalescer.follow`), or units of the next order would count as this one's and go. What this PC
  records of an open order after lines of it came goes behind them (`journalChanges`): the numbers it knew are taken. A fill of this
  PC that the site did take, after refusing the one before it, stays. The same holds for two PCs that recorded one order without
  knowing of each other's fills, when it has one id on both. And for an order 1.x saved more of after the upgrade, when an
  earlier build of 2.0 rebuilt its account: that made one fill of what the site has as two. `firstParts` keeps how many units its first fill had when it was
  sent; when the site's fill with those units comes, the site's fills stand.
- **A failure keeps what was pulled**: `held` moves with every page, so a long history over a bad line, or into the site's rate
  limit, goes on where it stopped, after the usual backoff. The account asks for its next round itself.
- **The position only moves over lines that are on disk.** A page fails, and is pulled again, when 2.0 closes or the account's folder
  is replaced before its lines are written (`LedgerSync.journal`; only an account deleted here is skipped, and stays held). The
  same when a write fails: what was looked up about the page is forgotten, and when some of its lines did reach the disk the
  engine reads the ledger again, so the next round finds them there and adds only the rest.
- What the site has can't be rolled back by a restore: the trades since the backup come back with the pull.
- **What was deleted here stays deleted**, however much another PC plays that account: its lines are left on the site, nothing waits
  for them, and no folder is made (`V2Runtime.openSynced`). It opens again, and gets everything from rev 0, when it is brought back
  or logs in here. Deletes run on the ledger thread, so every write of pulled lines looks there, in the same task, whether the
  account is still open (`LedgerSync.journal`, `reload`): a journal line for a folder that has just been moved away would make a new
  one in its place.

Cost: one pull of everything the user has on the site, 5,000 lines a request (the site can't send one account's lines only).
Measured on a busy PC with the largest history (428,142 lines) against the real handler on one machine: 90 requests, 12 to 24 s
after a restore (its lines are here already), 24 to 48 s after a delete (everything is journaled again). Nothing is uploaded again. A trade
waits for the ledger thread 25 to 70 ms (p99) meanwhile. A normal history (22,204 lines): 8 requests, 1 to 4 s on the fake site.

## A pull changes nothing the player set

An account's results are derived from its trades, fills and choices. So a first sign-in, or any pull, can only change its profit by
changing those. Rules (`LatestEdits`, `LedgerSync.keepLatestEdits`, before the pulled lines are counted):

- **The latest edit stands**, wherever it was made: the marks of a trade (excluded, deleted, pool, note) and the choices. A line of
  the site that is older than ours, or the same edit with something cut out, is followed by ours again, which also goes up.
  Edit times count as they are, on the site too, also those of a PC whose clock is ahead: an edit is dated after the version it
  replaces. Two PCs that change the same version apart from each other can both date theirs right after it. The site keeps the one it
  gets first, and so does every PC: on the one that made the other, the site's line is written again behind it.
- **1.x didn't say when it marked a trade.** Such a mark counts from the offer's own time: it wins over a value nobody ever set, and
  loses to any edit made since. Without a time the site kept its own "not excluded" (a tie), the pull brought that back, and the
  duplicates 1.x had saved twice were traded again.
- **The real fill stands.** An account 1.x synced has fills the site made up of its trades, one each (`legacy`, seq 0). Ours goes up and
  replaces it. The site then voids every result on the made-up one, so an account's results wait until it is registered and its trades
  and fills went (`slice`).
- **What the site makes itself names no item** (`@i`): its voids, and its results for a site-only account. They get their items when
  they are journaled (`Hashes.itemsOf`), because a recalculation reads the journal by item: a void it misses would let the result count
  again, and have the one made instead of it voided.
- **Healing.** A folder synced by a plugin before these rules is looked over once (`edits`): marks and cut choices are written again, and
  the site's voids filed under their items. The results follow, here and on the site, by a normal sync.
- **Check.** Once per folder (`verified`), when this PC writes the account: the saved results add up to what is shown, and cover every
  unit sold but those listed as missing a purchase. If not, the account is calculated again, and the log says so.
- **The last version of a lot.** The lots recipes make (and the legs of transfers) are written again under their id when they change. The
  site keeps the version the account's writer sent last, whatever its time of edit. So where an older version is due, the newest goes up
  (`LedgerSync.newest`): after a lost answer the pull acknowledges the newest line only, and the older one alone would replace it.
  The newest is the version the engine goes by (`LedgerEngine.newerLot`): the one that arrived last, then the later line. It isn't
  always the last line, because a pull can bring another PC's older version after this PC calculated the lot again. A lot written
  again always arrives after the version it replaces (`Comp.lotArrives`), also when that came from a PC whose clock is ahead, or this
  one's was set back: else the result would go up without its lot, and the site refuses it.
- **Made and voided before it went up.** Such a result isn't sent. Its void is, in case an answer was lost and the site has it. The site
  answers `UNKNOWN_TRANSACTION` when it never had the result, and the void is dropped: the plugin relies on that code.
- **A trade of a 1.x result is deleted.** The result ends, on the PC like on the site (`LastVersions.gone`): a recalculation neither claims its
  units nor makes it again from the journal. When its purchase was deleted, its sale counts like one from after the upgrade: it is matched with
  what is in stock, or asked about (w3-migration.md, "Sales from before the upgrade"). An account that isn't on the site gets the result 1.x
  would show now from "Recalculate".
- **The trade is brought back.** What says that a 1.x recipe flip is there again is an ordinary choice (w3-migration.md, "A deleted trade
  that is brought back"), sent like any other. Its id is made of the ended result's (`again-…`), so two PCs that do it at once make one.
- **A 1.x result that has ended never goes elsewhere.** Voided here, with a trade that is deleted or excluded, or with a choice that stands
  for it (`Edits.takesOver`), it doesn't count on any PC. So it isn't sent (`LatestEdits.ends`). Nor is it moved to free units, or replaced by
  a copy of its numbers, when the site had other results on its units before this PC knew. It is marked dead, except a recipe flip and stock
  the upgrade closed that ended with a trade: only those lines say what was made of what, if the trade comes back (`staysWhenEnded`). They
  stay in the journal under `refused`, and get a void if this PC had none, so that they don't count again by themselves.
- **Which results stand.** Only the account's writer replaces results, and what it calculates follows from the last versions of the
  trades, fills and choices alone (records.md §7, "Replay"), whoever writes next. A PC whose plugin has an older engine version can
  bring its own results back when it writes.
- **A kill in between.** What is still to do about pulled lines is in the folder before they are (`look`): the marks to look over, and
  the check after voids. The check after a refused result is in the same save as the refused line that dies (`LedgerSync.acknowledged`):
  the folder has both or neither. The next round or start goes on with it. If the state can't be saved (a full disk), the plugin still
  knows both, and the next save has them. If the lines calculated after that can't be written, the account is calculated whole in the
  next round (`RemoteSettler.endSettle`).

**Recipes with several products** (a set taken apart: `co`, records.md 6.3) need record format 2 on the site (`schema` of its hello). An
older site cuts them out of the choice and refuses the result. Until the hello says 2, the choice, its result, the lots it makes and
the sales of those stay here (`later`): counted, not sent, no retries or repairs. Then they go up once (`schema`), also what an older
plugin had sent cut. The format isn't known before the first hello of a start, so lines wait in `later` then too, and go up right
after it. An answer of an old site after a hello of a new one (a deploy) puts them back, and another hello is asked for after 30 s,
then twice as long each time. They are never refused for good. A new PC has the site's cut version until then.

## One order, two PCs

A PC that was offline or signed out goes on with an order another PC had recorded, and can't know: it records it as an order of its own,
from its first unit. Once the account's writer has every line of the site, it makes one of the two (`SameOrders`), when it is proven that
they are one. The result is what the second PC would have recorded, had it had the first one's lines.

**When the player is asked.** When one order explains what both PCs saw, but it could also have been cancelled or collected and placed
again where nobody recorded it, both records stay and "To review" asks once whether they are one order. A wrong double can be answered; units
joined by mistake would be gone, and nobody would notice.

**Which ones** (`RecordedTwice`). Same slot, item, side, size and listed price. 1.x keeps no listed price, so an order that was running in a
1.x file is compared with those whose price can be its own: a buy never costs more than it is listed at, and a sale never brings less
(`SameOrder.alike`). Its gp is an average that 1.x rounded down, so it has room of 1 gp a unit. One that was over at the upgrade is like no
other: a year of the same purchase would be hundreds of questions. Then:

- **Two**, when anything contradicts one order. Its units and gp only grow, it ends once, and one PC at a time is logged in. So: units that
  one PC saw fill while the other one had some of them; fewer gp for more units; more units than it had at its end; another order with units in the
  slot in between. And, by the clocks, a sight with fewer units after one with more, or any sight after its end.
- **One**, with proof: a login found exactly the units and the gp the other PC had last seen. That both know its end is no proof: whole
  orders are all alike, and who buys the same all day has many of them. Never when one of them has no listed price: a 1.x file can be weeks
  old, and the same was placed again since. Nor when both were running in a 1.x file. The player says so then, and the record that stays gets
  the price the other one has.
- **Asked later** (`RecordedTwice.asksLater`): those pairs of 1.x files are asked about once somebody saw one of the two end. While the order
  runs, an answer would say what is in the slot, and the PCs go on with it under either id. Until then it counts twice.
- **Asked** otherwise: the login found more units than the other PC had seen. Also when there is proof, but the clocks speak against it.
- **Clocks.** Nothing measures how far apart two PCs' clocks are. What the times say counts from a minute on, against a proof from an hour
  on; up to that the player is asked. Units and gp count whatever the clocks say.
- **An end that was only guessed**, because a login found the slot changed, counts 90 seconds later (`SameOrder.overAt`): the login that
  recorded the second one may have ended the first itself.
- **Collected.** At the logout an ended order whose slot is empty, or has the next one without units, gets the time of that (`col`,
  records.md). A whole order just like it that a later login finds elsewhere is the next one then, and nobody is asked.
- **Only neighbours in time are compared** (`RecordedTwice.near`). Who buys the same all year has thousands of alike orders, and each was
  compared with every other one, on the ledger thread. An order that was over an hour before the next one began is another one. One that a
  login found whole, or that nobody saw end, is compared back or on to the next one like it whose times are known.

**When they are one:**

- **The first record stays.** It gets the units the second one has beyond it as fills of its own, with the times and the arrival the
  second PC gave them, and the end one of them saw.
- **The second one is a copy**: deleted, with `sa` naming the first. It isn't among the "Deleted trades", nor in the buy limits, nor in
  the exported tables. The log says how many were found.
- **Marks and choices** made on the copy go to the same units of the first (`MovedChoices`). A choice about units that are in several fills
  there is one for each: the first part keeps its id, another is `<id>.s<n>`, from the `n`-th unit of the choice on. So are the lots of a
  transfer or a recipe, and the choices about those. If both were marked, or units of both were written off or moved, the last edit counts
  for those units.
- **Results of 1.x** that name the copy (its order ran on while the PC was upgraded) end, as with a deleted trade. A sale finds the same
  purchase in the first record. What a recipe flip was made of, and the stock 1.x had closed, are said again as "Bring it back" says them
  (w3-migration.md), on the first record's units, so the profit is 1.x's (`Copied1x`). Units the other PC sold are not closed. When both
  PCs were upgraded, one's 1.x can have closed as old stock what the other one's used in a recipe flip: the flip has the units, and the
  closing is said again without them. The units go by their place in the order. A closing that doesn't count, as its upgrade was later than
  the site's, isn't said again either (`LatestEdits.namesACopy`).
- **The writer does it** after each pull that brought orders, before its results are calculated, and once for the whole history of a folder
  (`same`). Everything follows from the last versions of the lines, ids and times too: two PCs that both do it, apart, write the same,
  and doing it again changes nothing. When a PC that didn't know lets the copy grow, marks it or chooses about it, the first one follows.
  When what it adds can't be of the first one, the copy counts by itself again.
- **The PC that plays it** goes on under the first one's id as soon as it reads that (`FillCoalescer.goOnAsTheFirst`), unless that one is
  over and the slot has more units: then it is the next order.

**The answers** are choices like any other, so they sync. "Remove the extra order" deletes the one with fewer units, with the question as its
key (`broken:<item>:<ids>`): it is a copy as above for as long as that answer stands, and the sales it had are matched to the other one.
"Both orders are real" keeps them apart for good. Taking the first answer back makes them two again, with two exceptions. What filled since
and was recorded under the kept one stays there. And when the kept one's units are known from later on only (its PC had never played the
account), they are joined for good, or sales in between would lose their purchase. The order is then the record with fewer units, which the
answer deleted. If the player had also deleted that record by hand, where nobody had heard of the answer, that was about its few units:
it is taken back (`MovedChoices.withoutOlderDeletes`).

**Two orders under one id** (`TwoUnderOneId`). Both PCs knew an open order; it ended on one of them, offline, and the same was placed again;
the other one takes that for the order it knew. The site has the fills of the PC that came first. The other PC's are an order of their own
then, `<id>.<time>`, with the choices made about them, and what waited in `slots.json` (`AccountRuntime.goesOnAs`): the player can have
logged out before the pull was complete. What both knew is of the order that ended first (`RecordedTwice.withoutTheOneBefore`).
Not in a folder that doesn't have all of the site's lines yet: after a restored backup it is this PC's own order that the site has.

*When another client of this PC plays that order*, it goes on writing under the first id, with numbers and units counted from what it had
seen. The client that syncs can't change the other one's `slots.json`, so it judges what comes through the inbox before it is journaled
(`LateUnits`). While the site's fills are still coming, the lines wait in `account.json` with what the PC had seen of the order, and they
also help to tell the two orders apart. After that, `wentOn` in `account.json` says which order the first id stands for here: later lines go
to that one, and the other client reads it, saves the right id (`slots.json`: the note goes with the first line under it, and a client that
is killed right then goes on under what it saved), and writes the order's line once under it. When the client that syncs saves the account
again at each look, it records nothing and looks again at the next round of what the other one wrote (`AccountRuntime.looksAgain`). When it
takes over from the one that syncs, the fills that came in just before have the numbers of its next ones, so it reads its open orders again
(`V2Runtime.promote`). An order's line says how many units it has, so a batch that is read again after a kill adds nothing. A fill whose number the
site has another fill under is judged the same way when it comes after the site's: without that it counted for nothing.

**A PC that was away pulls before it pushes** (the first round after a hello): the site keeps the units a trade once had, so what this PC saw
of the next order would stay on the one that ended. It is the pull the round makes anyway.

**What stays wrong**, all of it only when PCs played offline or signed out:

- One record can span two orders: its PC had the first one open, that ended elsewhere, and it found at least as many units of the next one
  just like it. It contradicts both other records, so it counts besides them, and nothing asks.
- A finished order that no login saw running isn't recorded, as on one PC: it is mostly one recorded before, not collected yet.
- Two orders are joined, and nothing asks, when the second one looks exactly like the first where nobody watched: one PC, offline, last saw 8
  of 100, the order was cancelled and placed again on mobile, and it has 8 again, for the same gp, when the other PC logs in. 8 units are
  missing then. What that login found is what proves one order otherwise.
- The player answers "one order" on one PC, and deletes the record with fewer units by hand on the other one after that, but before it hears
  of the answer. When the order had become that record in between, all of it is deleted, until "Bring it back".
- An order that was over in one PC's 1.x file and still running in the other's isn't compared: its units there count besides it, and nothing
  asks.
- An order that was running in both 1.x files counts twice while it runs, and stays so when no PC sees its end: nothing asks. When it is over
  and not collected yet, a login that knew it by the other PC's record too can finish that one as well. So can one that three 1.x files had, or
  one in a slot for which another PC's file still had the order before it: what is known of that then looks like another order in between.
- Two orders under one id, when the first one's end reaches the site between the second PC's pull and its push, so within one round of
  both: the second PC's line replaces that end before anybody reads it, and the two stay one.

Tests: `RecordedTwiceTest`, `SameOrdersTest`, `TwoUnderOneIdTest`, `OneOrderOrTwoTest`; in `MultiPcSyncTest` `anOrderTwoPcsRecordedApart*`,
`oneOrderOrTwoIsAskedOnce`, `theSamePurchaseAllDayAsksNothing`, `theNextOrderIsTakenForOneBothKnow`, `randomOrdersJustAlike`; for those of 1.x files `anOrderRunningInBoth1xFilesIsAsked` and
`randomOrdersRunningAtTheUpgrade`.

## Who writes an account

Facts (trades, fills) and choices (decisions, policies, user movements, account records) are written by every PC.
Derived lines (v2 transactions, voids, engine movements) are written by one PC per account: the **writer**, the holder
of the account's site lease (`POST lease`) once its pull reached the lease's `acquiredRev` (pull before match). Every other PC is a **follower** of that account.

- The engine (`LedgerEngine.setSyncFollow`) journals only facts and choices for a follower account. It lists only
  transactions it holds, never repairs, and remembers the items it left waiting. When the PC becomes the writer
  (`setSyncWriter`), what waited is settled and repaired at once, and the same round pushes it. The items are saved with
  the derived state (`waits`): that has the results already and the journal hasn't, so after a restart nothing else would tell.
- Remote lines (`appendRemote`) are journaled verbatim, marked `@s` (pulled: never pushed back), at their original
  arrival time. Legacy v1 results are kept (L2), unless the site voided them: a trade of theirs was deleted. `settleRemote` then recalculates the components they touch. So a
  follower's book equals a clean open of the same journal, and equals the writer's.
- **Linked accounts.** After a transfer ("Bought on another account") the results of each account are written by the PC that writes
  *that* account, in that account's journal. A transfer gives the receiver a lot of its own, so no automatic result uses
  another account's units, and the site checks only the lease of the result's own account. So Main can be played on one PC and Alt
  on another at the same time. A trade or choice of one account can change the other's results: this PC journals the part of the accounts
  it writes (`Journal.ownLines`), the rest waits for its writer (`SyncRoles.resultsWait`; the lease is asked for if this PC
  played that account). The owner is read from the line, not from the known links: the first link is in the same batch. It waited
  for a PC with every lease before, and two PCs that each played one account never got them: the site missed those flips.
  A PC can also change the results of a linked account it never played (it has Alt, and takes a move to Main back). It can't write
  those, so a PC that did play Main asks for its lease when a *pulled* trade or choice touches linked accounts
  (`SyncRoles.changedElsewhere`), also when nobody is logged in to Main. The site kept Main's old result until its next login before.
- **Groups** share units, so their members' results are still written only by a PC that writes all of them
  (`SyncRoles.writesResults`). Groups aren't in 2.0's sync (`GROUPS_READY`), the engine's rule is held by
  `LinkedAccountsWriterTest.aGroupIsWrittenByOnePcOnly`.
- The lease is wanted for accounts played on this PC (`V2Runtime.playedAccounts`), and for accounts that have work
  waiting for a writer (after a rebuild: whatever the new folder has and the site lacks). Others are released, and `logout()`
  releases everything.
- **Only accounts this PC plays** (`SyncLedger.playedHere`: logged in here, or an offer, a local trade or fill line,
  in its journal; a 1.x history upgraded here counts) are ever leased or have derived lines pushed. An account whose
  lines all came from the site or other devices stays a follower whatever the ledger says waits: its writer, or the
  site matcher for a site-only account, writes its results. `SyncV2Engine` refuses its lease and its push (logged once,
  `SyncV2Status.notPlayedHere`), and after a complete pull drops what an older plugin derived of it. The answer is kept
  in `account.json` (section `sync`, `played`; `playedScan` holds how far the journal was read). Beta: a PC that never
  logged in pulled the user's history, took the lease of a site-only account and pushed 50k transactions for it.
- **Local mode**: signed out, sync off, an incompatible site, or offline for one lease TTL since the first call that
  failed (`LOCAL_AFTER_MS` until a hello gave the TTL): every account this PC plays is written here, as without sync (`LedgerEngine.setSyncWriterAll(true, played)`);
  one only pulled here stays a follower, and one that gets an offer recorded or a login meanwhile writes from then on. When back online, accounts follow until their leases say who
  writes. Derived lines made meanwhile are pushed if this PC gets the lease. If another device holds it, they are marked
  dead (`JournalLedgerStore.markDead`, storage.md "Dead lines"; reads skip them) and their items recalculated:
  the writer's results arrive with the pull.
- **A result left to the writer isn't forgotten.** That writer can give the lease back before it pulls the trades of this PC, and a PC
  leaves what pulled trades need to whoever made them: the site then never got the result. So the PC that drops a result asks for the
  lease (`LedgerSync.waitsForItsWriter`), as often as after any refused lease (15, 30, 60 s, then at each renewal), until the site's
  results are what it calculates or it wrote them itself. It is saved, so it goes on after a restart. If that PC never comes back,
  the next one that plays the account writes the result: it knows since its pull that one is missing (`SyncRoles.waitingItems`).

## One round

1. `hello` once per session. Every request carries `X-FU-Client` (plugin version) and `X-FU-Protocol` (2, 3). Protocol 3 has
   the requests of 2, and tells the site that this plugin keeps the rules above. A site
   that speaks neither (`protocols`, else `protocol`), whose `minClient` is above this version (enforced from
   plugin 2.x on), or that answers 426 / `CLIENT_TOO_OLD` / `UPGRADE_REQUIRED` is `INCOMPATIBLE` for an hour (local
   mode). `lease.ttlMs` sets how long offline lasts before local mode. On `resync` (the site
   has less than this PC saw) the cursor goes back to 0 and every line is queued again (`resendAll`).
   Push results are matched to the batch by kind and record id; an answer that doesn't name the batch's records
   leaves it unsent. Pulled records this version can't read are skipped, and the first page that had one is kept with
   the plugin version: after an update the pull starts there again.
   When others wrote since this PC was here last, that is pulled now, before anything goes up ("One order, two PCs").
2. Push facts and choices, of the accounts played now first. An account's `acct` record goes first until the site accepted it: it registers the account,
   which its other lines and the lease need. (An account without that record would never sync: `V2Runtime.named` sees to it.)
   The derived lines of accounts that already write go in the same push, with `seen` (below).
3. Leases: acquire the wanted accounts, renew those due, release the others.
4. Pull every page, unless an answer of this round says there is nothing new. Records of an account this PC can't apply now (another RuneLite client writes the profile, or the
   account is read-only here) are **held**: the cursor moves on, and the account's held-from cursor is saved. They are
   pulled again (`only` = those accounts, at most `MAX_PAGES_PER_TICK` pages a round) once they can be applied, so
   nothing is skipped for good. An account this PC
   has no history of (played on another PC, or a brand-new install) gets its journal opened here
   (`V2Runtime.openSynced`). How far a held account got is saved with each round, also when it failed.
5. `pullDone` settles what was pulled. Accounts whose lease is held and whose cursor reached `acquiredRev` become
   writers.
6. Push what is left: the facts recorded meanwhile (offers that waited for the pull) and the derived lines of writer accounts.
   Accounts whose lease is held by another device drop the derived lines
   they have not pushed.

Push results:

- `ok` / `merged` / `unchanged`: out of the outbox.
- `LEASE_NOT_HELD` / `PULL_REQUIRED`: the writer flag goes off and the lease is checked again. The lines stay pending
  until the next round pushes them or drops them. A `PULL_REQUIRED` for `seen` is no lease trouble: the same round pulls
  and pushes them again.
- Any other rejection: kept, retried after 30 s, doubling up to an hour. The list survives restarts (`account.json`
  section `sync`, `retry`); `LedgerSync.rejectedWaiting` counts them.
- A push that fails (offline, 5xx, lost answer): its lines are pending again at once (`unsent`). A lost answer after the
  site applied the push is answered `unchanged` next time.

Failures back off 5 s to 5 min, or `Retry-After`, plus a random part as long as the wait (a minute at most).

## How often it calls the site

A round runs every 30 s, at the next tick after an offer was recorded, and when a lease is due. It reads the local ledger
and calls the site only when it has to. Every answer of the site names the user's latest rev; the engine keeps the rev up
to which it has seen everything (`known`: pulled, or its own push when nobody wrote before it). Same rev, nothing to pull.

| state | calls |
| --- | --- |
| logged in, nothing happens | the lease, every 2 minutes; every 4 after 10 quiet minutes (`idle`) |
| an offer recorded | one push: facts and results together; at most one every 15 s (`PUSH_GAP_MS`) |
| more of a running order recorded (records.md §8) | it goes up with the next round, no round of its own: at most four a long order, then one an hour |
| another device wrote | seen with the next lease or push answer, then one pull |
| nobody logged in | one pull every 8 minutes |
| login, "Sync now" | the site is asked at the next tick |

- **The site sets the pace.** A lease answer carries `renewMs` and the TTL it granted (3 minutes, 5 for `idle`). The plugin
  keeps the interval between 15 s and 10 minutes and under 85 % of the TTL, and takes a random 0 to 15 % off, so PCs that
  started together drift apart. A client nobody is logged in on follows the hello's `renewMs` (4 times as long).
- **`seen`**: results are matched on this PC, so they must not go up when another device wrote in between. A push that
  carries results says `seen` = `known`; the site refuses the results (`PULL_REQUIRED`) and stores the facts when the
  user's rev is another one. Only right after the same round reached the site's latest rev no `seen` is sent, as before. The
  last push of a client that stops says it too: results refused then wait for the next start.
- **A PC crashes**: another one gets its account's lease when it runs out, 3 minutes after the last call (5 when nothing had
  changed for 10 minutes). It asks after 15, 30, 60 s and at the end of it (`expiresInMs`). Its own trades go up at once
  meanwhile, their results when it writes. The crashed PC, started again, gets its lease back at once.
- **Another PC's trades** show here at the next renewal: up to 2 minutes later (4 when idle, 8 with nobody logged in). A login
  doesn't wait for that: it asks.
- **After a failure** the next round starts with a hello, so an answer that got lost is found: the site's rev is past `known`,
  and the pull brings this PC's own lines back.
- **A site that lost data** (a restored backup) names a rev below `known`, or a push's `base` is: everything is queued again.
- **An older site** (no `seen` in the hello's `features`): a pull every 30 s, facts and results in two pushes.

`SyncPaceTest` holds these numbers (simulated clock, the plugin's 5 s tick), `MultiPcSyncTest.requestsOfHalfAnHour` prints
them against the fake or the real site. The JWT exchange (every 15 minutes) comes on top.

## The outbox

The journal is the outbox. `account.json` section `sync` holds, per account and month, two offsets: `pushed` for facts
and choices, `pushedD` for derived lines (each phase's scan skips the other's lines). Positions are per month
(`AccountStore.monthEnd`), so a line appended to an older month is never passed over. A scan stops moving a month's
offset at the first line that isn't done (accepted, remote, dead, in the retry list, refused, or not synced). A line
is in flight from `pending` until it is acknowledged or `unsent`. Content hashes of each journal (fills by trade and
seq) skip remote copies of lines this PC already holds.

Saved with the offsets:

- `acked`: derived lines accepted past `pushedD` (an earlier line still waits). They are never dropped (B1).
- `retry`, `refused`: lines rejected for now, and lines given up on (below).
- `keep` / `keepSet`: after a resync (`resendAll`) the offsets go back to 0, and what they covered is kept here, so the
  resent derived lines aren't taken for unpushed ones if the lease moves before they go up again. `keepNot`: the lines
  under `keep` the site had refused (retry or refused then): not kept, so they can be dropped (m-new-3). All three are
  forgotten once the derived offset passes them again.
- `registered`, `reconciled`, `merge` (counts of what a reconcile replaced, below).
- `leased`: the lease of the account was asked for once. The site matches the trades of an account no plugin ever leased, whenever
  somebody looks at them, so every account that is sent gets one, also one with nothing but results from 1.x.
- `pull`, `overtaken` and `firstParts` (above); `leftOut` and `linked` ("Every account of this computer").

In a folder made anew (a rebuild) the lines are others, at other places: the offsets, `acked`, `retry`, `refused`, the kept and
replaced positions, `overtaken` and `pull` stay behind, everything else goes along (`LedgerSync.forNewFolder`). The lines the pull
shows to be on the site already aren't sent again (`Acct.onSite`).

**A pull acknowledges.** A pulled line equal to one of this PC's own unacknowledged derived lines (same content: the
push went through, its answer was lost) acknowledges it, and that is saved (`acked`). A pulled transaction or void with
the **id** of one of this PC's own lines but other content (the site stored it differently, or another PC's upgrade of
the same 1.x file sent that result first) replaces it: this PC's line dies, the site's is journaled
(`merge.siteVersion`). So an acknowledgement doesn't depend on the site echoing a line byte for byte (m-new-4), and the
same result never counts twice. `dropDerived` (lease held by
another device) never drops a line that is acknowledged, kept, in flight, or the site's: only lines the site never
took. B1 was a lost answer, then the lease moving: the PC dropped its own accepted results and recalculated them, and
the site and every PC lost them. It does drop those the site refused, which the cursor has passed. One of them can be the result of a
linked account that was removed on the site (a choice made without sync puts it in this journal): when another PC writes this account by
the time the site has the other one again, only that one's writer can still send it.

Slices: `pending`, the hash refresh of a pull, `dropDerived` and a reconcile read the journal on the ledger thread in
slices of 40 ms (`SLICE_NS`), resuming where the last one stopped, so a live trade waits at most one slice. Months are
skipped by their size, and row groups by their offsets (`AccountStore.scanMonthFrom`). The first upload of a large history is linear:
Novitas (429k lines) against the real handler on one machine: first upload 246 s → 90 s (182 requests); a fresh PC's
full pull 98 s → 55 s (89 requests) with prices.osrs.cloud PR #64 (the pull query used no index: every page scanned
and sorted all rows past the cursor). What is left of the pull is mostly the one derivation of the whole account at
the end (`settleRemote`), JSON decoding and hashing each pulled line once.

**The settle** (`LedgerEngine.settleRemote`) recalculates what a pull touched in slices of about 40 ms, so a live trade
never waits for a whole account (a fresh PC's pull of Novitas ended with one 16 to 28 s ledger-thread task before). A
whole-account rebuild reads one month per step to find the items and choices, indexes each month by item (one month per
step: a batch of items then reads only its own lines), then rebuilds the components in batches of about 25,000 lines:
the batch's lines are read a month per step, replayed on a worker thread (`flipping-settle`: the replay is pure, it
reads no engine state; the ledger thread runs other work meanwhile), and taken in one component per step (the repair
journals there). Meanwhile its
accounts are *settling*: their offers wait in `.pending` and are recorded at the end (as during an upgrade); any other command or
read of them finishes the settle first; no snapshot is published (the previous one stays, no half-built book shows),
their derived state isn't saved, and totals leave them out. Other accounts' work runs between the slices.

The daily seal (`AccountStore.sealDue`) runs about 50 ms per tick (at least one month), and the rest waits for the next
tick: a fresh PC's pull leaves years of plain months, and sealing them at once held the ledger thread for about 10 s.

What a trade waits for the ledger thread during a fresh PC's pull of Novitas (`MultiPcSyncTest`, fake site, a probe
every 20 ms): worst 28.3 s before, 265 ms now (p99 130 ms, 9 of 1,169 probes over 150 ms: a month indexed or sealed
at once, about 100 to 240 ms for the largest months). The pull itself went from 56 to 52 s. Against the real site
handler (`sync-v2-test-server.ts`): worst 301 ms, p99 123 ms, 15 of 2,024 over 150 ms.

Pulled pages: each line goes to the month of its own arrival time (`LedgerEngine.appendRemote` groups a page by month).
A page went to the month of its first line before, and item reads that start at a month missed the rest.

## Push results

- `ok` / `merged` / `unchanged`: out of the outbox.
- `LEASE_NOT_HELD` / `PULL_REQUIRED`: the writer flag goes off and the lease is checked again.
- `LEASE_NOT_HELD` for a result of *another* account in this journal (made without sync, where a choice's results all go into the
  journal it was made in), when this PC doesn't write that account: the line is marked dead and its items wait for that
  account's writer, maybe this PC later (`LedgerSync.leaveToItsWriter`). It was sent and refused every round before. Never a line
  the site has: it answers `unchanged` for that one before it looks at leases.
- `ACCOUNT_OWNED_BY_OTHER_USER`: the account belongs to another site user (below).
- `ACCOUNT_REMOVED`: the player removed the account on the site (below).
- `UNKNOWN_TRANSACTION` on a void, whose transaction never reached the site (dead, refused, or never pushed): settled
  here (M4). Both sides agree it doesn't count.
- `FILLS_INCONSISTENT` on a fill whose number the site has: the first one stays there.
- A refused result this PC has voided meanwhile (its fill has the site's version now): the result and its void are marked dead. Not a 1.x recipe flip ("A 1.x result that has ended", above).
- `OVER_ALLOCATED` where this PC voided every result in the way: sent again. The site takes a push's voids first, so a result
  that goes up together with its void is there for one more round.
- `INVALID` on a result: the site's rules don't allow it. It stays here and counts, and isn't sent again (`refusedForGood`).
- A recipe with several products, or the sale of one of them, on a site of format 1: see above.
- `OVER_ALLOCATED` when the answer says that others wrote since this PC last pulled: pulled first, then sent again if it still stands
  (`SyncV2Engine.pullFirst`). A computer that slept while another one played pushes before it knows; the site checks the lease for
  automatic results only, so a sale the player matched is refused for its units.
- Other `OVER_ALLOCATED` on a derived line, or a derived line refused three times: the line is marked dead and the account
  **repaired**: held from rev 0, pulled again, and its components recalculated before it may write again (M4). Repairs
  are 30 s, 2 min, 8 min, 32 min, about 2 h and 8.5 h apart (saved in `account.json`, `repairs`), and stop after six:
  a refusal that survives that many is a rule mismatch, so its line is refused for good and the account shows
  `REPAIRS_STOPPED` in the status. A refusal more than a week after the last repair starts the count again.
- A 1.x (legacy) result refused `OVER_ALLOCATED`: another result on the site holds those units (another PC's 1.x sale of
  the same stock, or a 2.0 result). It is replaced by a **numbers-only** copy, `<id>.n`, on no lot, with 1.x's numbers
  (`merge.legacyNumbersOnly`), journaled in the same ledger task the refused line dies in. Its profit is never lost (N1).
  1.x's closing of old stock (`lc-`) has no numbers without its lots: it closes the units the other result left, or is dropped when
  that one holds them all.
- A 1.x result refused `IMMUTABLE`: the site has the same result from another PC's upgrade of the same file (only the
  conversion time `cr` differs). This PC's copy dies; the site's comes with the pull (`merge.legacyAdopted`).
- Any other rejection: retried after 30 s, doubling up to an hour, then **refused for good** after 10 tries
  (`refusedForGood` in the status). The lists survive restarts. An account record is never refused for good, as nothing of the account
  would go up: after 10 tries it goes once a day, and at every start.
- A push that fails (offline, 5xx, lost answer): its lines are pending again at once (`unsent`).

Failures back off 5 s to 5 min, or `Retry-After`, plus the random part. An unexpected exception in a round backs off too.

## Device identity (B2)

The lease is per device id, and the site treats a request with the lease's device id as the holder. The id was the
random install id saved in the plugin folder, so a copied folder (a backup restored on a second PC, a synced folder)
gave two writers one id: both pushed derived lines as the holder. `DeviceIdentity.of(installId)` is now a name UUID of
the install id **and** a machine fingerprint (host name, Linux machine id, OS, user name and home folder; nothing of it
is stored). A copy on another machine gets another device id; the same folder on the same machine keeps its id across
restarts, so the lease survives a restart. Not MAC addresses: they change with network adapters. Limit: a cloned VM or
disk image that keeps the host name and user still collides.

On macOS a GUI app has no host name in its environment and there is no `/etc/hostname`; the network host name follows
DHCP or reverse DNS there (and can block for seconds). So the Mac's hardware UUID is used (`ioreg -rd1 -c
IOPlatformExpertDevice`, `IOPlatformUUID`), or its computer name (`scutil --get ComputerName`), each read once through
`ProcessBuilder` with a 3 s limit; the network host name only when both fail. No native library.

## Accounts of another site user (M1)

A lease or push answered `409 ACCOUNT_OWNED_BY_OTHER_USER` concerns one account: another osrs.cloud user synced it
first. That account is written locally on this PC (as in local mode), its lease is asked again after an hour, and its
lines aren't counted as rejected. Every other account syncs on. An account's first line is its account record, alone,
until the site has it, so a foreign account costs one refused line, not its whole history. The status lists each
account's state (`SyncV2Status.accounts`: `WRITER`, `FOLLOWER`, `OTHER_USER`, `REMOVED`, `VANISHED`, `CATCHING_UP`, `REGISTERING`, `MERGING`,
`REPAIRS_STOPPED`). It stays written here across its hourly lease check (it flipped to follower and back every hour,
m-new-6). Pulled voids of transactions this PC doesn't have are ignored and counted (`SyncV2Status.orphanVoids`, m4).

## An account removed on the site

The player can remove an account on osrs.cloud. The site then refuses each of its lines with `ACCOUNT_REMOVED`, and answers its lease
with 404, `ACCOUNT_NOT_REGISTERED` and `removed: true`. Its history here stays, and goes on:

- This PC writes its results itself, as for an account of another user. The page says so at the account's name,
  with a "Send again" button (`AccountState.REMOVED`, `CloudSnapshot.Gone`; also for an account only another PC plays).
- **Nothing of it is sent but its account record**, once a day and at every start (`REGISTER_AGAIN_MS`). That doesn't bring it back
  there: only the player does, on the site. `removedThere` and `registered` in the account's `sync` section say so over a restart. An
  account that came from the site has no record of this PC: its newest one is sent then.
- **Allowed again**, the site takes the record, and everything that waited goes up: what was recorded meanwhile, and what was refused.
- **"Send again"** (`SyncControl.sendAgain(hash)`, `SyncV2Engine.sendAgain`) doesn't wait for the daily try. Contract:
  - Call it after the site allowed the account again (`POST /restore`). It returns at once and never waits; any thread.
  - At the next tick everything this PC has of the account goes back into the outbox, the account record first: also what was sent,
    refused for good or waited. The sync's own order holds: record, trades and fills, then results once this PC has the lease.
  - Lines that came from the site or from another PC aren't sent, only the account record. The site has them after a removal on its
    page. After a deletion by hand it doesn't: see below.
  - It is safe at any time and more than once. The site knows each line by its id, so nothing counts twice; it costs the traffic of a
    first upload.
  - Still removed on the site: one refused record, and the account waits as before.
  - It is kept over a restart (`sendAgain` in the account's `sync` section, until the site takes the account record), so it may be
    pressed offline. Only an account that isn't open at that moment is forgotten when the client closes.
  - The result shows in `SyncV2Status.accounts`: `REMOVED` or `VANISHED`, then `REGISTERING`, then `WRITER` or `FOLLOWER`.

**Deleted there by hand** (its rows are gone, nobody "removed" it). The site then answers `ACCOUNT_NOT_REGISTERED` for an account it had
(`registered` is true here), to a lease or a push:

- The account is treated as removed, and its record isn't sent either, not even at a start (`vanishedThere`, `AccountState.VANISHED`).
  The site would take that as a new account's. It waits for "Send again", or until another PC sends it.
- **A new account record of an account the site had** (a rename, a rebuild) waits until the site says that it still has the account
  (`LedgerSync.isThere`): the lease is asked first, by a PC that doesn't want it as a release. Otherwise a rename would bring the
  account back, with only what is played from then on. The answer holds for a minute.
- After a `resync` (the site lost data) it goes up again. `resendAll` clears `registered` in every folder that is open and writable,
  before the cursor is saved, so a session that ends in between is told `resync` again. An account that wasn't open then is put back when
  the site doesn't know it, in the same session only. If it opens in a later one, it is shown as `VANISHED`. An account this PC never
  played, all of whose lines were pulled, isn't put back: that is for a PC that played it, or for "Send again". It came up empty
  otherwise, also when it had been deleted on purpose (`foldersOfAccountsRemovedFromTheSiteStayHere`).
- **After a restored backup of the site** a PC can also miss the `resync`, when another PC came first and sent more than it knew of. Its
  accounts that the backup didn't have are shown as `VANISHED` too. In both cases "Send again" is the way out.
- **"Send again" on one of two PCs** sends what that PC recorded. What the other one recorded stays away from the site, and nothing says
  so: that PC sends it when "Send again" is pressed there too. With both pressed, a sale of the second PC can be missing on the site until
  a restart. Only somebody who deletes rows in the site's database gets there.
- An account that never went up isn't meant: `registered` is false. Neither is one that the same push registers.
- Another PC that had pulled the account keeps what it has. If the account is recalculated before it is sent again, that PC has the old
  results as well until it writes the account or calculates it again.

Tests: `aRemovedAccountIsAllowedAgain` (never sent, sent before, only pulled before; for 1, 12 and 60 hours; restarted or not),
`everythingIsSentAgain`, `anAccountDeletedOnTheSiteByHand`, `sendAgainIsKeptOverARestart`, `anotherAccountsResultWaitsForThatAccount`,
`theSiteLostItsData`.

**Only the account a line names is gone.** Without sync, a result of Alt can be in Main's journal (units moved between them). The site
judges each line by its own account, so its answer is about Alt:

- Alt is marked, not Main. Main syncs on.
- Alt's lines in Main's journal wait there without being sent (`LedgerSync.waitsForItsAccount`), also while Alt isn't registered yet or
  belongs to another user. They go once the site takes Alt's account record.
- When Alt isn't on this PC, nothing here hears of that: its lines are tried once a day, and at every start.

## Held accounts never write (M3)

An account whose pulled records are held (this PC can't apply them yet) is never made the writer, even if its journal
has derived lines waiting (`needsWriter`). It would have pushed results computed without the held records.
`dropDerived` doesn't run for it either. Both happen once it caught up.

## Two 1.x histories of one account (M2)

The same 1.x offer has the same trade id (its v1 uuid) on every PC, and its fill is `(tradeId, 0)`, so the facts of
two 1.x files merge by identity: shared offers are one trade, each file's own offers are added. The results need a
choice, made at the account's first complete pull after the upgrade (`LedgerSync.reconcile`; nothing of the account
goes up before it):

- This PC's account record is dropped when the site has one. The site's freeze cutover stands; a later one would
  freeze the other PC's 2.0 results.
- This PC's 1.x results sold at or after the site's cutover, or all of them if the site has no cutover, are dropped:
  2.0 matches those sales from the fills. Not when the site's cutover is this PC's own: then a rebuild made them again, just as the
  site has them, and the pull skipped the site's copies. Old stock is closed at that very moment, so its closings were dropped here:
  this PC had more units than the site, used them for later sales, and the site refused those (`OVER_ALLOCATED`).
- This PC's 1.x flips and recipes are dropped when the site counts the past from zero. The old stock such an upgrade closed says so
  (`pv: fresh@1`, not `legacy@1`). That the site has no result of 1.x doesn't: the first PC's file may just have no sale.
- The other way round, this PC started at zero while sync was off, and the site has the same upgrade in another way: this PC's
  closings are dropped. They hold units that are in results or open on the site.
- A 1.x result whose id the site has (the same sale, from the shared part of both files) is dropped: the site's counts.
- A 1.x result on units the site's live results already use (both files sold the same stock after they diverged, or
  the other PC's 2.0 sold units this file's 1.x sold: carried-in stock) is moved onto units of the same buys that
  nobody uses, with 1.x's numbers (`<id>.m`, `merge.legacyMoved`). When there are none left (the two files together
  sold more of those buys than they hold), it is kept as a numbers-only result on no lot (`merge.legacyNumbersOnly`),
  as 1.x does with a sale it can't match.
- A 1.x result the site voided when the account gave its 1.x file back, and that has the file again now, goes up under another id
  (`<id>.r1`, then `.r2`): a voided one stays voided. Not when a trade of it is deleted or excluded by now.

**The way the past counts is the site's.** The account says so from then on (`V2Runtime.countsLike`), also when its upgrade here chose
another. When the site has nothing of 1.x that tells, the choice stored here stays (`V2Runtime.modeOf`). A rebuild in another way would come undone at the next pull, so the window offers none for an account the site has
(`MigrationStatus.onSite`). Changing it on the site too isn't built.

**What 1.x did after the upgrade is 2.0's to count** (`V1Baseline.compute(data, until, then)`). The file goes on: a 1.x client can
trade on the same profile, and 2.0 writes its own trades into the file when asked. Its trades come in as facts, and a rebuild makes
1.x's results only of what was there at the original cutover. It made them of every sale once: those counted twice, as the site and
the engine match a sale after the cutover themselves.

- 1.x keeps only an order's last snapshot. An order that was running at the upgrade and went on is therefore taken as the upgrade read
  it, from the journal (`V2Runtime.noteThen`), and keeps 1.x's result and closing of those units. Its later parts are carried over
  like all else 2.0 recorded since. A folder an older build calculated again has the order as one: it counts as one from after the upgrade.
- 1.x takes an order that goes on out of its list and adds it at the end, and it pairs in the list's order. `V1Baseline` puts such an
  order back in front of what was saved after its last change before the upgrade. Another sale got a 1.x result otherwise, and the site
  had one too many (`anOrderThatWentOnKeepsItsPlace`).
- The same when 1.x saved more of an order with a time from before the upgrade, and for the orders of its recipes: a dearer rest changes the
  order's average, and with it what the recipe made. 1.x drops an order that runs from its file once the next one is in its slot: what the
  upgrade read of it comes from the journal too (`Then.dropped`). An order the clock had dated after the upgrade was in the file and counts;
  its id is in account.json (`migration.ahead`). Test: `ordersThat1xChangedSinceKeepTheirResults`.
  An order that came from another PC isn't one of those, though the file lacks it and it is older than the upgrade: 1.x's result of it is
  the site's. account.json has how far the lines read from the file go in each month (`migration.ofFile`), and which of those a rebuild
  didn't find in the file any more (`migration.dropped`). Before that, a rebuild made 1.x results of the other PC's orders too, paired in
  another order now and then: the site had one result too many (`aRebuildMakesNo1xResultsOfAnotherPcsOrders`).
- A released 1.x saves an average price without its fraction, for every order of the file: also those 2.0 wrote into it, and those 1.x found
  finished in their GE slots at a login. Where the journal has the exact price of an order and the file as many units for the estimate, a
  rebuild takes the order from the journal, with its parts (`V2Runtime.noteExact`). The site refuses a fill that has other gp than the one it
  has (`FILLS_INCONSISTENT`), and with it every result made of it: a rebuild took those results off the site for good, and a new PC didn't
  get them (`aRebuildKeepsThePrices1xDropped`).
- A purchase or sale older than the upgrade that 1.x only saved after it doesn't change 1.x's results either: it stays what it became when
  2.0 heard of it (a purchase is in stock). `noteThen` marks it `Then.NOT_YET`, and its id stays in account.json (`migration.cameLater`), as
  a rebuild can give it its own time in the journal. A file the account took over that has it too keeps the result it had with it
  (`aLatePurchaseLeaves1xResultsAlone`).
- A recipe flip made in 1.x after the upgrade is one here in every mode (`V2Runtime.recipesOf1x`, after each import that brings a newer one,
  and after a rebuild). It becomes the decision a recalculation makes of it. Its id is made from what it is (`MigrationBuild.nameOf`), not
  from its place in the file, so another PC or a rebuild makes the same one, and one the player undid stays undone. In "As 1.x showed it" and
  "Start at zero" the units an order had at the upgrade are closed: the recipe is about the others, with their share of the ingredients
  (`aRecipeMadeIn1xIsOneHere`). A recipe flip removed in 1.x later stays here. One whose ingredients aren't in stock (the upgrade closed them,
  or their purchase was deleted) has no effect: its trades count as without it, until the ingredients are there
  (`aRecipeOf1xWithoutItsItems`).
- "The 2.0 way" reads all of the file's recipes, whenever they were made. One can use more units of an order than that had at the
  upgrade: then all parts of the order are converted, each a fill as osrs.cloud has it, and the recipe names the units in each
  (`MigrationBuild.since`, `pieces`). A sale in two parts has a decision for each, with its share of the ingredients
  (`aRecipeOfAnOrderThatWasRunning`).

**Offers without an id** (files from before 1.x had them) get one made from what they hold, for the trade (`V1Mapping.tradeId`) and for
1.x's results of it (`V1Sync.nameTheNameless`, in `V1Baseline.load`). They got a random one at every load before, and so did their
results: each rebuild, and each PC that upgraded the file, added them to the site once more. A 1.x client does the same and saves it.
When 2.0 reads such a file again it knows the offers by what they hold (`V1Mapping.madeId`) and remembers 1.x's ids as `aliases`.

A client that stops during that first pull does it at the next start: `reconciled` is false from the moment the site's account record
is here. It was absent before, which reads as "from before there was a reconcile", so nothing was compared and this PC's upgrade went up.

**Old orders under two ids** (`OldOrders`). 1.x has given its orders ids since January 2022. Older ones got a random one at a later start,
another on every PC that had a copy of the file, so a second PC sent them all once more. Before anything of an account goes up, this
PC's orders of before March 2022 that the site doesn't have are compared with the site's that this PC doesn't have. (An
id in the file doesn't say if the order always had it. From March 2022 on all of them did, and two orders with ids of their own are two
orders.)

- The same order: item, side, slot, time to the millisecond, units and gp. A slot holds one order at a time, so equal ones are one order
  that a file has twice. As many of them as both sides have are the same, and what one side has more goes up: an upload that stopped
  halfway has one of two. (An id 2.0 made from the content stands for every copy.) Anything else, and every later order, keeps its id.
- An order that goes up as another account's of this computer (`SharedTrades`) is compared too, but this account doesn't wait because of
  it. An account that is off, or whose file another account took over, isn't compared: nothing of it goes up.
- This PC takes the site's ids. It keeps them in `order-ids.json.gz` (`V1Sync.takenIds`) and makes the account again from the 1.x file
  once (`V2Runtime.renameOrders`, a rebuild in the mode it has). The player's choices about those orders go along, and offers made
  meanwhile wait and are recorded after it, as in any rebuild. A client that dies meanwhile finds the old folder at the next start and
  does it again. After three failures the orders keep their ids.
- 1.x can have removed one of these orders from the file since the upgrade. A rebuild is refused then otherwise, as it would lose the order;
  here it comes from the journal, as the upgrade read it. The question about it stays (`V1Sync.PENDING_DELETIONS`), and so does the
  answer, both under the new id.
- An account switched off here isn't compared, also when that happened only now because its file is a copy: it is once it is on again.
- An order can have come to the site, or to this PC, later than that: 1.x's file got it after the upgrade, or an old file was taken over.
  When one side has old orders that the other doesn't, all months are read, not only those up to March 2022 (`OLD_LATE`).
- An order can go back to an id it had: the site lost the account, and another PC with the same file sent it anew. The last id counts
  (`OldOrders.take`). A restored backup can bring the earlier id back, and then this PC takes the site's once more, after every restore.
  Without one, an order takes the same id three times at most until the client is restarted.
- The key of a question names the orders it is about, so it changes too: what the player dismissed isn't asked again.
- Two PCs at once: the answer to the account record says if somebody wrote since the last pull (`sentBehind`). That can be about another
  account of the user, so this PC pulls first. It waits with its old orders only when that brought lines of this account, and only until
  a round brings no more of them, 30 s after the other's last old order at least (`stillSending`, `STILL_SENDING_MS`). It asks the site
  every 30 s meanwhile (`waitsForOthers`), so that is about a minute after that order. What the other plays meanwhile doesn't make it
  longer: only old orders do, and those end. What this PC sent
  itself comes back after a rebuild, a claim or a restore: nobody is waited for then. The account record alone starts the wait as well, if
  this PC didn't know the account was there: another PC can have registered it this moment. (With the same file on both, the record is the
  same, so it isn't new to this PC.) When no orders follow, that wait ends after two rounds. A PC that went away halfway through its first upload
  compares again before it sends the rest (`OLD_UNSENT`, `behind`).

A choice in another account's journal about units of such an order doesn't go along.

**What 2.0 calculated** has an id of its own on every PC and after every rebuild, so the site and this PC have the same flips under
other ids. This PC keeps the site's and drops its own where they say the same (`result`: units, money and rule, without id, account
and time of creation), so a rebuild that changes nothing sends no results. Where they differ this PC, once it holds the lease, voids
the site's and sends its own: a rebuild is how a wrong result is put right. Before, all of them were voided and sent again. A recipe
that gives an item still is, because the item it made has another id each time.

So nothing is lost and nothing counts twice. The cost is that a moved result's cost basis is 1.x's FIFO guess, as for
any 1.x result.

**A second PC that upgraded "The 2.0 way" has no 1.x results.** When the site keeps 1.x's figures, a sale from before its cutover that only
this PC's file has would count nowhere: it is frozen, and nobody made a result of it. So when the reconcile finds a sale of its own that the
site doesn't have (one it has without a result is a sale 1.x had no purchase for), it marks the account
(`migration.siteWay`), and `V2Runtime.countTheSitesWay` calculates it once more, now as the site does (`aSecondPcBringsItsOwnSales`). That is a rebuild like any other: what 2.0 recorded and what the player chose is carried over. The mark
goes with the old folder, and the new one is reconciled like any second PC that kept 1.x's figures. A rebuild that fails is tried again at
the next start.

**The other way round, the site has no figures of 1.x**, because the first PC's 1.x file was small or empty, or it had none, and this one
kept 1.x's (or started at zero). The site's way wins here too, also when nearly all of the history is on this PC: what the first PC recorded
with 2.0 is on the site with its results, and this PC's cutover would freeze those sales, also for every other PC. So this PC's 1.x results
are dropped, and when the site lacks one of those sales, or the recipe flip of one, the account is calculated once more in the same way
(`migration.siteWay`), as an upgrade "The 2.0 way" would have: the sales are matched by 2.0, 1.x's recipe flips become choices, and what the
player chose or 2.0 recorded here is carried over. Without that, the recipe flips were gone: their products counted as sold without a
purchase (`theLargeHistoryComesToARecalculatedSite`). The profit from before the upgrade is 2.0's then, not what 1.x showed; "Compare with
1.x" has both. Old stock that the upgrade had closed is in stock again, all of it: an answer about how much is left isn't kept, as 2.0 can
have sold other units of it than 1.x, and nothing asks for it again. The player takes out what is gone with "Gone…" under Holdings; the
setup window says so where it says how the past counts (`MigrationWizard.GONE`). A player who only chooses another way for an account whose
sales are on the site gets the site's results back, without another calculation (`anotherWayWhileSyncWasOff`). Not found: this PC started at
zero, both 1.x files have the same sales, and only this one's has a recipe flip. An upgrade that starts at zero doesn't write down 1.x's
recipe flips, so nothing here says that one is missing. The player can say it with "Made from parts…" on the sale.

The reconcile only knows what the site has at that pull. When the other PC's first upload was cut short (RuneLite
closed, offline) and resumes after this one reconciled, its pushes are answered by the refusal rules above: a 1.x result
the site has from this PC is `IMMUTABLE` (the site's copy stands), one on units this PC's results took is
`OVER_ALLOCATED` (kept for its numbers). Every PC and the site end with the same profit (`MultiPcSyncTest`
`reconcileAgainstAPartialFirstUpload`).

Until it is reconciled, the account has no writer role on this PC (N2): its derived lines don't go up, it isn't made the
writer, and its unpushed lines aren't dropped (`SyncLedger.unreconciled`, status `MERGING`).

A replay applies the account records first (`LedgerEngine.replay`): a hybrid upgrade journals its own at the start of the
history, but a PC that pulled the account has only the site's latest copy, which arrived at the cutover. Without that,
the follower's replay matched the 1.x sales before the cutover against carried-in units, and showed other numbers than
the writer.

**A rebuild keeps when 2.0 heard of an order.** 1.x can save a purchase days after the upgrade (an old client still ran). It then arrives
late, and funds no sale from before it came (records.md §7, "Late data"). The file has the order's own time, so the rebuilt history matched
it with that sale: all-time profit on this PC wasn't that of the others, and the site had the results of whichever played last. Once the site
has the account, the rebuild gives such an order the arrival it had (`V2Runtime.noteLate`, `V1Source.arrival`). "Late trades:
recalculate?" (Profit, To review) puts it in order, on every PC, also one that is offline then. An account that isn't on the site gets its
late purchases in order by the rebuild itself. "Compare with 1.x" shows the total that Apply gives, and says when late trades wait.
On a PC that never played the account an answer counts on every PC at once like any other choice, but the site's results follow when a PC
that plays the account logs in. An account that takes over an old 1.x file is rebuilt too: its own late purchases
stay late, and what only that file has counts from its own time. Tests: `aLatePurchaseStaysLateAfterARebuild`,
`aLatePurchaseStaysLateInAClaim`, `lateTradesAreRecalculatedOnEveryPc`.

**What the player still has** of the old stock (w3-migration.md) is open on every PC, whoever closed it. "Still there" wins over "closed":
the upgrade closes what nobody was asked about, and a tick is an answer. The last answer per item counts, and a PC that never answered
changes nothing.
- The note travels like any choice. A closing with noted units ends (`LedgerSync.openHeld`, void reason `held`), and one of its other units
  takes its place under the next id (`lc-….1`). The account's writer does that. Another PC asks for the lease as long as there is something
  to open (`heldClosed`, part of `needsWriter`), also when the results are those of an account it shares units with.
- It is looked for when a note was pulled, and after the first comparison (bit `HELD_UNITS` of `look` in account.json), not at every pull.
- **An answer is about the items that were ticked or unticked in the window**, not about the others: the other PC's file can have items this
  one's lacks, or the player answered there while the window was open here. `V2Runtime.rebuild` leaves the notes of every other item alone.
- **A tick taken back closes what it opened**, whichever PC it is said on and whatever that one's 1.x file has. A rebuild only closes what
  its own file has, and a later upgrade's closings don't count. So the closing is made from the note (`StillHeld.closings`, called by
  `openHeld`): the units of notes taken back that no result uses, no closing has, and that weren't opened for another reason. The writer
  makes it, at the site's cutover. Its id is that of the purchase, so two PCs that both make it make the same one. A note that only gets
  shorter leaves notes of their own for the units that are gone (`StillHeld.answered`), or the other PC wouldn't see which those are.
- **Sold here, opened elsewhere.** One PC sells units offline that count as closed, and the player ticks them on the other one. The PC that
  opened them doesn't know the sale, and may not write the account any more when it does. So the PC that made the sale asks for the lease
  when it pulls the note, or nobody would write what the sale made.
- **What was used was there.** One PC, offline, uses some of these units (a sale, a recipe flip, a loss, a move to another account), and the
  player says on the other PC that none are there. When the first one pulls that, it notes the used units again (`StillHeld.usedHere`), so
  the closing yields to them as above, and the rest is closed. Units used after the untick count too.
- The closing of the rest goes up only once the site has the void (`saysTheRest`). Else the site finds its units taken and refuses it.
- A push can be cut between the void and the closing of the rest. The site then has more units open until the next round.
- One order that both PCs recorded: the note goes to the same units of the first record. It wins over a closing there too, and yields to
  the units a recipe flip has (`MovedChoices.lastWord`). When both PCs were asked and the later upgrade closed units the earlier answer
  names, the later answer is about the whole order and the earlier one ends (`heldAsSaidLater`): the same six aren't there twice.
- Tests: `whatOnePcStillHadStaysOpen`, `tickedAfterTheFirstSync`, `aRecipeOf1xAndTheOtherPcsOldStock`, `whatIsStillThereIsAnsweredByItem`,
  `notThereAnyMoreIsSaidOnEitherPc`, `whatWasUsedWhileTheOtherPcClosedIt`, `whatIsThereIsSaidOnBothPcs`.

The other order: an account that came from the site first, then its 1.x file appears on this PC. The upgrade converts
the file in a throwaway folder, appends the lines the journal lacks (by sync identity, derived lines left out) as this
PC's own, links the file as a confirmed upgrade (no dual-write: 2.0 already wrote this account here), and the next
complete pull reconciles them as above (`V2Runtime.mergeInto`). Its account record isn't appended (the site's stands:
this PC's newer cutover would freeze the other PC's 2.0 results), and the engine stops writing the account until the
reconcile is done (N2).

## Trades given back

An account can give back a 1.x file it claimed ([w3-migration.md](w3-migration.md), "Giving a claimed file back"). The site keeps a
trade id under one account, so it has to hear of that before another account can have the trades:

- Each of them goes up once more as a deleted trade with `gb`. The site lets go of it, and takes it from the next account that sends
  it. A deleted trade without `gb` stays under its account for good. A PC that pulls such a line takes the trade out too.
- **Only a site that names `trade-moves` in its hello gets these lines.** An older one would delete the trades for good. Until then the
  account's section keeps `givesBack`, and nothing of the account goes up.
- **Order of upload.** An account here that took over the same file waits until the one that gave it back has sent everything
  (`isGivenBackFirst`). Not while that one is removed or deleted on the site, another user's, or switched off here: this one syncs then,
  and the file's trades follow once the site has let go of them (`theWrongAccountIsRemovedOnTheSite`).
- **An account here that has the same trades in a 1.x file of its own** (a copy, "Every account of this computer") was held back for the one
  that gave them back, or was switched off for it (`othersToo`). Neither outlasts that: once the `gb` lines are in the journal, by an undo here or
  from another PC, its lines go from the start again, and it is switched on (`SharedTrades.freedBy`, `V2Runtime.namesCountAgain`;
  `whatIsLeftOfTheWrongOneHoldsNothingBack`, `theSitesWordForTheWrongOneEndsWithTheUndo`). A file that waited as unknown because the other
  one had it can be the one's again that RuneLite's list names, but not the one's that gave it back.
- **Trades the site has under another account** (`isElsewhere`: the other PC hasn't sent its lines yet): they are tried again, up to
  once a day, never given up, and don't count as repairs.
- **A PC that was away** pulls the trades under their new account and never sees the `gb` line, since the site sends each trade's last
  version only. The account that had them on the site gives them back here too (`leaveMoved`). So it does when the new account gave them
  back as well by then. A PC on which the new account is switched off hears of neither, and shows them until it is switched on.
- **The site's older lines of them** can still come with the pull after that, as long as the site hasn't heard of it. They aren't journaled
  (`LatestEdits.gaveBack`), like 1.x's results on those trades. Everything that takes a trade's last line would have it back otherwise: an
  offer that was open in the file came to life in the wrong account's slot, ended there with its next login, and that end was refused for good
  (`openOffersOfAFileThatIsGivenBack`). Those that came before the undo stay in the journal, and a rebuild carries them over as the site's:
  as this account's own they went up once more, and were refused once another account had the trades.
- **Once the site knows that they were given back**, a line that has them as the account's own again is newer, whatever its mark says. The
  site keeps one line a trade: after another account had the file and gave it back too, nothing on the site says that the first one ever
  gave it back, and a PC on which it takes the file again can't know. The PCs that do know mark the line as taken since
  (`LedgerSync.takenSince`; `theFirstOneTakesTheFileAgainAfterAnother`).
- **Claimed again by the account that gave it back.** The upgrade reads the file's trades as they were before. The journal has them as given
  back, without units for an upgrade: their results had numbers only, and what the player ticked as still there was closed again
  (`V2Runtime.noteThen`, `noteExact`; `whatIsStillThereWhenAFileIsGivenBack`).
- **Given back on one PC, claimed later for the same account on another.** The last word counts. A trade that was given back once is the
  file's on every PC (`TradeRecord.wasGivenBack`), not one the account had before, so the new claim can be undone as well
  (`aFileIsGivenBackHereAndClaimedThere`). A PC that knows of the undo writes later than that whatever its clock says; one that doesn't,
  and whose clock is behind, can have claimed "before" it: then the undo counts, on every PC (`theOtherPcTakesTheFileAgain`).
- **Orders that took the site's ids** ("Old orders under two ids") are the file's under both. The undo compares the file's ids and those
  its orders have here (`GivenBack`), an account of this PC with a copy is let go under both (`SharedTrades`), and an order that was given
  back is nobody's to compare with: claimed again, a file's orders keep the ids it has (`OldOrders`;
  `aFileWhoseOldOrdersTookTheSitesIdsIsGivenBack`).
- **How the past counts.** A claim can have changed that on the site (`fz`), so the account's own record says it again after the undo
  (`ownPast`, next to `givesBack`). Only when the site had the account by then: a PC that claimed and gave back before its first sync
  takes the site's way, as at any first sync (`calculatedOnceMoreWithoutTheFileGivenBack`).

Known limits: while two accounts of a PC have the same trades, only one of them shows the units that aren't sold yet; after an undo without
sync, the other one shows them from the next start on. When two PCs both sent the file's trades for the same account, giving it back on
one takes them out on both, unless the trades on the site came from the other one's claim: then that one has to give them back. A trade
the player deleted on the site before can't move to another account.

## Stop

`SyncV2Wiring.close()` runs on the stop thread before the runtime closes. It detaches from the `OsrsCloudSession`,
cancels the tick, then calls
`SyncV2Engine.logout()`: a last push of both phases (at most 4 pages each, of the size the last hello gave), then every
lease released, so another PC writes at once. It runs after a failed round too (m1), unless the site was unreachable in
the last minute or the last round found it incompatible. The releases share one 5 s budget and stop at the first one
the network refuses (or when the push before them was): offline, each would wait for its own connect timeout. An
unreleased lease expires on its own (3 to 5 minutes).

## Site rules the client relies on

Transactions and fills are create-only, voids are sticky, and unknown keys are stored and returned. An account record
is last-writer-wins on `mt`, but its freeze cutover `fz` is sticky: another PC's upgrade of an empty 1.x file writes an
account record without one. The plugin keeps it the same way (`Ledger.withFreeze`). The `fz` is what replaced sync v1's
`hybridCutoverAt` preference: a hybrid upgrade journals it in the account's record, which goes up first, and a PC that
only pulls the account replays its 1.x results before it (`MultiPcSyncTest.firstUploadFromA1xUserWithFrozenResults`).

Checked against prices.osrs.cloud `origin/main` (2026-12-22): v2-only clients need no site change. The v2 handler,
`hello.minClient`, the lease and the pull are independent of v1; the v1 endpoints stay for the site's own UI.

## Tests

- `SyncV2EngineTest`: the loop over a stub ledger (resync, protocol, backoff then local mode, signed-out local mode,
  writer only once pulled to the takeover, held records pulled again, wire metadata, gzip; signed out from the start
  then a sign-in, the first sync's spread and Sync now, signing out with a last push and the releases).
- `OsrsCloudSessionTest`: device login and the saved session, a sign-out that lets sync push first, the attached sync's
  status and Sync now, the slot push only when signed in.
- `MultiPcSyncTest`: several PCs, each the real runtime in its own profile folder, simulated GE offers, against the
  site. Scenarios: two PCs on different accounts at once; two PCs on the same account (lease contention); switching
  back and forth; a crash of the lease holder and a takeover; a PC offline for long, then back (while the other writes,
  then alone); a brand-new PC pulling a large history (time, requests, heap peak printed); a first upload from 1.x
  with frozen v1 results (hybrid), then a PC with an empty 1.x file and a new PC; choices made on either PC (deletes,
  undo, an answer, then the lease moving); a lost push answer and a crash, and stops whose last push or release fail.
  Review fixes: a lost derived answer, then the lease moving (B1); a resync while another PC writes (B1); a plugin
  folder copied to another PC (B2); an account of another site user (M1); two 1.x histories of one account, fuzzed and
  with frozen results (M2); a 1.x file after the account came from the site (M2). Second review: a moved 1.x result
  meeting a 2.0 sale (`movedLegacyResultMeetsA2xSale`) and a reconcile against a cut-short first upload
  (`reconcileAgainstAPartialFirstUpload`), both ending with the same profit on every PC and the site (N1).
  `aPcNeverLeasesAnAccountItNeverPlayed`: a fresh PC offline for long, then pulling a history left without its results,
  local mode again, a reconnect and a restart, never leases nor pushes for that account, while the account it played
  offline uploads (`SyncV2EngineTest.neverLeasesAnAccountThisPcNeverPlayed` covers the guard over the stub).
  `SyncV2EngineTest` covers M1 and M3 over the stub, and no writer before a merge is reconciled (N2), no hourly flip of
  a foreign account, a stop after an incompatible round, and an offline stop's single release.
  Accounts linked by a transfer: `eachPcPlaysOneOfTwoLinkedAccounts`, `theOtherAccountsPcIsOff`,
  `aMoveTakenBackByThePcThatNeverPlayedMain`, `bothPcsUseTheSameUnits`, `aRecipeChangesAfterItsPieceWasMoved`, `linkedWithSyncOffThenOn`, `madeOfflineForAnAccountWrittenElsewhere`, and
  `randomPlayOfLinkedAccounts` (`-Dv2.linked.runs`, `-Dv2.linked.seed`).
  An account with a new folder: `restored*`, `deleted*`, `rebuiltWithSyncOn`, `choicesStayAfterARebuild`, `anOrderInPartsStaysAfterARebuild`,
  `anOrder1xFilledFurtherCountsOnce`, `onlyOnePcMakesTheHistoryAgain`,
  `aRecipeOf1xTakenApartStaysApart`, `deletedOnTwoPcsAndRebuilt`, `crashBetweenTheRestoreAndThePull`,
  `keptResultsStayAfterARebuild`, `twoPcsCountOnePastInTwoWays`, `oneXGaveTheOffersIdsAfterTheUpgrade`, `theSameResultsArentSentAgain`,
  `aRebuildCorrectsAWrongResultOnTheSite`, `closedDuringASecondPcsFirstPull`, `ordersFromBefore1xGaveThemIdsAreTheSameOnTwoPcs`,
  `twoPcsSendOldOrdersForTheFirstTimeAtOnce`, `aCrashWhileOldOrdersGetTheSitesIds`, `onlyCertainOrdersGetTheSitesIds`, `aSwapTriedAgainOrUndoneIsPulledAgain`,
  `aFileIsGivenBack`, `aFileIsGivenBackAndTakenOnAnotherPc`, `theSiteCannotMoveTradesYet`, `theOwnFileCountsAsBeforeOnceTheOtherIsGivenBack`,
  `whateverFailsWhenAFileIsGivenBack`, `aMoveOfUnitsOfAFileThatIsGivenBack`,
  `aDeletedAccountStaysDeleted`, `aDeletedAccountFrom1xStaysDeleted`, `deletedWhileItsLinesArrive`,
  `aBackupFromBeforeItsLinesWentUp`, `aLargeHistoryIsPulledAgain` (prints time, requests, memory), and in `SyncV2EngineTest` the
  failing, capped and lost pulls.
  An account the site knows from 1.x: `firstSignInOfAnAccountTheSiteKnowsFrom1x`, `anAccountDamagedByAnOlderPluginHeals`,
  `recipesWithSeveralProductsWaitForTheSite`, `aVoidOfTheSiteHoldsInARecalculation`, `anOfferIsRecordedWhileItSyncs`, and
  `aSiteThatWantsANewerPlugin` (426). Recipes: `aSetBoughtEarlierTurnsUpAfterAPieceWasSold`,
  `theLastVersionOfALotStandsAfterALostAnswer`, `aRecipeWithALeftoverChosenOnTheOtherPc`, and `randomRecipesOnTwoPcs`: random play on
  two PCs with lost answers, restarts and a lease that moves while a PC is away, then each PC calculates everything again in turn
  (`-Dv2.recipes.runs=`, `-Dv2.recipes.seeds=`).
  Every account: `storedAccountsAreSyncedWithoutALogin`, `onlyOnePcKnowsWhoseAFileIs`, `anAccountThatStaysOnThisComputer`,
  `switchedOffAndOnWhileItIsPlayed`, `aSaleOfAnItemBoughtOnAnAccountThatStaysHere`, `largeStoredHistoriesDontHoldUpAPlayedOne`,
  `aLoginShowsThatRuneLitesListWasOld`, `foldersOfAccountsRemovedFromTheSiteStayHere`, and `realFilesOfEveryAccount` (copies of
  real files, a crash in the middle of the upload).
  WP4: `signedOutAtStartThenSignsIn` (no follow mode until a sign-in, then the lease holder's results stand) and
  `aTradePushedBy1xReachesA2xPcThroughTheV2Pull` (fake site only).
  `SYNC_V2_PULL_CORPUS=<name>` picks the large pull's corpus; `-PtestHeap=10g` raises the test heap for Novitas.
  Every check: the same live transactions, voids and fills on every PC as on the site, the same positions and totals
  everywhere, the site summary's profit equal to the PCs', no duplicate fill, no rejection other than a lease one, and
  nothing waiting for a retry.
  - Default: `FakeSyncServer`, an in-process model of the site's rules (CI). It uses TakinaInoue for the large pull. It follows
    `prices.osrs.cloud` `src/server/ledger/push.ts` and `merge.ts` for trades, fills, choices, movements, voids and leases; it
    checks only flips among the transactions (and the lots recipes make), and has no rate limit nor request deadline. An account 1.x
    synced: `v1Account` (made-up fills, results of the site). `schema` 1 or 2.
  - Real site: start prices.osrs.cloud `scripts/sync-v2-test-server.ts` (the real handler on a disposable Postgres,
    test auth `user:<id>`, test clock), then
    `SYNC_V2_TEST_URL=http://127.0.0.1:4310 ./gradlew test --tests '*MultiPcSyncTest'`. The large pull is Novitas.
  - The 1.x-file scenarios need the corpus (scratch/v2-poc/data) and are skipped without it.

## Known limits

- Two 1.x histories: a moved 1.x result uses the lowest free units of each buy, not the ones 1.x would have picked
  with both files at once; a numbers-only one touches no lot.
- A character took over a name another one had: 1.x has both histories in one file, and a file without an id goes to the one
  RuneLite knows by that name now.
- Device identity: a cloned VM or disk image with the same host name and user keeps the same device id.
- A site restore (`resync`) doesn't push again lines this PC holds as pulled (`@s`): a result another PC wrote goes up
  again only when that PC writes the account again.
- Profile groups (`GroupRecord`) aren't synced (`GROUPS_READY` is false).
- Signing in as another site user on the same PC: the pull cursor and the pushed offsets aren't per site user. The new
  user's accounts are refused as `ACCOUNT_OWNED_BY_OTHER_USER` until the first user releases them on the site, and lines
  pushed to the first user aren't sent again. The same for `pull`: signing in as someone else between a restore or delete
  and the pull marks the folder as complete, and back under the first user its older history stays missing until the account is
  restored or deleted again. The site's hello doesn't say who is signed in, so the plugin can't tell.
- A trade pushed by a sync v1 build (2.0 betas only) to an account a 2.0 client writes has no fill on the site, so it
  doesn't count in 2.0 (above).
- A follower's derived numbers come from its own replay of the same journal. They equal the writer's because the
  arrival times are carried (`@a`); a line pulled without one (an older client) is placed at its natural time.
