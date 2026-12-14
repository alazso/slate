# Changelog

All notable changes to Slate are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Added

- Crate animations accept `sound-tick-volume`, `sound-tick-pitch`, `sound-reveal-volume` and `sound-reveal-pitch` per crate.
- Crate animations accept `sound-tick-pitch-rise`, which shifts the tick sound pitch by the given amount as the animation slows down (positive values raise it, negative values lower it).
- Physical keys created by CrazyCrates open the matching Slate crate while CrazyCrates is not enabled.
- `paper-plugin.yml` declares WorldGuard, WorldEdit, Nexo, ItemsAdder, Oraxen, CraftEngine, MMOItems, HeadDatabase and CrazyCrates as optional dependencies loaded before Slate, beside Vault and PlaceholderAPI.
- `paper-plugin.yml` declares every Slate permission node with a description and a default, and the wildcards `slate.*`, `slate.player.*`, `slate.admin.*`, `slate.admin.key.*`, `slate.admin.anchor.*`, `slate.admin.debug.*`, `slate.crate.*`, `slate.reward.*` and `slate.tier.*`. Every node defaults to operators only, except `slate.animation.skip`, which defaults to false and is granted by no wildcard.
- `config.yml` and every crate file carry a layout version under `config-version`, and Slate upgrades an older file when it loads it, keeping the previous file beside it as `<file name>.v<N>.bak`. A 0.6.0 `config.yml` (version 1) moves to version 2, gains every key it lacks with its comments and loses the `cluster.redis` section and the `currency.ledger` setting. The comments above `currency.default-provider` and `currency.default-currency` are replaced with the 0.7.0 ones unless the owner changed them. The upgrade keeps every value, so a file with `currency.default-provider: ledger` stops Slate from enabling until it is set to `auto` or `vault`. A crate file without `config-version` moves to version 1, with its `crate-version` key renamed to `config-version`.

### Changed

- Physical keys match a crate by their crate tag only, so editing a key's name, lore or model no longer invalidates keys already handed out.
- Opening locks are local to the server.
- `currency.default-provider` accepts `auto` or `vault`, and `currency.default-currency` defaults to `money`.
- Crate currency costs and rewards must use the `vault` or `default` provider.
- `/slate debug integrations` lists every optional dependency declared in `paper-plugin.yml`.
- Errors Slate recovers from are logged with their stack trace. The same error from the same place repeated within a minute is logged once, followed by one line with the number of repeats.
- A failed reward command in `/slate audit` shows the command as configured, before `%player%` is replaced.
- A pending prize that fails to deliver when claimed is logged, and a full inventory while delivering a prize from an opening is logged as a warning instead of an error.
- `/slate key give`, `take` and `set` with `--physical` return 0 when the target is offline or the operation is `set`.
- The plugin jar no longer bundles HikariCP or the SQLite and PostgreSQL drivers. Paper downloads HikariCP and the SQLite, PostgreSQL, MySQL and MariaDB drivers from its Maven Central mirror the first time it loads Slate, so that first start needs internet access. The jar shrinks from 28.5 MB to about 11 MB.
- Scheduling runs through Taffy's `Scheduler` on Paper and Folia alike, and a scheduled task that throws is reported with Slate's other errors.
- Shutdown runs every step even when one fails, in this order: the PlaceholderAPI expansion, open menus and their animations, crate displays, scheduled tasks, the running crate openings and pending prize claims, then storage. Shutdown refuses new openings and claims, and waits up to 5 seconds for the running ones to record their prizes before storage closes. A failing step is logged as a warning with its stack trace.
- `SlateAPI.scheduler()` returns the copy of Taffy's `Scheduler` bundled in Slate, relocated under `so.alaz.slate.libs.taffy`, and `SlateAPI.globalDispatcher()` returns Slate's coroutine dispatcher for the global region thread, typed as the bundled kotlinx `CoroutineDispatcher` relocated under `so.alaz.slate.libs.kotlinx`. Another plugin cannot use either with its own copy of Taffy or kotlinx.
- A crate `cooldown` is a whole number followed by `ms`, `s`, `m`, `h` or `d` in any letter case, such as `250ms`, `90s` or `1d`. A sign, a decimal point, a space before the unit or more than one unit is refused, and the validation error names the accepted form. The crate editor's cooldown prompt names the same form, and its Cooldown tile shows the cooldown in that form, with `0s` for none. `/slate crate set <crate> cooldown <value>` refuses a value in another form before it changes the file, and saves the value in the largest unit that divides it exactly, as the editor does.
- A `config.yml` or crate file whose `config-version` is newer than the running build is refused with a line that names the file, its version and the version the build supports, and is left as it is. A refused `config.yml` stops Slate from enabling, or keeps the settings in effect on `/slate reload`, and a refused crate file keeps the crate it last loaded.
- A `config.yml` or crate file that is not valid YAML is reported with the position of the error instead of being read as empty, and a crate file named `<name>.yaml` is reported with a line to rename it to `<name>.yml`. A `config.yml` that is not valid YAML or not saved as UTF-8 stops Slate from enabling, or keeps the settings in effect on `/slate reload`.
- Slate no longer reads a crate file whose name starts with a dot. With `crateScanRecursive`, it no longer reads a subfolder whose name starts with a dot or a subfolder reached through a symbolic link. Such files are skipped without a log line, and the commands and crate editor actions that find a crate file by its id skip them too.
- `/slate crate create`, `clone` and `rename` and the crate editor's create and clone prompts refuse a new crate id that starts with a dot, before they write, copy or move a file.
- Crate files that give one crate id, such as two files of one name in different subfolders read with `crateScanRecursive`, all fail to load with a line naming them, instead of one replacing the other. A crate already loaded from one of them stays in effect.
- `/slate reload` logs the errors of a `config.yml` it does not apply.
- The bundled crate files and the crate files the editor and `/slate crate create` write carry `config-version: 1` in place of `crate-version: 1`.

