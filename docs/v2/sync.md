# v2 sync client (W7)

The plugin's side of sync v2: the local ledger (records.md) and prices.osrs.cloud kept in step, with several PCs on
one site account. The site's side and the wire contract are in prices.osrs.cloud `docs/player-sync.md` ("Sync v2").

It is behind the hidden `syncV2` setting (off by default). `LatentFeatures.SYNC_V2_READY` is true since the six
blockers of review L2/L3/M4 were fixed and `MultiPcSyncTest` passes against the real site handler.

| class | role |
| --- | --- |
| `sync.SyncV2Engine` | The client loop: hello/resync, push in two phases, leases per account, pull, pull-before-match, local mode, backoff. `tick()` on the osrs.cloud sync thread, `requestSync()` on new work, `logout()` at stop. |
| `sync.SyncLedger` | **The seam**: outbox per phase, acks, unsent lines, remote apply (and what was held), writer flags, dropping derived lines, resend all. |
| `runtime.LedgerSync` | `SyncLedger` over the running `V2Runtime`: the journal is the outbox. |
| `controller.SyncV2Wiring` | Ticks the engine, the site JWT as token, cursor file `sync-v2.json` next to the journals, a synchronous last push at stop. |
| `sync.HttpSyncTransport` | `/api/sync/v2` over OkHttp. Each pushed line carries its arrival time `@a` and items `@i` (unknown keys: stored and returned by the site), so another PC replays it exactly where this one did. |

## Who writes an account

Facts (trades, fills) and choices (decisions, policies, user movements, account records) are written by every PC.
Derived lines (v2 transactions, voids, engine movements) are written by one PC per account: the **writer**, the holder
of the account's site lease (`POST lease`, TTL 120 s, renewed every 30 s) once its pull reached the lease's
`acquiredRev` (pull before match). Every other PC is a **follower** of that account.

- The engine (`LedgerEngine.setSyncFollow`) journals only facts and choices for a follower account. It lists only
  transactions it holds, never repairs, and remembers the items it left waiting. When the PC becomes the writer
  (`setSyncWriter`), what waited is settled and repaired at once, and the same round pushes it.
- Remote lines (`appendRemote`) are journaled verbatim, marked `@s` (pulled: never pushed back), at their original
  arrival time. Legacy v1 results are kept (L2). `settleRemote` then recalculates the components they touch. So a
  follower's book equals a clean open of the same journal, and equals the writer's.
- The lease is wanted for accounts played on this PC (`V2Runtime.playedAccounts`), and for accounts that have work
  waiting for a writer. Others are released, and `logout()` releases everything.
- **Local mode**: signed out, sync off, an incompatible site, or offline for longer than `LOCAL_AFTER_MS` (one lease
  TTL): every account is written here, as without sync. When back online, accounts follow until their leases say who
  writes. Derived lines made meanwhile are pushed if this PC gets the lease. If another device holds it, they are marked
  dead (`JournalLedgerStore.markDead`, kept in `account.json`; reads skip them) and their items recalculated:
  the writer's results arrive with the pull.

## One round

1. `hello` once per session. A protocol other than 2 is `INCOMPATIBLE` for an hour (local mode). On `resync` (the site
   has less than this PC saw) the cursor goes back to 0 and every line is queued again (`resendAll`).
2. Push facts and choices. An account's `acct` record goes first until the site accepted it: it registers the account,
   which its other lines and the lease need.
3. Leases: acquire or renew the wanted accounts, release the others.
4. Pull every page. Records of an account this PC can't apply now (another RuneLite client writes the profile, or the
   account is read-only here) are **held**: the cursor moves on, and the account's held-from cursor is saved. They are
   pulled again (`only` = those accounts) once they can be applied, so nothing is skipped for good. An account this PC
   has no history of (played on another PC, or a brand-new install) gets its journal opened here
   (`V2Runtime.openSynced`).
5. `pullDone` settles what was pulled. Accounts whose lease is held and whose cursor reached `acquiredRev` become
   writers.
