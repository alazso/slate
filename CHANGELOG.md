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
- `locales.add-missing-keys` in `config.yml`, on by default: when Slate enables, every message `locales/en.yml` lacks is added at the end of the file with its shipped text. The owner's own lines stay as they are. The start that adds them still logs the warning that lists the messages the file lacks, before the line that counts the messages added.
- `placeholders.formatted-output` in `config.yml`, off by default: when on, the color, decoration, gradient, rainbow and reset tags in PlaceholderAPI output are read in hologram lines and menu titles. Click, hover and other tags in that output, and every tag in PlaceholderAPI output in chat messages, are shown as written. Reward commands fill in `%player%` alone and no PlaceholderAPI placeholder.
- Messages for the crate editor's notices after a change, for its General, Costs, Eligibility, Animation, Rewards and Preview tab tiles, and for the opening animation's menu title.
- Messages under `messages.chat.help.commands` that describe each `/slate` command in `/slate help`, named by the command's path, such as `messages.chat.help.commands.key.give`.
- `database.type` in `config.yml` accepts `sqlite`, `mysql`, `mariadb` and `postgresql` in any letter case, and reads `postgres`, the name 0.6.0 used, as `postgresql`.
- `database.ssl-mode` in `config.yml`: `disable`, `prefer`, `trust` or `verify-full`, `prefer` by default. `prefer` encrypts a MySQL or PostgreSQL connection when the server offers TLS without checking its certificate, as the PostgreSQL connections of 0.6.0 did, and does not encrypt a MariaDB connection.
- `database.async-threads` in `config.yml`, 2 by default: the threads that run database work, from 1 to `database.poolSize`. The upgrade of a 0.6.0 `config.yml` adds it, and sets it to 1 when `database.poolSize` is 1.
- `/slate debug storage`, under `slate.admin.debug.database`: the database Slate runs on, whether its storage is open, the connections of each pool in use and idle, the threads waiting for one and the pool's maximum, and the name and version of the JDBC driver of Slate's connections, which shows when a driver bundled with the server is used in place of the one Slate downloads. Its lines hold no host, user, password or file path.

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
- The plugin jar no longer bundles HikariCP or the SQLite and PostgreSQL drivers. Paper downloads HikariCP and the SQLite, PostgreSQL, MySQL and MariaDB drivers from its Maven Central mirror the first time it loads Slate, so that first start needs internet access. The jar shrinks from 28.5 MB to about 6 MB.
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
- Messages, menu text and hologram lines render through Taffy's `Text` and `Messages`. PlaceholderAPI fills in the placeholders of a template once, and those of an inserted crate, prize or tier name or other text the owner wrote once. It never fills in those of any other inserted value. A MiniMessage tag in what a placeholder returns is shown as written, so a nickname or other placeholder output holding a tag cannot add a click event. Section-sign color and format codes in that output still apply, to the output only. A player name, typed input or error inserted into a message is shown as written, and crate, prize and tier names keep their formatting. A color or format that a crate, prize or tier name leaves open no longer carries into the text after the name.
- A message sent to a player is rendered on the player's thread, with PlaceholderAPI asked for that player. Menu text without a viewer and a message sent to the console ask PlaceholderAPI for no player.
- Menu titles show their colors and are no longer cut to 32 characters.
- The crate editor's General, Costs, Eligibility, Animation, Rewards and Preview tab tiles show their own name and a description line from `messages.gui.editor.tab.<tab>`, above the common tab lore.
- A `{name}` in a locale file is read in any letter case.
- With `language` set to anything other than `en`, a message that `locales/<language>.yml` lacks is shown in the English text bundled with Slate instead of the text in `locales/en.yml`, and each time the locale files are read a warning lists those messages. When `locales/<language>.yml` does not exist, every message is shown in the bundled English text instead of the text in `locales/en.yml`, with a warning that names the missing file. Changes to `locales/en.yml` show only while `language` is `en`. `locales.add-missing-keys` adds messages to `locales/en.yml` alone and never writes to the file of another language, so a message new in 0.7.0 shows in the bundled English text until it is added to that file by hand.
- Log lines no longer start with a second `[Slate]`, and debug lines start with `[DEBUG]`.
- The bundled crate detail tier tile colors the tier name with `<tier_color>`. A locale file that writes the color as `<{tierColor}>` still shows it.
- The bundled messages for a cloned or renamed crate and a renamed tier write `→` in place of `->`.
- The bundled crate files and the crate files the editor and `/slate crate create` write carry `config-version: 1` in place of `crate-version: 1`.
- `/slate help` lists every `/slate` command the sender has the permission for, read from the registered commands each time it runs, so `/slate editor`, `crate create`, `clone`, `rename`, `get`, `set` and `unset`, `audit`, `backup`, `restore`, `pity` and the other commands it left out are listed. Each line starts with `/slate`, writes a required argument as `<name>` and the optional rest of a command in brackets, and shows the command's description from `messages.chat.help.commands`. The bundled help messages name `/slate help` in place of `/sla help`.
- `/slate key`, `/slate pity` and the key manager menu's player prompt take a player as a UUID with dashes, the exact name of an online player or a name the server has cached. `/slate pity` also accepts a UUID and an online player the server has not cached, and suggests player names.
- Player name suggestions list only the online players the sender can see.
- Storage runs through Taffy's `taffy-storage`. SQLite runs in WAL mode, so `slate.db-wal` and `slate.db-shm` sit beside `slate.db` while the server runs. Before a schema update of a SQLite database that already holds tables, Slate copies the database to `backups/data-<version>-<time>.db` in its data folder and keeps the newest five copies. `/slate backup` and the admin panel's Create Backup tile still copy `slate.db` alone, so a backup taken while the server runs can lack the changes held in `slate.db-wal`, and `/slate restore` leaves `slate.db-wal` and `slate.db-shm` in place, so SQLite can apply changes made before the restore to the restored database.
- The first start on a SQLite or PostgreSQL database that 0.6.0 or earlier set up takes it over: Slate records the schema version of its `slate_schema_version` table as applied, renames that table to `slate_schema_version_baseline` and keeps every row as it is, with UUIDs in the shape 0.6.0 wrote them. On SQLite the database is first copied to `backups/data-<version>-<time>.db`. A database that lacks a table or a column of the schema version `slate_schema_version` records stops Slate from enabling, with one line that names what it lacks, and is left as it was.
- A database that cannot be reached, cannot be brought up to date or does not start within 30 seconds stops Slate from enabling, with one line that names the reason. For a database that cannot be reached or brought up to date, the line reads `Cannot start the database. State: failed to start: <reason>`, with hosts, addresses, users, passwords and file paths in the reason hidden. Any other failure of the start is logged with its stack trace.
- Shutdown waits up to 10 seconds for the database work already queued, and logs a warning with the number of pieces of work that did not run when that time runs out.
- A `database.port` of 0, or no `database.port`, connects to port 3306 on MySQL and MariaDB and 5432 on PostgreSQL. The bundled `config.yml` writes `port: 0` and a comment above each `database` key, and an upgraded `config.yml` keeps the port it has.
- With `database.type` set to `mysql`, `mariadb` or `postgresql`, a `database.port` outside 0 to 65535, an unknown `database.ssl-mode`, a `database.poolSize` below 1, a `database.connectionTimeoutMs` below 250, or a `database.async-threads` below 1 or above `database.poolSize` stops Slate from enabling with a line that names the key. Any other `database.type` stops it with a line that names `database.type`. SQLite reads none of the other `database` keys, so they are not checked for it.

