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
  resent derived lines aren't taken for unpushed ones if the lease moves before they go up again.
- `registered`, `reconciled`, `merge` (counts of what a reconcile replaced, below).

**A pull acknowledges.** A pulled line equal to one of this PC's own unacknowledged derived lines (same content: the
push went through, its answer was lost) acknowledges it, and that is saved (`acked`). `dropDerived` (lease held by
another device) never drops a line that is acknowledged, kept, in flight, or the site's: only lines the site never
took. B1 was a lost answer, then the lease moving: the PC dropped its own accepted results and recalculated them, and
the site and every PC lost them.

Slices: `pending`, the hash refresh of a pull, `dropDerived` and a reconcile read the journal on the ledger thread in
slices of 40 ms (`SLICE_NS`), resuming where the last one stopped, so a live trade waits at most one slice. Months are
skipped by their gzip block index (`AccountStore.scanMonthFrom`). The first upload of a large history is linear:
Novitas (429k lines) against the real handler on one machine: first upload 246 s → 90 s (182 requests); a fresh PC's
full pull 98 s → 55 s (89 requests) with prices.osrs.cloud PR #64 (the pull query used no index: every page scanned
and sorted all rows past the cursor). What is left of the pull is mostly the one derivation of the whole account at
the end (`settleRemote`), JSON decoding and hashing each pulled line once.

Pulled pages: each line goes to the month of its own arrival time (`LedgerEngine.appendRemote` groups a page by month).
A page went to the month of its first line before, and item reads that start at a month missed the rest.

## Push results

- `ok` / `merged` / `unchanged`: out of the outbox.
- `LEASE_NOT_HELD` / `PULL_REQUIRED`: the writer flag goes off and the lease is checked again.
- `ACCOUNT_OWNED_BY_OTHER_USER`: the account belongs to another site user (below).
- `UNKNOWN_TRANSACTION` on a void, whose transaction never reached the site (dead, refused, or never pushed): settled
  here (M4). Both sides agree it doesn't count.
- `OVER_ALLOCATED` on a derived line, or a derived line refused three times: the line is marked dead and the account
  **repaired**: held from rev 0, pulled again, and its components recalculated before it may write again (M4). A legacy
  result refused `OVER_ALLOCATED` is left out (`merge.legacySkipped`).
- Any other rejection: retried after 30 s, doubling up to an hour, then **refused for good** after 10 tries
  (`refusedForGood` in the status). The lists survive restarts.
- A push that fails (offline, 5xx, lost answer): its lines are pending again at once (`unsent`).

Failures back off 5 s to 5 min with jitter, or `Retry-After`. An unexpected exception in a round backs off too.

## Device identity (B2)

The lease is per device id, and the site treats a request with the lease's device id as the holder. The id was the
random install id saved in the plugin folder, so a copied folder (a backup restored on a second PC, a synced folder)
gave two writers one id: both pushed derived lines as the holder. `DeviceIdentity.of(installId)` is now a name UUID of
the install id **and** a machine fingerprint (host name, Linux machine id, OS, user name and home folder; nothing of it
is stored). A copy on another machine gets another device id; the same folder on the same machine keeps its id across
restarts, so the lease survives a restart. Not hardware ids or MAC addresses: they need native calls or change with
network adapters. Limit: a cloned VM or disk image that keeps the host name and user still collides.

## Accounts of another site user (M1)

A lease or push answered `409 ACCOUNT_OWNED_BY_OTHER_USER` concerns one account: another osrs.cloud user synced it
first. That account is written locally on this PC (as in local mode), its lease is asked again after an hour, and its
lines aren't counted as rejected. Every other account syncs on. An account's first line is its account record, alone,
until the site has it, so a foreign account costs one refused line, not its whole history. The status lists each
account's state (`SyncV2Status.accounts`: `WRITER`, `FOLLOWER`, `OTHER_USER`, `CATCHING_UP`, `REGISTERING`).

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
  2.0 matches those sales from the fills.
- A 1.x result whose id the site has (the same sale, from the shared part of both files) is dropped: the site's counts.
- A 1.x result on units the site's 1.x results already use (both files sold the same stock after they diverged) is
  moved onto units of the same buys that nobody uses, with 1.x's numbers (`<id>.m`, `merge.legacyMoved`). When there
  are none left (the two files together sold more of those buys than they hold), it is kept as a numbers-only result
  on no lot (`merge.legacyNumbersOnly`), as 1.x does with a sale it can't match.

So nothing is lost and nothing counts twice. The cost is that a moved result's cost basis is 1.x's FIFO guess, as for
any 1.x result.

The other order: an account that came from the site first, then its 1.x file appears on this PC. The upgrade converts
the file in a throwaway folder, appends the lines the journal lacks (by sync identity, derived lines left out) as this
PC's own, links the file as a confirmed upgrade (no dual-write: 2.0 already wrote this account here), and the next
complete pull reconciles them as above (`V2Runtime.mergeInto`).

## Stop

`SyncV2Wiring.close()` runs on the stop thread before the runtime closes. It cancels the tick, then calls
`SyncV2Engine.logout()`: a last push of both phases (at most 4 pages each), then every lease released, so another PC
writes at once. It runs after a failed round too (m1), unless the site was unreachable in the last minute. If the
release fails, the lease expires after 120 s.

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
  Review fixes: a lost derived answer, then the lease moving (B1); a resync while another PC writes (B1); a plugin
  folder copied to another PC (B2); an account of another site user (M1); two 1.x histories of one account, fuzzed and
  with frozen results (M2); a 1.x file after the account came from the site (M2). `SyncV2EngineTest` covers M1 and M3
  over the stub.
  Every check: the same live transactions, voids and fills on every PC as on the site, the same positions and totals
  everywhere, the site summary's profit equal to the PCs', no duplicate fill, no rejection other than a lease one, and
  nothing waiting for a retry.
  - Default: `FakeSyncServer`, an in-process model of the site's rules (CI). It uses TakinaInoue for the large pull.
  - Real site: start prices.osrs.cloud `scripts/sync-v2-test-server.ts` (the real handler on a disposable Postgres,
    test auth `user:<id>`, test clock), then
    `SYNC_V2_TEST_URL=http://127.0.0.1:4310 ./gradlew test --tests '*MultiPcSyncTest'`. The large pull is Novitas.
  - The 1.x-file scenarios need the corpus (scratch/v2-poc/data) and are skipped without it.

## Known limits

- Two 1.x histories: a moved 1.x result uses the lowest free units of each buy, not the ones 1.x would have picked
  with both files at once; a numbers-only one touches no lot.
- Device identity: a cloned VM or disk image with the same host name and user keeps the same device id.
- A fresh PC's pull ends with one derivation of each pulled account in a single ledger-thread task (`settleRemote`,
  as at an upgrade): about 16 s for Novitas, while a trade would wait. Every other sync task stays under one slice
  (`MultiPcSyncTest` prints the waits: upload worst 40 ms over 3,379 probes).
- Profile groups (`GroupRecord`) aren't synced (`GROUPS_READY` is false).
- A follower's derived numbers come from its own replay of the same journal. They equal the writer's because the
  arrival times are carried (`@a`); a line pulled without one (an older client) is placed at its natural time.