6. Push the derived lines of writer accounts. Accounts whose lease is held by another device drop the derived lines
   they have not pushed.

Push results:

- `ok` / `merged` / `unchanged`: out of the outbox.
- `LEASE_NOT_HELD` / `PULL_REQUIRED`: the writer flag goes off and the lease is checked again. The lines stay pending
  until the next round pushes them or drops them.
- Any other rejection: kept, retried after 30 s, doubling up to an hour. The list survives restarts (`account.json`
  section `sync`, `retry`); `LedgerSync.rejectedWaiting` counts them.
- A push that fails (offline, 5xx, lost answer): its lines are pending again at once (`unsent`). A lost answer after the
  site applied the push is answered `unchanged` next time.

Failures back off 5 s to 5 min with jitter, or `Retry-After`.

## The outbox

The journal is the outbox. Per account and month, `account.json` section `sync` holds a `pushed` offset. Positions
are per month (`AccountStore.monthEnd`), so a line appended to an older month is never passed over (M4). A scan stops
moving a month's offset at the first line that isn't done (accepted this session, remote, dead, in the retry list, or
not synced). A line is in flight from `pending` until it is acknowledged or `unsent`. Content hashes of each journal
(fills by trade and seq) skip remote copies of lines this PC already holds.

## Stop

`SyncV2Wiring.close()` runs on the stop thread before the runtime closes (blocker 4). It cancels the tick, then calls
`SyncV2Engine.logout()`: a last push of both phases, then every lease released, so another PC writes at once. If the
release fails too (offline), the lease expires after 120 s.

## Site rules the client relies on

Transactions and fills are create-only, voids are sticky, and unknown keys are stored and returned. An account record
is last-writer-wins on `mt`, but its freeze cutover `fz` is sticky: another PC's upgrade of an empty 1.x file writes an
account record without one. The plugin keeps it the same way (`Ledger.withFreeze`).

## Tests

- `SyncV2EngineTest`: the loop over a stub ledger (resync, protocol, backoff then local mode, signed-out local mode,
  writer only once pulled to the takeover, held records pulled again, wire metadata, gzip).
- `MultiPcSyncTest`: several PCs, each the real runtime in its own profile folder, simulated GE offers, against the
  site. Scenarios: two PCs on different accounts at once; two PCs on the same account (lease contention); switching
  back and forth; a crash of the lease holder and a takeover; a PC offline for long, then back (while the other writes,
  then alone); a brand-new PC pulling a large history (time, requests, heap peak printed); a first upload from 1.x
  with frozen v1 results (hybrid), then a PC with an empty 1.x file and a new PC; choices made on either PC (deletes,
  undo, an answer, then the lease moving); a lost push answer and a crash, and stops whose last push or release fail.
  Every check: the same live transactions, voids and fills on every PC as on the site, the same positions and totals
  everywhere, the site summary's profit equal to the PCs', no duplicate fill, no rejection other than a lease one, and
  nothing waiting for a retry.
  - Default: `FakeSyncServer`, an in-process model of the site's rules (CI). It uses TakinaInoue for the large pull.
  - Real site: start prices.osrs.cloud `scripts/sync-v2-test-server.ts` (the real handler on a disposable Postgres,
    test auth `user:<id>`, test clock), then
    `SYNC_V2_TEST_URL=http://127.0.0.1:4310 ./gradlew test --tests '*MultiPcSyncTest'`. The large pull is Novitas.
  - The 1.x-file scenarios need the corpus (scratch/v2-poc/data) and are skipped without it.

## Known limits

- An account whose history came from sync first, then gets a 1.x file on this PC: the 1.x file isn't imported (the
  upgrade refuses, so it can't replace the synced journal).
- Two PCs that both hold 1.x history of the same account: each upgrade uploads its own history. Not merged.
- Profile groups (`GroupRecord`) aren't synced (`GROUPS_READY` is false).
- A follower's derived numbers come from its own replay of the same journal. They equal the writer's because the
  arrival times are carried (`@a`); a line pulled without one (an older client) is placed at its natural time.
