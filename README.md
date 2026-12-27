# Slate

Modern crate plugin foundation for Paper 26.1+.

## Runtime guarantees (major hardening)

- Folia/Paper/Purpur-aware scheduling through Taffy's `Scheduler` for world/entity-sensitive operations.
- Open operation ledger persisted in SQL (`open_operations`, `open_operation_steps`) for retry-safe tracking.
- SQL is the authoritative state store; concurrent opens by the same player on the same crate are serialized with a local lock.
- Reward items name a custom item as `item-id: <plugin>:<id>`: `nexo:<id>`, `itemsadder:<namespace>:<id>` (or `ia:`), `oraxen:<id>`, `craftengine:<namespace>:<id>`, `mmoitems:<TYPE>:<ID>` or `hdb:<id>`, built through Taffy's `CustomItems` with metadata/PDC overlays. A `provider` field naming the plugin beside the plugin's own `item-id` is read the same way.
- Reward commands, messages, `broadcast-message` and the names and lore of delivered items take the built-in placeholders `<player>` or `%player%` (winner name), `<player_uuid>` or `%player_uuid%` and `<crate>` or `%crate%` without PlaceholderAPI. PlaceholderAPI placeholders are filled in for the winner in commands, messages, broadcasts and item lore. What a placeholder gives is inserted as plain text in messages, broadcasts and lore, and in a command it is stripped to letters, digits and `_ . : , + -` with no leading `-` unless it is a negative number, so a nickname cannot add a tag, a command argument or a flag.
- Physical keys set `key.provider` to `vanilla`, `nexo`, `itemsadder` (or `ia`), `oraxen`, `craftengine`, `mmoitems` or `headdatabase` (or `hdb`), with the plugin's item id in `key.item-id`. A `key.item-id` written `<plugin>:<id>`, such as `nexo:ruby`, needs no `key.provider`, as a reward item's `item-id` needs no `provider`.
- The key section and reward items name the same things the same way: `provider` and `item-id` for an item plugin source, `custom-model-data` for a list of custom model data numbers and `item-model` for a vanilla item model such as `minecraft:ominous_trial_key`.
- Preview/menu/animation/display visuals now use provider-aware item resolution with deterministic fallback materials.
- Crate lifecycle and eligibility checks support stateful crates (`active`, `disabled`, `hidden`, `archived`, `seasonal`), additive per-crate permissions, and optional WorldGuard-backed region constraints.
- Inventory GUI framework is now built-in (menu, preview, animation templates, and editor scaffolding) using Folia-safe scheduler dispatch + coroutine suspend flows.

## Supported platforms

- Paper and Purpur 26.1.2 build 66 or newer
- Folia 26.3 build 8 or newer
- Java 25

## Build

Slate builds with Gradle 9.9.3 (through the wrapper) on Java 25.

```powershell
.\gradlew build
```

`.\gradlew databaseTest` runs the storage suites on SQLite and, in Docker containers, on MySQL 8.4, MariaDB 11.4 and PostgreSQL 17, so it needs a running Docker engine. `build` runs the SQLite suites but not the MySQL, MariaDB and PostgreSQL ones. CI runs both tasks on every push and pull request.

Among those suites, the upgrade suites (`src/test/kotlin/so/alaz/slate/upgrade`) start the current build on the data folder and database of each released version. Each version keeps an upgrade snapshot in `src/test/resources/upgrade/<version>/`: `config.yml`, `crates/`, `locales/` and, when the version wrote one, `server-id.txt` as that version left them, its SQLite database `slate.db`, the dumps `postgres.sql`, `mysql.sql` and `mariadb.sql`, and `snapshot.yml`, the key balances, pity counts, cooldowns, pending prizes with their snapshots, open history, receipts with their delivery steps and server, anchors, key gives and queued key gives the database holds. Every snapshot folder with a `snapshot.yml` runs, on each database it holds, with no change to the suites, and each start checks that those values, the receipt steps, the store deliveries and the crate files stay as they were. `0.6.0` holds no MySQL or MariaDB dump, so it runs on SQLite and PostgreSQL. `build` fails when a folder under `upgrade/` other than the config-only `0.8.0` has no `snapshot.yml`, or a snapshot from `0.7.0` on lacks one of the four databases. `.\gradlew upgradeSnapshot` writes the snapshot of the current build to `build/upgrade-snapshot/<version>/`, with its data written through the storage calls the plugin makes and its dumps taken in Docker containers. It fails when the snapshot of that version is already stored.

