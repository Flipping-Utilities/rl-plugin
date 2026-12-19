# Several RuneLite clients on one profile

Up to ten RuneLite clients often share one profile: several accounts logged in at once, a restart overlapping the
old process, or one account briefly in two clients during a switch. 2.0 has to keep all of them right:

- every client records its own account's trades durably and at once, with no gap at login, logout, a switch or a
  restart;
- every sidebar is live and correct for every account, the "all accounts" views included;
- a choice (a recipe, a group, an edit, a deletion) works from any client;
- matching across accounts is right across clients: the account that sells claims the profit;
- no spurious held deletions, and the 1.x files stay right for 1.x users and for the dual-write;
- crashes, stale locks and two clients on one account lose nothing;
- the cost stays small: no tenfold disk churn, no CPU-heavy polling, each client within its 30 MB budget.

## The design in one paragraph

One client, the **writer**, holds `accounts/primary.lock` and is the only process that writes journals, derived
state (`lots.json`, `index.json`, `account.json`) and v1 files. Every client records the account logged in there
into that account's **inbox** (`inbox-<n>.jsonl`), under that account's **player lease**. The writer journals every
inbox within half a second, then bumps `accounts/journal.seq`. The other clients are **followers**: their engines are
read-only, and when `journal.seq` moves they read the new journal lines and apply them like a fresh open would. A
choice made in a follower first makes that client the writer: it asks, the writer hands over, and it promotes. So
there is one writer per file, at every moment, across every process.

## Roles and files

```
accounts/
  primary.lock          byte 0: the profile's writer (OS lock: released when the process dies)
  primary-request       "<client id> <time>": a follower asks the writer to let go (valid 15 s, refreshed every 2 s)
  journal.seq           "<client id> <n> <schema>": bumped by the writer after it journals or changes account state
  folder-op             "<hash> <client id> <time>": the writer is about to move that account's folder (valid 60 s)
  .clients/<id>.json    the account logged in at each client (upgrades waiting for a login)
  <hash>/
    account.lock        byte 0: writer lease (only the profile's writer holds it), byte 1: read/append guard,
                        byte 2: player lease (the client where the account is logged in)
    inbox-<n>.jsonl     what the player recorded: one line per batch, {"r":[<journal line>, ...]}, fsync'd
    inbox.ack           how far the writer journaled: {"seg":n,"off":bytes}
    pending-<id>.json   snapshots a client saw while it waited for the player lease
    slots.json, session.json   the player's fill buffer and session (player lease)
```

- **Writer.** It holds `primary.lock` and every account's writer lease. Every 500 ms it journals the inboxes (one stat
  per account when nothing moved), then bumps `journal.seq`. It also runs the upgrades, the setup window, the v1
  dual-write and re-import, sealing, backups, Redo setup and Restore.
- **Player.** The client where an account is logged in takes that account's player lease and records GE offers into
  the inbox: the same `FillCoalescer`, writing through a `FactLog` (the store when this client is also the writer,
  the inbox otherwise). A batch is one `write()` and one fsync, so it is in or out as a whole. The arrival time
  recorded is the player's, and the writer journals with that time (`LedgerEngine.appendAt`).
- **Follower.** Every client that isn't the writer. Its engine is read-only: `journal()` throws, derived state isn't
  saved, repairs are skipped. Each tick reads `journal.seq` (one open). When it moved, the follower reads the profile
  journal (groups) first, then every account's new lines, and hands them to the engine in one call
  (`LedgerEngine.followAll`). A void and its transaction can sit in two accounts' journals, and a group change must
  be applied before the lines that depend on it.

Why one writer for the whole profile, not one per account? The engine matches across accounts: a group, a flip
bought on one account and sold on another, recipe choices that span accounts. Its derived state and its voids span
several journals. Two engines each writing "their" accounts would each derive transactions from facts the other one
journals, and both would write them. The per-account lease of the earlier design (review B1) also made choices fail
in a follower, and left a follower's sidebar stale. With one writer, every derived record has exactly one author.
Every follower's engine stays a pure function of the journals, the same as a fresh open, and that is what the tests
check.

Why inboxes rather than appending straight to the journals? A journal line is the input to derivation: its position
orders it, the writer's engine has to see it before deriving anything after it, and the writer is the one that seals
and indexes the month. If players appended to journals directly, every append would race a seal and the writer's
in-memory state. The inbox is a plain, append-only file with one writer (the player) and one reader (the writer). It
needs no index, no seal and no engine. It is fsync'd before the GE event is considered recorded. A crash at any step
replays at worst one batch, and journaling facts is idempotent (records.md §2).

