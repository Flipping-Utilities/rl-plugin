# v2 sync client (W7)

The plugin's side of sync v2: it keeps the local ledger (records.md) and prices.osrs.cloud in step, with two PCs on one
account. The site's side and the wire contract are in prices.osrs.cloud `docs/player-sync.md` ("Sync v2"). This page
covers the client and the seam W1/W2 plug into.

Package `com.flippingutilities.v2.sync`:

| class | role |
| --- | --- |
| `SyncLedger` | **The seam.** What sync needs from the ledger (W1 journal + W2 engine): outbox, acks, remote apply, writer flag, drop refused automatic records, resend all. |
| `SyncV2Engine` | The client loop: hello/resync, lease, push, pull, pull-before-match, follower mode, backoff. `tick()` from the sync thread every few seconds, `requestSync()` on new local work or login, `logout()` at logout/shutdown. |
| `SyncV2Host` | Game, logged-in account, device id, enabled flag, cursor persistence. |
| `SyncTransport` / `HttpSyncTransport` | `/api/sync/v2` over OkHttp: gzip push bodies, lossless records via `RecordCodec`, no Gson instance (Plugin Hub packaging). |
| `SyncWire`, `SyncResult`, `SyncException`, `SyncV2Status` | Wire values, per-record results, error answers, status for the UI. |

## One round

1. `hello` once per session. A protocol other than 2 stops sync for an hour (`INCOMPATIBLE`: update the plugin). On
   `resync` (the site has less than this client saw) the cursor goes back to 0 and `SyncLedger.resendAll()` queues
   every local record again.
2. Push the outbox (`SyncLedger.pending`), in chunks. The account's `acct` record goes first: the site needs it before a
   lease can be taken.
3. Lease of the logged-in account (`POST lease`), renewed every `renewMs` (30 s; TTL 120 s). A follower asks every
   round, so a logout on the other PC (which releases) or an expiry hands the lease over at once.
4. Pull until `hasMore` is false; `SyncLedger.applyRemote` adopts what other devices and the site wrote; save the
   cursor.
5. **Pull before match**: once the lease is held and the cursor has reached the lease's `acquiredRev` (what the
   previous holder wrote), `SyncLedger.setWriter(account, true)`; the engine matches what waited, and the round pushes
   it right away.

Push results:

- `ok` / `merged` / `unchanged`: acknowledged, out of the outbox.
- `LEASE_NOT_HELD` / `PULL_REQUIRED` (automatic records only): computed on a stale book. `SyncLedger.dropAutomatic`
  removes them locally without journaling voids, the writer flag goes off and the lease is checked again; the writer's
  results arrive with the pull.
- Any other rejection: acknowledged as rejected (resending would fail again) and logged; it counts in
  `SyncV2Status.rejected`.

Failures (network, 5xx, 429) back off 5 s → 5 min with jitter, or `Retry-After`. Nothing is lost: the outbox is the
journal. Offline past the lease's end (local clock) the writer flag goes off, since another PC may have taken over;
when the network is back the client re-acquires (same epoch if nobody did, and it simply carries on) or follows.

## The seam (for W1/W2)

`SyncLedger` is all sync calls; its class comment is the contract. In short:

- **Writer flag.** The engine writes automatic results (`v2` transactions and their voids) for an account only while
  `setWriter(account, true)` holds. Otherwise it journals facts and the user's own work and does not match.
- **Remote records are adopted.** `applyRemote` journals other devices' facts and choices and runs them through the
  engine (matching only when writer), and takes their transactions and voids as they are. W2's `Ledger.apply` currently
  ignores incoming transactions and voids ("its own output"): the follower path needs an "adopt" entry point that puts
  a remote transaction's legs on the book and honours remote voids, without re-matching.
- **Outbox = journal.** `pending(max)` returns lines not yet acknowledged, oldest first, with the account of their
  journal (the transport fills `ac` where the record has none) and a token; `acknowledged` marks them. W1 can keep one
  "synced up to position" watermark per account plus the set of positions acked out of order. It must survive restarts.
- `dropAutomatic` removes refused automatic lines (they never reached the site): delete the journal lines or mark them
  dead, and release their units on the book.

**Off in 2.0.** `v2.sync.LatentFeatures.SYNC_V2_READY = false` overrides the hidden `syncV2` setting at every entry
point (a profile can hold any value for a hidden key). Before it can be turned on (review L2, L3; the list is in the
constant's javadoc): pull-before-match for live fills, a pull cursor that never passes records it skipped, rejected
pushes not acknowledged, the final push and lease release at stop, `appendRemote` keeping legacy v1 results, and push
and hash cursors that follow arrival order rather than journal position (M4).

Not wired yet: the plugin module (scheduler, `SiteAuth` token source, `SyncV2Host` on the config) lands with W1/W2. Give
`HttpSyncTransport` a `TokenSource` over `SiteAuth.getJwt()` (null when signed out, `invalidateJwt()` after a 401) and
call `tick()` from the existing sync executor.

## Two-instance test

`TwoInstanceSyncTest` runs two clients ("PCs") on one account: interleaved sessions, an offline gap (stale results
dropped, facts kept), a lease takeover after a crash, and an immediate handover after logout. Each ends with both
ledgers holding exactly the site's live transactions, one owner per unit, every sold unit funded, and no
`OVER_ALLOCATED` or other rejection. `MiniLedger` is a small `SyncLedger` (journal, book, causal FIFO) that keeps the
seam's contract.

- Default: `FakeSyncServer`, an in-process model of the site's rules (revs, create-only, voids, lease and epoch,
  allocation, tax/cost/proceeds checks).
- Real site: start prices.osrs.cloud `scripts/sync-v2-test-server.ts` (the real handler and Postgres, test auth
  `user:<id>`, test clock), then `SYNC_V2_TEST_URL=http://127.0.0.1:4310 ./gradlew test --tests '*TwoInstanceSyncTest'`.