Build outputs:

- `build/libs/slate-<version>.jar`: the shaded plugin jar to install, with `<version>` taken from `gradle.properties`

The jar does not bundle HikariCP or the SQLite, PostgreSQL, MySQL and MariaDB JDBC drivers. Paper downloads them from its Maven Central mirror into the server's `libraries` folder the first time it loads Slate, so that first start needs internet access.

## Releases

Pushing a tag `v<version>` runs the Release workflow (`.github/workflows/release.yml`). It fails when the tag differs from `version` in `gradle.properties` or that version ends in `-SNAPSHOT`, and does nothing when the GitHub Release of the tag already exists. Otherwise it runs `./gradlew build`, checks the jar contents and creates a GitHub Release titled `Slate <version>` with `slate-<version>.jar` attached. 0.x versions and versions with a pre-release suffix such as `1.0.0-beta.1` are marked as pre-releases.

The release notes are the section of `CHANGELOG.md` headed `## [<version>]`. Before tagging, rename `## [Unreleased]` to `## [<version>] - <YYYY-MM-DD>`; a tag without that section fails before the build.

Each release gate, a pre-release included, adds the upgrade snapshot of the version it releases. On the commit to tag, run `.\gradlew upgradeSnapshot`, copy `build/upgrade-snapshot/<version>/` to `src/test/resources/upgrade/<version>/`, run `.\gradlew databaseTest` and commit the snapshot before pushing the tag. A stored snapshot is never rewritten: it stays as the released version left its data, so later builds keep starting on it.

Running the workflow by hand with `dry_run` on (the default) resolves the version, builds and uploads the jar and the release notes as a workflow artifact without creating a release, and warns instead of failing when the CHANGELOG section is missing. With `dry_run` off it creates the release of the tag `v<version>`, which must point at the commit the run is on.

## Local server smoke tests

```powershell
.\gradlew runServer
.\gradlew runPurpurServer
```

## Repository

https://github.com/alazso/slate

## Commands

Slate registers three command roots:

- `/slate` with alias `/sla` - admin and maintenance commands.
- `/crates` - player crate interactions.
- `/keys` - player virtual key balance checks.

Player commands:

- `/crates list` - list loaded crate ids (`slate.player.list`).
- `/crates menu` - open player crate menu GUI (`slate.player.menu`).
- `/crates preview <crate>` - open crate preview GUI when enabled; otherwise text preview (`slate.player.preview`; refused when `slate.preview.<crate>` is set to false).
- `/crates open <crate> [amount]` - open a crate with virtual keys (`slate.player.open`; refused when `slate.open.<crate>` is set to false).
- `/crates claim` - claim pending rewards (`slate.player.claim`).
- `/crates locate` - show the nearest anchor in the current world (`slate.player.locate`).
- `/crates history [crate]` - show recent open history (`slate.player.history`).
- `/crates pity [crate]` - show pity counters (`slate.player.pity`).
- `/keys [crate]` - show virtual key balances (`slate.player.keys`).

Admin commands:

- `/sla help [page]`, `/sla version`, `/sla health`, `/sla reload`
- `/sla key give|take|set|clear|balance ...`
- `/sla anchor set|remove|list|tp|refresh`
- `/sla crate chances|validate|simulate ...`
- `/sla reward weight|chance|tier ...`
- `/sla tier list|create|delete|rename|weight|info|rewards ...`
- `/sla debug helditem|key|crate|player|eligibility|placeholder|database|storage|scheduler|integrations|metrics|dump|toggle`
- `/sla pity get|reset ...`, `/sla backup`, `/sla restore <backupFile>`, `/sla audit [limit] [--player ...] [--crate ...] [--state ...] [--since ...] [--until ...] [--page ...]`, `/sla audit <id>`

See `COMMANDS.md` for the full command, flag, and permission reference.

## Config versions