### Removed

- Ledger economy support and the `currency.ledger.enabled` setting.
- The internal Slate currency, with its player and admin commands and its currency manager menu. Existing internal currency balances stay in the database but are no longer read.
- The `slate` currency provider.
- Redis cluster coordination and the `cluster.redis` config section.
- The `/sla session` and `/sla migrate` commands and the `slate.admin.session` and `slate.admin.migrate` permissions.
- `PlatformScheduler`, `CancellableTask` and `BukkitMainDispatcher`, with `SlatePlugin.platformScheduler` and `SlatePlugin.mainDispatcher`.
- `ServerPlatform.current`, replaced by `ServerPlatform.of`, which names the platform from `Scheduler.mode()`.
- `LocaleManager`, `MessageService` and `ComponentUtil`, with `SlateAPI.messageService()`, `SlatePlugin.localeManager` and `SlatePlugin.messageService`. `SlateAPI.messages()` returns the `SlateMessages` that replaces them.
- `GuiText.raw`, `GuiText.loreBlock` and the `SlateGui.title` property. A `SlateGui` takes its title as a `GuiTitle`, rendered for the viewer when the menu opens, and `DisplayService` takes the function that renders a hologram line.
- `ExposedStorage`, `DatabaseFactory`, `DatabaseFactoryResult`, `MigrationRunner`, the `so.alaz.slate.storage.Dialect` class and the table objects under `so.alaz.slate.storage.tables`, with the bundled Exposed library. `SlatePlugin.storageService` is a `TaffyStorage`, which implements `StorageService`.

