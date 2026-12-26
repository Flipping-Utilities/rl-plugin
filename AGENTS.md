# Flipping Utilities (RuneLite plugin): notes for agents

Read this before changing code. `README.md` covers features and Hub publishing; `docs/v2/*.md`
cover each 2.0 area in depth.

## Rules

- **Java 11, no new runtime dependencies.** The Plugin Hub builds `src/main` with its own `build.gradle`/`settings.gradle`
  (release 11, RuneLite client plus Lombok only). Anything in this repo's `build.gradle` (tasks, test deps) only
  affects local and CI builds; nothing in `src/main` may rely on it.
- **Plugin Hub rules:** HTTP only through the injected `OkHttpClient` (never `new OkHttpClient()` or
  `HttpURLConnection`), no reflection or native code, no new threads that outlive `shutDown()`.
- **Versions** live in three places that must match: `build.gradle` `version`, `runelite-plugin.properties`
  `version`, and `src/main/resources/.../build-info.properties` (`BuildInfoResourceTest` checks them).
- **Branches:** work on a `v2/*` branch in a worktree and open a PR into `v2/main`. The owner merges `v2/main` into
  `master`; a push to `master` publishes a Hub snapshot. Never force-push `hub/publish`.
- Never log into the game from an automated run. `runPlugin -PrlHome=<tmp>` keeps RuneLite off the real profile.
- No AI attribution in commits or PRs.

## Map

| Package | What | Docs |
|---|---|---|
| `controller` | Plugin entry (`FlippingPlugin`), opening a history folder (`FolderOpener`), and the wiring for 2.0 (`V2Integration`, `SidebarV2`, `SyncV2Wiring`, `UnresolvedWiring`) | README "General Structure" |
| `model`, `db` | The 1.x account file, for the upgrade and the escape hatch only (`No1xDependencyTest`); also `Option` and the chart series | `docs/v2/w3-migration.md` |
| `ui`, `jobs`, `itemview`, `utilities` | GE slot decorations, charts and the sign-in panel; wiki prices and the slot push; market data | |
| `v2/model` | Record types and `RecordCodec` (the journal and wire format) | `docs/v2/records.md` |
| `v2/ledger` | The ledger engine: matching, recipes, decisions, snapshots (single writer) | `docs/v2/w2-engine.md` |
| `v2/storage` | Journal storage per account, v1 converter, import and escape hatch (`v1/`), fills, export | `docs/v2/storage.md` |
| `v2/runtime` | `V2Runtime` (lifecycle, writer role, multi-client), `LedgerSync`, sidebar sources | `docs/v2/multi-client.md` |
| `v2/sync` | Sync v2 engine and transport, the plugin's only trade sync (on with "Sync trades" and a sign-in) | `docs/v2/sync.md` |
| `osrscloud` | osrs.cloud sign-in (`SiteAuth`, `SiteApi`, `SessionFile`), `OsrsCloudSession` (sign-in state and listener, the osrs.cloud thread, the live slot push, the `SyncControl` sync v2 attaches to), `RetryBackoff` | `docs/v2/sync.md` |
| `v2/migration` | Upgrading 1.x histories (preview, recalc, hybrid) | `docs/v2/w3-migration.md` |
| `v2/unresolved`, `v2/recipes` | Review queue (detectors, suggestions, answers) and the recipe catalog | `docs/v2/w4-unresolved.md`, `recipes.md` |
| `v2/ui`, `v2/data/ui` | The 2.0 sidebar (screens bind immutable `@Value` snapshots via `SidebarController`) | `docs/v2/sidebar.md` |
| `v2/ingame`, `v2/live` | Live loop: slot overlay, offer setup strip, chips, completion feedback; live snapshots | `docs/v2/w11-strip-spike.md` |

2.0 records every account. At the first start every v1 `<rsn>.json` upgrades without asking (the logged-in account
first; a file without an account id once RuneLite's character list or a login says whose it is), and the file is **frozen**: 2.0 never writes it except
through the escape hatch (`V2Runtime.writeV1Copy`, on request), and what another 1.x client saves into it is still
imported. Offers of an account that isn't open yet wait in `accounts/.pending/`. No 1.x account is ever
loaded to run the plugin.
See `docs/v2/w3-migration.md` ("1.x retired") before touching any of this.

## Threads

| Thread | Runs | Rules |
|---|---|---|
| Client thread | RuneLite events, widgets, `Client`/`ItemManager` calls | Never block (no `join`/`get`, no disk or network). Client API only here (`clientThread.invoke*`). |
| EDT | Swing; RuneLite runs `startUp()`/`shutDown()` here | Swing only here (`SwingUtilities.invokeLater`). Never block. |
| `flipping-ledger` | The ledger engine and journal storage (the single writer) | Everything engine/store-mutating runs here via `engine.submit`/`read`. Others read published snapshots. |
| RuneLite's shared scheduler (`plugin.getExecutor()`) | One thread shared by **every** plugin | Only short, non-blocking tasks. |
| Named daemon executors | sidebar worker/readers, osrs.cloud sync, unresolved detectors, migration, live provider | Created and shut down by their owner. |

**A thread's outermost catch takes `Throwable`** (`utilities.Safely`, or a catch of its own when somebody waits for the
work). An executor keeps an Error to itself: a repeating task never runs again, a flag stays set, a future is never
completed, and nothing is logged.