- `config.yml` carries `config-version` (current `6`). An older file is upgraded when Slate loads it: it gains every new key with its comments, loses the retired `cluster.redis` section, the `currency.ledger` setting and every `currency` key but `currency.vault.enabled`, has each setting renamed to its kebab-case name, keeping its value and comments, with each renamed setting written after the other settings of its section, and the previous file is kept as `config.yml.v<N>.bak`. A file whose `config-version` is newer than the running build is refused and left as it is.
- Every setting of `config.yml` and of the crate files has a kebab-case name. A setting still written under its old camelCase name, such as `maxPulls` for `max-pulls`, loads under its new name with a console warning that names both; the file gets the new names when it is upgraded, and a crate file also when the editor or a command such as `/sla crate set` saves it. When a file of the current version sets both names, the new one is read and the old one is ignored with a warning. A file that is upgraded and sets both keeps the value under the old name, the one the earlier version read, and the console line of the upgrade names both values. `/sla crate get`, `set` and `unset` take an old name as its new one.
- Root config includes `gui` settings (click cooldown, animation timeout, menu layout).
- `database.type` in `config.yml` selects `sqlite` (the default, in `slate.db` in Slate's folder), `mysql`, `mariadb` or `postgresql`. The bundled `config.yml` documents each `database` key, and Slate reads the section when the server starts.
- Crate files carry `config-version` (current `2`), lifecycle/requirements, and optional `animation` / `preview` GUI sections. A crate file without `config-version` is upgraded before it is read, its `crate-version` key becomes `config-version`, the `amount` of each currency cost and grant is converted from the minor units of 0.6.0 to major units, and the previous file is kept as `<name>.yml.v0.bak` beside it. A crate file newer than the running build is refused and left as it is. The amounts are converted only on the data folder's first start of this version, told from `config.yml` before its own upgrade: a `config.yml` below `config-version: 2` converts, and the start first writes `crates/.currency-conversion` with the decimals it uses; no `config.yml` is a fresh install, which converts nothing and refuses a crate file that has a currency amount and no `config-version`, asking for `config-version: 0` (0.6.0 minor units, converted) or `config-version: 1` (major units, the layout of 0.7.0 and 0.8.0); a `config.yml` at version 2 or later converts only while `crates/.currency-conversion` exists. A crate file that writes `config-version: 0` is always converted. A 0.6.0 amount that is not a whole number is truncated to whole minor units, as 0.6.0 read it, with a warning naming the file and the key. `.currency-conversion` is deleted once no crate file in the crates folder, subfolders included, reads `config-version: 0`; with `crate-scan-recursive: false`, a 0.6.0 file in a subfolder is named in a warning at each load until it is loaded with `crate-scan-recursive: true`, moved out or deleted. A crate file written later without `config-version` is given `config-version: 2` and its amounts are read as written. A crate file of `config-version: 1` is upgraded to version 2 when it is read: each setting gets its kebab-case name, each renamed setting of a section is written after the other settings of that section, a renamed key of a reward item keeps its place, and the previous file is kept as `<name>.yml.v1.bak`. Each server's crates folder converts on its own first start, also when servers share a database.
- `metrics.enabled` in `config.yml`, on by default, sends anonymous usage statistics and the errors Slate catches to FastStats. The comment above it in the bundled `config.yml` lists every value sent, including a random server id FastStats keeps in `plugins/faststats/config.properties`; no player names, player UUIDs or addresses are sent. `plugins/faststats/config.properties` turns FastStats off for every plugin on the server.
- Crate currency costs (`costs`) and currency prizes (`prizes.<id>.grants`) move money through the economy plugin registered with Vault, such as EssentialsX, found even when it registers after Slate. Each entry is `type: currency` with an `amount` of money in major units, such as `12.50`; `provider` may be left out, or set to `vault` or `default`. An amount that is not above 0 at 4 decimal places is a load error naming the file and the key. `currency.vault.enabled` in `config.yml` switches this off.
- A paid opening consumes the key, records it, then withdraws the cost. A withdraw that does not go through gives the key back and takes no money.
- Probability editing commands remain file-backed (YAML is authoritative) and trigger a crate reload after each edit.