### Removed

- Ledger economy support and the `currency.ledger.enabled` setting.
- The internal Slate currency, with its player and admin commands and its currency manager menu. Existing internal currency balances stay in the database but are no longer read.
- The `slate` currency provider.
- Redis cluster coordination and the `cluster.redis` config section.
- The `/sla session` and `/sla migrate` commands and the `slate.admin.session` and `slate.admin.migrate` permissions.
- `PlatformScheduler`, `CancellableTask` and `BukkitMainDispatcher`, with `SlatePlugin.platformScheduler` and `SlatePlugin.mainDispatcher`.
- `ServerPlatform.current`, replaced by `ServerPlatform.of`, which names the platform from `Scheduler.mode()`.

### Fixed

- Opening a crate with a held key no longer places the key item or uses the clicked block.
- The debug command reads held item tags by their stored type.
- An opening, a pending prize claim or a crate interaction whose player leaves before Slate reaches the player's thread no longer waits for good. An opening that already chose its prize pays its currency grants and keeps its items and commands pending, also on Paper, where the items were given to the player who had left, and when the player has left and rejoined since.
- Stopping the server during an opening no longer logs `IllegalPluginAccessException`, and an opening waiting on the player's thread or in its animation ends and records its prize as pending instead of waiting for good.
- A crate opening or pending prize claim cancelled while it waits for the player's thread either gives the prize or keeps it pending, never both.
- A pending prize claim that delivers nothing leaves the pending prizes and the time each was won as they were, and a claim running when the server stops finishes before storage closes, so it cannot lose the prizes it keeps pending.
- A prize kept pending no longer loses its currency grants. An opening whose prize is kept pending because of a full inventory, a failed reward command or an invalid prize item pays the grants once, and claiming the prize later gives its items and commands without paying them again.
- An opening or a pending prize claim whose prize items do not all fit in the player's inventory gives none of them, runs none of the prize's reward commands and keeps the whole prize pending. It no longer gives the stacks that fit and then gives them again when the prize is claimed.
- A cooldown set in the crate editor is saved in the largest unit that divides it exactly, such as `90s` or `1d`, and the crate reloads with it. The editor no longer saves it in milliseconds in a form that failed validation, which kept the crate's previous version until a restart and then stopped the crate from loading. A crate file holding a cooldown in milliseconds, such as `5400000ms`, loads.
