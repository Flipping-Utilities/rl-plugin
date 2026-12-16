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
  journal.seq           "<client id> <n>": bumped by the writer after it journals or changes account state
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
deletions came from before. A file 1.x changes anyway (Classic mode, an older plugin) is imported by the writer
within 2 s. Trades missing from it are held, never deleted: "Keep them" writes them back, and "Review..." lists them
with the transactions they count in, to delete trade by trade (review m3).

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
  Every trade is journaled exactly once and is in its v1 file, and nothing waits as a held deletion.
  `-Dv2.tenClients.seed=` and `-Dv2.tenClients.steps=` replay or lengthen a run, and a mismatch dumps both views to
  `build/ten-clients/`.
- `TwoClientsTest`: a follower records, a choice from a follower (an idle third client doesn't change role: N4), a
  cross-account flip across clients (the seller claims the profit), two clients on one account, a restart overlap,
  a crashed writer.
- `FolderOperationsTest`: Redo and Restore with other clients open (N1, N2), and a Redo whose folder can't move
  (Windows) changes nothing.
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
- Classic mode in one client while others run 2.0, and 2.0 alongside an older 2.0 build, are not tested.
- A follower notices an account state change (confirmation, v1 link) within 10 s, and a journal change without a
  seq bump within 60 s.
- Folder operations block the writer's ledger thread for 1.5 s or more.
- Memory: Novitas HYBRID alternates between ~25.7 and ~29.7 MB retained from run to run, on the base branch too
  (27.6 / 31.1 MB). The extra 4 MB is about 5,000 strings of ~560 bytes and 2,500 map entries, already present right
  after login. Not found yet.
- Tested with up to ten clients in one JVM. Across machines, a shared network folder hasn't been tried; OS locks on
  network shares are unreliable.