## Flows

**Recording a trade in a follower.** The player's coalescer appends the batch to the inbox and fsyncs it. The writer
journals it within 0.5 s and bumps `journal.seq`. Every follower, the recording client included, shows it at its next
tick. A trade made in a follower therefore shows in its own sidebar about 0.5 to 1 s later. It is durable as soon as
the inbox write returns.

**A choice in a follower.** The engine's write gate (`V2Runtime.acquirePrimary`) writes `primary-request` and waits
up to 10 s. At its next tick the writer journals its inboxes, saves derived state, moves its follow positions to the
journals' end, releases every lease and goes read-only. The requester promotes: it takes the leases, imports v1
files 1.x changed meanwhile, reopens the engine from the journals, journals the inboxes, and only then applies the
choice. While a request from another client is fresh, no other follower promotes, so the hand-off goes to the
requester only (review N4). A writer busy with an upgrade refuses to let go, and the choice fails after 10 s with
"Another RuneLite client is busy saving; try again in a moment".

**The writer closes or crashes.** Its OS locks go with the process. Each follower tries `primary.lock` every tick,
and the first to get it promotes as above. The new writer journals what the crashed one left in the inboxes (the ack
is at most one batch behind) and recovers buffered fills as on any start.

**Login, logout and switches.** At login the client takes the account's player lease. Another client may still hold
it for a moment: it is closing, or it logged out and is still saving. Meanwhile snapshots wait in memory and in
`pending-<client>.json`, the sidebar says "Waiting for another client" after 10 s, and the snapshots are recorded as
soon as the lease is free. The player also waits until the writer imported the v1 file (`v1Settled`): an account
upgraded while this client's 1.x still held unsaved offers must not reach the journal twice. At logout the player
flushes its coalescer into the inbox and releases the lease.

**Two clients on one account.** The second one waits for the player lease as above. Once the first lets go, the
second records, its pending snapshots included. The fill coalescer's identity rules (trade id, slot, seq) make the
two views of one GE slot a single trade.

**A restart overlapping the old process.** The new process is a follower until the old one exits, then promotes.
Offers it sees meanwhile go to its inbox if it holds the player lease, or wait in `pending-<client>.json` until it
does.