### Fixed

- Opening a crate with a held key no longer places the key item or uses the clicked block.
- The debug command reads held item tags by their stored type.
- The crate editor's notices after a change show their text instead of a message key.
- The key count on the crate detail menu's Cannot Open tile closes its tags.
- Giving a player virtual keys that would take the balance past 2147483647 keeps it at 2147483647 instead of setting it to 0.
- The crate editor's title shows the crate name instead of `{crate}`.
- A message that is empty in the locale file sends nothing instead of `broadcastPrefix` alone.
- An opening, a pending prize claim or a crate interaction whose player leaves before Slate reaches the player's thread no longer waits for good. An opening that already chose its prize pays its currency grants and keeps its items and commands pending, also on Paper, where the items were given to the player who had left, and when the player has left and rejoined since.
- Stopping the server during an opening no longer logs `IllegalPluginAccessException`, and an opening waiting on the player's thread or in its animation ends and records its prize as pending instead of waiting for good.
- A crate opening or pending prize claim cancelled while it waits for the player's thread either gives the prize or keeps it pending, never both.
- A pending prize claim that delivers nothing leaves the pending prizes and the time each was won as they were, and a claim running when the server stops finishes before storage closes, so it cannot lose the prizes it keeps pending.
- A prize kept pending no longer loses its currency grants. An opening whose prize is kept pending because of a full inventory, a failed reward command or an invalid prize item pays the grants once, and claiming the prize later gives its items and commands without paying them again.
- An opening or a pending prize claim whose prize items do not all fit in the player's inventory gives none of them, runs none of the prize's reward commands and keeps the whole prize pending. It no longer gives the stacks that fit and then gives them again when the prize is claimed.
- A flag suggestion of `/slate key` and `/slate crate delete` replaces the flag being typed instead of every flag typed before it.
- A cooldown set in the crate editor is saved in the largest unit that divides it exactly, such as `90s` or `1d`, and the crate reloads with it. The editor no longer saves it in milliseconds in a form that failed validation, which kept the crate's previous version until a restart and then stopped the crate from loading. A crate file holding a cooldown in milliseconds, such as `5400000ms`, loads.
- Security fix: the crate editor's create and clone prompts refuse a crate id with a character other than ASCII letters, digits, `_`, `-`, `.` and `+`, such as `/`, `\` or a space, and an id whose crate file would sit outside `plugins/Slate/crates`, before they write or copy a file. A player with `slate.crate.editor` could type an id such as `sub/../../../LuckPerms/config` to overwrite a `.yml` file outside the crates folder that the server can write.