## Commands

Use JDK 11 (`JAVA_HOME` or a local, ignored `gradle.properties` with `org.gradle.java.home`).

| Command | What |
|---|---|
| `./gradlew compileJava compileTestJava` | Compile everything |
| `./gradlew test` | Fast tests, a few minutes, parallel forks |
| `./gradlew test --tests 'com.flippingutilities.v2.ledger.*'` | One area |
| `./gradlew slowTest` | `@Category(SlowTests.class)`: multi-client runs, timing and heap budgets, corpus replays |
| `./gradlew slowTest -Dv2.corpus=<dir>` | Also the corpus tests (real v1 files; never committed) |
| `./gradlew test --tests '*TenClientsTest' -Dv2.tenClients.seed=N` | Replay a random multi-client run (`v2.mixed.seed` for `MixedClientsTest`) |
| `./gradlew runPlugin -PrlHome=<tmp>` | Development client on a throwaway profile |
| `./gradlew renderTrade -Pout=<dir> [-Ponly=01-working]` | The Trade tab and sidebar header in every state (stress data, logged out, loading, toast, focus...) at real heights, 2x |
| `./gradlew renderProfit -Pout=<dir> [-Ponly=01-week]` | The Profit tab in every state, over real ledgers (`ProfitLedger`: trades go through the engine) |
| `./gradlew renderItem -Pout=<dir> [-Ponly=01-holding]` | The item page and what opens from it (pairing, delete, made from parts) over a real ledger, 2x |
| `./gradlew renderHoldings -Pout=<dir> [-Ponly=01-all]` | Holdings and the search in every state over a real ledger, at real heights, 2x |
| `./gradlew renderUnresolved -Pout=<dir> [-Ponly=01-list]` | "To review" in every state, over a real ledger with the real detectors (`UnresolvedDemo`), 2x |
| `./gradlew renderInGame -Pout=<dir> [-Ponly=01-slots] [-Part=<sprites>]` | What the plugin draws in the game, over a rebuilt screen, 2x; `-Pbench` prints time and bytes per frame. Never commit game art |
| `./gradlew renderSettings -Pout=<dir> [-Ponly=01-settings]` | Settings, osrs.cloud and Backup and data in every state, at real heights, 2x |
| `./gradlew renderUpgrade -Pout=<dir> [-Ponly=01,04]` | The first start after 1.x (and for somebody new) in every state, over real upgrades of made-up 1.x files (`UpgradeScenes`), 2x |
| `./gradlew renderSidebar` / `renderItemView` / `renderMigration` | Render UI screens to PNG for review |
| `./gradlew refreshRecipeCatalog` | Release step only: update the compiled-in recipe catalog |

Mark any new test that takes over ~5 s, or measures wall-clock time or heap, with `@Category(SlowTests.class)`.

### Opt-in tasks (environment-gated, never in `test`)

| Task | Environment |
|---|---|
| `ledgerData` / `unresolvedData` | `LEDGER_DATA_DIR`, `LEDGER_CACHE_DIR`, `LEDGER_OUT` (real v1 files, aggregates only) |
| `betaSyncCheck` | `SYNC_V2_BETA_URL`, `SYNC_V2_BETA_SESSION_FILE` (writes only to accounts it creates) |
| `e2eTest` (sign-in and slot push) | `OSRSCLOUD_E2E_SITE`, `OSRSCLOUD_E2E_SESSION` (+ optional `_ACCOUNT`) |
| fixture regeneration | `REGEN_V2_FIXTURES=1` |

## Invariants that are easy to break

- A field added to a record in `v2/model` must be added to `RecordCodec`'s encoder **and** decoder,
  and for trades, fills, transactions and decisions to `v2/storage/FastLines` (`FastLinesTest` fails without it).
- Closed months (`v2/storage/columns`) hold users' whole history: never change what a column means or what `Facts`/`Legs`
  expect without a new `MonthFile.VERSION` and a reader for the old one (`MonthFileFormatTest`). `RecordCodec`'s and
  `JournalLines.encode`'s output and `Shares.share` are part of that format too; `ColumnValues` never gets a new value.
- Change a detector, threshold or backlog-row text in `v2/unresolved` → bump `Det.VERSION` (the pass cache keys on it).
- Config keys: declare them on `FlippingConfig`; renames and removals go through `v2/settings/ConfigMigration`
  (bump its version). Hidden config items are storage, not settings.
- Files the plugin writes in the game folder must not look like accounts: 1.x treats every `*.json` there as an account
  except `accountwide.json`, `*.backup.json` and `*.special.json`.
- Snapshots handed to the UI are immutable; screens bind them and never reach into the engine.

## Known slow or flaky

- `TenClientsTest` seed 95028 failed ~2/60 runs under load before PR #159; rerun before chasing it.
- The `slowTest` timing and heap tests (`ThreadBudgetTest`, `MemoryBudgetTest`, `StorageTimingsTest`) are
  load-sensitive: don't run them next to other heavy jobs.

## Style

- Tabs in `v2/` and new files, 4 spaces in the 1.x packages (`.editorconfig`). Match the file you edit.
- Prefer small files and small value classes (Lombok `@Value`/`@Builder`) over `Object[]` tuples and string keys.
- Comments explain why. Don't cite review ids (B1, M13…) alone; say the reason.