**v1 files.** Only the writer writes them (dual-write until "Looks right"), and every client's 1.x hands an upgraded
account's file over, so 1.x never saves a copy that lacks what another client recorded. That is where spurious held
deletions came from before. A file 1.x changes anyway (Classic mode, the Plugin Hub release, an older 2.0 build) is
imported by the writer within 2 s, confirmed accounts included. What a re-import does with trades missing from the
file is in [Other plugin versions](#other-plugin-versions-on-the-profile): written back when the copy that saved the
file never had them, held when 1.x removed them. Held trades are never deleted: "Keep them" writes them back, and
"Review..." lists them with the transactions they count in, to delete trade by trade (review m3).

**Redo setup and Restore (folder operations, reviews N1 and N2).** The writer writes `folder-op` and bumps the seq.
Every other client closes that account at its next tick: the player flushes into the inbox, and new GE offers are
paused in the plugin (`Host.pauseOffers`). After 1.5 s the writer journals the inbox once more, writes the v1 file
(Redo then checks that the file holds every trade), and moves the folder (`Dirs.move` retries for
2 s, because Windows refuses to rename a folder with an open file). The account is dropped only after the move
succeeded. If the move fails, the writer reopens the account as it was. If even that fails, the v1 file goes back to
1.x, which reloads it. No account is ever left recorded by neither. When the marker goes, the other clients reopen
the account and let the paused offers through (Restore). If the folder is gone (Redo), each client's 1.x reloads the
file and records the account until it is set up again.

**osrs.cloud sync (review m4).** A pull holds back only the trades of accounts 2.0 writes, and remembers where to
pull them again from (`SyncCursor.heldFrom`). Other accounts' trades keep flowing.

## Other plugin versions on the profile

Beta testers sideload a 2.0 jar next to RuneLite clients that run something else on the same `.runelite`: the Plugin
Hub release (1.4.x), a 2.0 build in Classic mode, or an older 2.0 build. None of them knows the others are there.

### Who reads and writes what

| | v1 `<rsn>.json` | `accounts/` | `accountwide.json`, RuneLite config |
|---|---|---|---|
| **2.0 writer** | Reads a file within 2 s of a change (import), at start and when it takes the role. Writes the files of unconfirmed accounts: at the minute tick (every 5 min, or the next minute after a trade finished) while a 2.0 player holds the account, at once after an import that owes write-backs or skipped lines, within 1 s after an account's 2.0 player leaves (logout, switch, close; checked every fast tick, never later), at logout and close (accounts no 1.x client can be playing), before a folder operation | journals, `account.json`, `index.json`, `lots.json`, `inbox.ack`, `journal.seq`, backups | its 1.x layer, as below |
| **2.0 follower** | Never an upgraded account's file (handed over); its 1.x saves only accounts that aren't upgraded | Reads journals and `journal.seq` (each tick), states (10 s). Writes its inbox under the player lease, `pending-<id>.json`, `slots.json`, `session.json`, `.clients/<id>.json`, `primary-request` | its 1.x layer, as below |
| **2.0 build, Classic mode** | Loads every file at start, reloads one another client wrote (directory watcher), saves the accounts it marked changed (login, offers, the sidebar showing them) from its loaded copy, whole: at logout, at its periodic save and at exit. Keeps trade ids across snapshots, and the 2.0 fields (`accountId`, `sync`, notes...) | nothing | loads both at start, saves `accountwide.json` whole when it changed |
| **Plugin Hub release (1.4.x)** | As Classic mode, but every snapshot of an order gets a fresh uuid (the earlier one is dropped from the file), the fields it doesn't know are dropped on save, and Auto-Save is off by default | nothing | as Classic mode |
| **Older 2.0 build** | As a 2.0 client for accounts of its own schema. Accounts a newer schema wrote are read-only there and never handed over, so its 1.x keeps saving their files like Classic mode | Reads everything. Never appends to a read-only account (no journal line, no inbox line, no pending file). As the writer it leaves their inboxes alone and lets a newer client take the role | as above |

`accountwide.json` (1.x options and custom recipes) belongs to the 1.x layer in every version: loaded at start, saved
whole when it changed. When two clients edit options at once, the last save wins, as in 1.x. 2.0 doesn't write it.
The settings migration (`ConfigMigration`) leaves in place the keys the release still reads (`marginCheckLoss` and the
three Auto-Save keys). Unsetting them on a shared profile would reset a Hub user's Auto-Save.

### Support matrix

| Next to 2.0 clients | Supported | What the user sees |
|---|---|---|
| Plugin Hub release (1.4.x) | yes, tested (`MixedClientsTest`, `OtherVersionsTest`) | Its trades show in 2.0 within 2 s of a save, once each. 2.0's trades show in the release after the writer's next write |
| 2.0 build in Classic mode | yes, tested (same tests) | as the release |
| Older 2.0 build (lower schema), on accounts a newer build wrote | read-only, tested (`OlderBuildTest`) | The older client shows the account (followed live) with "Written by a newer version". Its 1.x records the account and the newer build imports that |
| Older 2.0 build, on accounts of its own schema | yes, as two 2.0 clients | as two 2.0 clients, until a newer client writes the account; then as above |
| One account played in two clients at once | not possible in game (a login ends the other session) | - |

### What a re-import decides

1.x saves the copy it loaded, whole, so a file can be older than what 2.0 wrote, and the release gives an order a new
id at every snapshot. Each 2.0 write stamps the file (`lastModifiedAt`, unique per write) and records the mirror
cursor at that stamp (`bases`; the converter records the upgraded file's own stamp). 1.x never changes the stamp, so a
saved file says which 2.0 write its copy was loaded from.

- **A trade 2.0 wrote after the copy's base** is only missing from an older copy. It is written back at once, not
  held.
- **A trade the base held** that the file lacks was removed in 1.x, and it is held, as before. Without a known base (a
  file of unknown origin), anything 2.0 had mirrored is held.
- **An open order whose GE slot holds a newer snapshot in the file** ended there: the release drops an item's earlier
  open snapshot when the next order of that item takes the slot. It is closed as cancelled with its fills (`v1stuck`)
  and written back, never held.
- **A snapshot with an unknown id** may continue an order 2.0 has open. It does when the file no longer holds that
  order and the snapshot matches it: same slot, item, side and size, never less filled, and the same trade start when
  the snapshot has one. Its fills go to that trade, and the id is remembered (`aliases`, forgotten 30 days after the
  file last held it). A like order with another trade start is another trade.
- **A note or exclusion** from the file wins only when it is newer: by edit time when both sides have one, otherwise
  unless the copy is older than what 2.0 last wrote of the trade.
- **What an import appends** moves the mirror cursor past it, so a writer that takes over doesn't write the file back
  for nothing (every 1.x client would reload it).

### Older 2.0 builds

An account's files carry the schema of the newest build that wrote it (`account.json` `v`, journal headers,
`index.json`). A build of a lower schema opens it read-only (`AccountStore.markNewer`), because it would drop keys it
doesn't know. In that build:

- the account isn't handed over, so its 1.x keeps saving the file, and 2.0 doesn't record it (no player, no inbox
  line). The sidebar says "Written by a newer version" and why;
- as the writer, it journals only writable accounts and leaves read-only accounts' inboxes for a newer writer;
- the writer writes its schema in `journal.seq`. A follower of a newer schema asks for the writer role, and so does
  one that finds no schema there (a build from before this change). A newer client always ends up writing;
- when a newer client stamps an account mid-session, the older client stops recording it, gives the file back to its
  1.x (which reloads it) and shows the notice. What it had recorded is in the inbox, and the newer writer journals it.

Edits made in the older build on such an account fail (the store refuses them). They are never written in the old
schema.

### Decisions

- **Write back what an older copy lacks; don't hold it.** Held deletions are for trades a user removed in 1.x. A stale
  copy is the normal case on a shared profile (the release marks every account its sidebar showed as changed, and
  saves it later), so holding would ask the user about trades nobody deleted.
- **A trade removed in 1.x shortly after 2.0 imported it from 1.x comes back** (written back). 1.x can't tell a
  removal from a copy that never had the trade unless 2.0 wrote the file in between. Delete it in 2.0.
- **2.0 writes a file only when, as far as it can tell, the account isn't played in 1.x**: while a 2.0 player holds
  it (minute tick), within `V1_AFTER_PLAYER_MS` (1 s) after its 2.0 player left, and after an import (the client that
  saved reloads anyway). A 1.x client reloads a file another client wrote and drops the offers it hasn't saved (1.x
  behaviour). The game allows one session per account, so the only overlap left is the second after a kick, while the
  new session loads. `MixedClientsTest` asserts that no 1.x offer is dropped by a 2.0 write.
