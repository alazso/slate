# Slate

Modern crate plugin foundation for Paper 26.1+.

## Runtime guarantees (major hardening)

- Folia/Paper/Purpur-aware scheduling through Taffy's `Scheduler` for world/entity-sensitive operations.
- Open operation ledger persisted in SQL (`open_operations`, `open_operation_steps`) for retry-safe tracking.
- SQL is the authoritative state store; concurrent opens by the same player on the same crate are serialized with a local lock.
- Reward items name a custom item as `itemId: <plugin>:<id>`: `nexo:<id>`, `itemsadder:<namespace>:<id>` (or `ia:`), `oraxen:<id>`, `craftengine:<namespace>:<id>`, `mmoitems:<TYPE>:<ID>` or `hdb:<id>`, built through Taffy's `CustomItems` with metadata/PDC overlays. An `adapter` field naming the plugin beside the plugin's own `itemId` is read the same way.
- Physical keys set `key.provider` to `vanilla`, `nexo`, `itemsadder` (or `ia`), `oraxen`, `craftengine`, `mmoitems` or `headdatabase` (or `hdb`), with the plugin's item id in `key.providerItemId`.
- Preview/menu/animation/display visuals now use provider-aware item resolution with deterministic fallback materials.
- Crate lifecycle and eligibility checks support stateful crates (`active`, `disabled`, `hidden`, `archived`, `seasonal`), additive per-crate permissions, and optional WorldGuard-backed region constraints.
- Inventory GUI framework is now built-in (menu, preview, animation templates, and editor scaffolding) using Folia-safe scheduler dispatch + coroutine suspend flows.

## Supported platforms

- Paper 26.1+
- Purpur 26.1+
- Folia 26.1+
- Java 25+

## Build

Slate builds with Gradle 9.9.3 (through the wrapper) on Java 25.

```powershell
.\gradlew build
```

`.\gradlew databaseTest` runs the storage suites on SQLite and, in Docker containers, on MySQL 8.4, MariaDB 11.4 and PostgreSQL 17, so it needs a running Docker engine. `build` runs the SQLite suites but not the MySQL, MariaDB and PostgreSQL ones. CI runs both tasks on every push and pull request.

Build outputs:

- `build/libs/slate-<version>.jar`: the shaded plugin jar to install, with `<version>` taken from `gradle.properties`

The jar does not bundle HikariCP or the SQLite, PostgreSQL, MySQL and MariaDB JDBC drivers. Paper downloads them from its Maven Central mirror into the server's `libraries` folder the first time it loads Slate, so that first start needs internet access.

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
- `/crates preview <crate>` - open crate preview GUI when enabled; otherwise text preview (`slate.player.preview` and `slate.preview.<crate>`).
- `/crates open <crate> [amount]` - open a crate with virtual keys (`slate.player.open` and `slate.open.<crate>`).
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
- `/sla debug helditem|key|crate|player|eligibility|placeholder|database|storage|scheduler|integrations|dump|toggle`
- `/sla pity get|reset ...`, `/sla backup`, `/sla restore <backupFile>`, `/sla audit [limit]`

See `COMMANDS.md` for the full command, flag, and permission reference.

## Config versions

- `config.yml` carries `config-version` (current `2`). An older file is upgraded when Slate loads it: it gains every new key with its comments, loses the retired `cluster.redis` section and `currency.ledger` setting, and the previous file is kept as `config.yml.v<N>.bak`. A file whose `config-version` is newer than the running build is refused and left as it is.
- Root config includes `gui` settings (click cooldown, animation timeout, menu layout).
- `database.type` in `config.yml` selects `sqlite` (the default, in `slate.db` in Slate's folder), `mysql`, `mariadb` or `postgresql`. The bundled `config.yml` documents each `database` key, and Slate reads the section when the server starts.
- Crate files carry `config-version` (current `1`), lifecycle/requirements, and optional `animation` / `preview` GUI sections. A crate file without `config-version` is upgraded before it is read, its `crate-version` key becomes `config-version`, and the previous file is kept as `<name>.yml.v0.bak` beside it. A crate file newer than the running build is refused and left as it is.
- Probability editing commands remain file-backed (YAML is authoritative) and trigger a crate reload after each edit.