- **A late write after a player left waits.** The writer used to write a file whenever it noticed the account's 2.0
  player had left. When it noticed late (the switching client's ledger thread or its own was busy, or before, its 2 s
  check), a 1.x client could have logged the account in and recorded offers by then, and the write made it drop them.
  `MixedClientsTest` seed 95028 hit this on slow Linux runners: a follower's switch reached its ledger thread after the
  writer's check, so the write landed a step later, after a Classic client had logged in and placed an order. Now the
  writer checks every fast tick and writes only if the player left (`session.json`: last logout or last seen) at most
  1 s ago. Otherwise the lines wait (`AccountRuntime.v1Owed`) for a safe moment: the next import of a 1.x save of that
  file, or a 2.0 session of the account. The minute tick and the writer's shutdown follow the same rule. Cost: after a
  crash or a busy ledger, 1.x sees those 2.0 trades only after its next save (they are in the journal meanwhile).
  `OtherVersionsTest.aLateWriteAfterThePlayerLeftDoesntDropAOneXOffer` holds a follower's ledger thread to replay it.
- **What the last writer owed the file moves with the role.** When a v1 write is due is in-memory state of the writer
  (`v1AfterPlayer`, `v1Owed`). A writer that journaled a player's trade and then let the role go (a choice
  elsewhere) or crashed before that player left took it with it. The new writer, if it had written the account
  before, owed the file nothing as far as it knew: the trade reached the file only when 2.0 journaled another trade
  of the account, so a user going back to 1.x could miss it. `TenClientsTest` seed 95028 hit this about once in 30
  runs under load. Now a writer that takes the role and finds lines the file lacks (the mirror cursor is behind the
  journal) writes them at the moments the previous writer would have: when the player leaves, or at the next safe
  moment. `TwoClientsTest.aTradeTheLastWriterJournaledReachesTheV1FileWhenItsPlayerLeaves` replays it.
- **An older build never appends to a newer account**, even from another client's inbox: the lines wait for a newer
  writer. An older build alone on the profile records those accounts through 1.x, which loses nothing.

## Costs (measured)

`MultiClientCostTest`: ten runtimes in one JVM, six accounts logged in, real 500 ms timers, Windows 11, NTFS.

| | |
|---|---|
| Idle CPU | 0.3% of one core per client (the runtimes' threads; it was 2.4% before follow positions came from the index) |
| Fast tick | follower 0.8 ms (read `journal.seq`, probe `primary.lock`), writer 1.0 ms (one stat per inbox) |
| Idle disk | nothing written |
| Per trade | ~290 B inbox (fsync'd) + ~390 B journal + a 20-byte `inbox.ack` and `journal.seq` rewrite, all unsynced except the inbox |

Inboxes rotate at 256 KiB once fully journaled, and old segments are deleted, so they never grow. A trade costs
about twice the bytes of a single client's journal line, whatever the number of clients: followers write nothing.

Memory: each client is its own JVM with its own engine, as with one client. Inboxes add nothing measurable. Followers
don't keep "own positions" (the writer never follows its own journal), and following starts from the month index
without decoding sealed months. The Novitas HYBRID gate (`IntegratedMemoryTest`, 30 MB) measures 25.7 MB, or 29.7 MB
in some runs, against 27.6 and 31.1 MB on the base branch. The two levels alternate from run to run on the base
branch too, whatever the machine load (see Limits). The probe now reads the smallest of six post-GC samples, so
allocations by the runtime's timers don't count.

Followers re-read the account list and account states every 10 s, and every journal every 60 s, even without a seq
bump. That is the safety net for a lost bump (the write is best effort).

## Tests

- `TenClientsTest`: ten clients, six synthetic accounts, 300 random steps (logins, switches, two clients on one
  account, choices from any client, restarts, crashes). Afterwards every client's view (positions, holdings,
  unresolved, activity, totals per account and for all, hot transactions, answers) equals a fresh single client's.
  Every trade is journaled exactly once and is in its v1 file, and nothing waits as a held deletion. Every build
  runs a fixed list of seeds (one seed's interleavings missed what others caught); `-Dv2.tenClients.seed=` replays
  one, `-Dv2.tenClients.seeds=a,b,c` runs those and `-Dv2.tenClients.steps=` lengthens a run. A mismatch dumps the
  views to `build/ten-clients/<seed>-*.txt`, and the steps go to `<seed>-trace.txt`.
- `MixedClientsTest`: five accounts, eight clients that start as 2.0, Classic mode and Plugin Hub release clients
  (`V1ClientSim`: the release's save, load and watcher rules, and this tree's classic path), 300 random steps
  (orders and snapshots, logins that end the account's other session, logouts, restarts, crashes, Classic mode on and
  off, a 1.x sidebar showing another account, 1.x periodic saves, minute ticks). Afterwards: every 2.0 client equals a
  fresh open; every 2.0 trade is journaled once and in its v1 file; every 1.x order is journaled once with the units
  1.x saved and shows once in the file; no held deletions; every file loads in 1.x; no 1.x offer was dropped by a 2.0
  write. A fixed list of seeds on every build; `-Dv2.mixed.seed=`, `-Dv2.mixed.seeds=a,b,c` and `-Dv2.mixed.steps=`
  as above; the steps go to `build/ten-clients/mixed-<seed>-trace.txt`.
- `OtherVersionsTest`: one order the release saves twice under two ids (imported once), a stale Classic copy (no
  held deletion, written back), an order replaced in its slot (closed, not held), a like order started later (another
  trade), a confirmed account's Classic save (imported within 2 s), the file written when the 2.0 player leaves, a
  late write after it left waiting for the 1.x save (no 1.x offer dropped), and no write-back of an import by a new
  writer.
- `OlderBuildTest`: an older writer lets a newer client write, never journals a newer player's inbox, an older
  follower leaves the account to 1.x, and an account a newer client stamps mid-session goes back to 1.x; the notice in
  each case.
- `TwoClientsTest`: a follower records, a choice from a follower (an idle third client doesn't change role: N4), a
  cross-account flip across clients (the seller claims the profit), two clients on one account, snapshots left
  waiting survive a second login, a snapshot a failed write didn't record is retried, a snapshot added while another
  client records the pending file is kept (the file is claimed by a rename first), a restart overlap, a crashed
  writer, and a trade the last writer journaled reaching the v1 file when its player leaves.
- `ConcurrentFilesTest`: folder listings while other clients rename temporary files in the folder (on Linux a
  listing reads each entry's attributes after listing it, and failed when one vanished), a temporary name per write,
  and the writer's start-up cleanup leaving a player's live temporary file alone.
- `FolderOperationsTest`: Redo and Restore with other clients open (N1, N2), and a Redo whose folder can't move
  (Windows) changes nothing.
- `FollowPropertyTest`: what an engine shows is a function of the journals alone. Random journals (trades in order
  and late, group members joining and leaving) with a follower polling random accounts at random points; the writer,
  the follower and an open from saved state all equal an open with no derived state (200 seeds per build,
  `-Dv2.follow.seeds=` / `-Dv2.follow.seed=`). `FollowDeterminismTest` holds one case per bug it found: a group
  member's sale left the other member's `lots.json` stale; a void carrying a late fact's earlier arrival didn't end its
  transaction in a component; a former group member's journal held voids (and transactions) a rebuild of the group
  no longer read; a transaction read again after a rebuild came back although its void had been read.
- `HeldDeletionsTest` (m3), `SyncEngineTest.pullsHoldBackOnlyTheAccounts2Writes` (m4), `EngineFollowTest` (a
  follower equals a fresh open across group changes and cross-journal voids), `InboxTest`, and
  `ConcurrencyTest.anAppendAfterASealTheAppenderDidntSeeKeepsEveryPosition` (the race behind the flaky
  cross-process test), `MultiClientCostTest`.

In-JVM clients behave like processes: `AccountLock` instances are shared per JVM and owned by object identity, so a
second client in the same JVM is refused a lock exactly like a second process.

## Limits

- Upgrades, the setup window and the recovery of what an interrupted upgrade or folder swap left (`Dirs`,
  `Migrator.unfinished`) run in the writer only. Other clients show a file waiting for its upgrade as 1.x, and skip
  an account folder still being upgraded, until the writer is done; then they follow it. A writer busy upgrading refuses to let go until it's done. Backups,
  Restore, Redo, confirmations and held deletions move the writer role to the client where they're made first.
- A choice in a follower waits for the hand-off (usually 0.5 to 2 s; it fails after 10 s).
- A trade made in a follower shows in its own sidebar after about a second (journaled by the writer, then followed).
- During a Redo or Restore, the other clients pause GE offers in the plugin for a few seconds. If the folder comes
  back (Restore), they go through 2.0. If not (Redo setup), that client's 1.x reloads the file the writer wrote and
  records the account until it is set up again. An offer that reached 2.0 just before the pause waits in memory
  until then; a client closed meanwhile loses it from 2.0 (1.x has it).
- A client whose inbox writes keep failing (a full disk) gives the account back to its own 1.x, which saves its
  loaded copy. The writer imports it, and trades only other clients recorded may then show as held deletions ("Keep
  them" restores them).
- Next to the Plugin Hub release or Classic mode, each 1.x client keeps its own 1.x limits: it reloads a file another
  1.x client saved and drops what it hasn't saved, and the release saves accounts its sidebar only showed. 2.0 imports
  whatever reaches the file, once; a 1.x offer lost by 1.x itself before any save never reaches 2.0.
- A 1.x client that logs in within the second after a 2.0 session of that account ended (a kick) may reload the file
  2.0 writes then, dropping offers it saw in that second; later snapshots of the order bring its fills back.
- An older 2.0 build shows a newer account read-only and records it through 1.x: its 2.0 views (positions, profit)
  of that account include what it recorded only once the newer build imported it and the older one followed that.
- A follower notices an account state change (confirmation, v1 link) within 10 s, and a journal change without a
  seq bump within 60 s.
- Folder operations block the writer's ledger thread for 1.5 s or more.
- Memory: Novitas HYBRID alternates between ~25.7 and ~29.7 MB retained from run to run, on the base branch too
  (27.6 / 31.1 MB). The extra 4 MB is about 5,000 strings of ~560 bytes and 2,500 map entries, already present right
  after login. Not found yet.
- Tested with up to ten clients in one JVM. Across machines, a shared network folder hasn't been tried; OS locks on
  network shares are unreliable.
