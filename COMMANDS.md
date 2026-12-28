# Slate Commands Reference

This document describes all currently registered command paths, flags, and permissions.

## Registered Root Commands

| Root Command | Alias | Audience | Description |
|---|---|---|---|
| `/slate` | `/sla` | Admin | Main Slate admin command tree. |
| `/crates` | _(none)_ | Player | Player-facing crate interactions. |
| `/keys` | _(none)_ | Player | Player virtual key balance queries. |

---

## `/slate` (`/sla`) Admin Commands

### General Admin

| Command | Permission | Notes |
|---|---|---|
| `/sla help [page]` | `slate.admin.help` | Lists every `/slate` command the sender has the permission for, read from the registered commands, 8 per page. |
| `/sla version` | `slate.admin.version` | Shows plugin version. |
| `/sla health` | `slate.admin.health` | Shows basic runtime health summary. |
| `/sla reload` | `slate.admin.reload` | Reloads `config.yml`, the locale files and the crate files, and clears the probability cache. When the reload upgrades `config.yml` or a crate file of an older layout, it first copies `config.yml` and the crates folder to `plugins/Slate/backups/before-config-<time>` and a SQLite database to `backups/manual-before-config-<time>.db`, and the console names each copy. When `config.yml` does not load or has an error, its settings in effect stay and the reply names the error. The `database` settings take effect only when the server restarts: when a reload reads a `database` value that differs from the one Slate started with, the reply names the changed keys. |

### Key Administration

| Command | Permission | Flags | Notes |
|---|---|---|---|
| `/sla key give <player> <crate> <amount> [flags]` | `slate.admin.key.give` | `--virtual`, `--physical`, `--silent`, `--transaction <id>`, `--reason "<text>"` | Default mode is virtual unless `--physical` is present. `<player>` is an online player, a cached name or a UUID; a give also looks up a name the server has not cached. The player is told what arrived unless `--silent` is present. Physical keys that do not fit in the inventory are dropped at the player's feet, or credited as virtual keys when `keys.inventory-full` in `config.yml` is `virtual`. A physical give to an offline player, or whose key item plugin is still loading its items, is queued and given when the player is online and that plugin has loaded them. A physical give whose key item cannot be built for another reason gives and queues nothing and says why. With `--transaction`, a repeat of the same transaction id, player and crate gives nothing. |
| `/sla key give-all <crate> <amount> [flags]` | `slate.admin.key.give-all` | `--virtual`, `--physical`, `--silent`, `--transaction <id>`, `--reason "<text>"` | Gives the keys to every player online when the command runs, as `key give` gives them to one player, in batches of 100 players. Each batch is one database transaction, run off the server threads, and the physical keys of each player are put in the inventory on that player's own thread. With `--transaction`, each player is credited at most once for that transaction id and crate, so running the command again credits only the players who got none, also on another server sharing the database. The sender gets one summary: players given, queued, already given by the transaction, and failed. The console names the players who got no key, who can be given theirs with `key give`, and those whose give may have given some. |
| `/sla key take <player> <crate> <amount> [flags]` | `slate.admin.key.take` | `--virtual`, `--physical`, `--reason "<text>"` | Physical take requires target online. |
| `/sla key set <player> <crate> <amount> [flags]` | `slate.admin.key.set` | `--virtual`, `--reason "<text>"` | Physical `set` is explicitly unsupported. |
| `/sla key clear <player> [crate] [flags]` | `slate.admin.key.clear` | `--confirm`, `--reason "<text>"` | `--confirm` is required. Clears virtual keys. |
| `/sla key balance <player> [crate]` | `slate.admin.key.balance` | _(none)_ | Shows virtual key balances. |

### Store Deliveries

Run key gives from a store (Tebex, CraftingStore and others) by the buyer's UUID with the store's transaction id, so a give the store runs again, or runs while the buyer is offline or has never joined, credits exactly once:

```
slate key give <uuid> <crate> <amount> --transaction <transaction id>
```

Add `--physical` to give key items: a buyer who is offline gets them on the next join, once. Use the store's placeholders for the buyer's UUID and the transaction id. One purchase may give keys of several crates under one transaction id, and each crate is credited. When one purchase holds two packages that give keys of the same crate, give each its own id, such as the transaction id followed by the package, or the second is taken for a repeat.

### Anchor Administration

| Command | Permission | Notes |
|---|---|---|
| `/sla anchor set <crate>` | `slate.admin.anchor.set` | Player-only command; uses targeted block (range 6). |
| `/sla anchor remove` | `slate.admin.anchor.remove` | Player-only command; removes anchor at targeted block. |
| `/sla anchor list` | `slate.admin.anchor.list` | Lists configured anchors (truncated output). |
| `/sla anchor tp <crate>` | `slate.admin.anchor.tp` | Player-only command; teleports to the first stored anchor for the crate. When the anchor's world is not loaded, the reply says so, and it says the world has no folder on this server when no folder of that world exists in the world container. |
| `/sla anchor refresh` | `slate.admin.anchor.refresh` | Rebuilds the in-memory anchor cache from storage. |

Anchors are stored by world key. The anchors of a world that is not loaded, such as one that Multiverse loads after Slate, stay stored, and when the world loads their crates open and each anchor gets one hologram. A world counts as missing on a server only when it is not loaded and no folder of it exists in the world container: the Anchor Manager marks the anchors of a missing world, and the console counts them once after startup.

In the Anchor Manager, which `/sla editor` opens, a left click on an anchor teleports to it and a Shift-Right-click removes the anchor and its hologram, also when its world is not loaded. Anchors are stored by world key, so on a MySQL, MariaDB or PostgreSQL database that several servers share, every server on it shares the anchors, and the anchor of a world missing on this server may be in use on another server that has that world. A Shift-Right-click on such an anchor removes nothing at first: it says, through `messages.gui.anchor_manager.remove_confirm_shared`, that the removal removes the anchor for every server on the database, and a second Shift-Right-click on the same anchor within 10 seconds removes it. A server that shares the database keeps an anchor removed this way in effect until `/sla anchor refresh` or a restart.

An anchored block stays in place against explosions, pistons, fire, liquids, buckets, mobs, portals and the other changes of the world, so it keeps its anchor and hologram. A player with `slate.admin.anchor.set` or `slate.admin.anchor.remove` removes an anchor and its hologram by sneaking while breaking its block, in survival or in creative. A left click without sneaking breaks nothing, and opens the preview on a crate whose `left-click` is `open-preview`. The anchor stays when another plugin, such as a claim or region plugin, cancels the break. With `anchors.break-confirmation.enabled: true` in `config.yml`, the first break is refused, and a break of the same block that starts within `anchors.break-confirmation.window-seconds` removes the anchor, however long the block takes to mine. Other players cannot break an anchored block.

### Probability: Crate Commands

Aggregate access accepted by this namespace:
- `slate.admin.crate`
- `slate.admin.probability`

| Command | Direct Permission | Notes |
|---|---|---|
| `/sla crate chances <crate>` | `slate.crate.chances` | Shows mode/structure, configured values, effective chances, empty chance. |
| `/sla crate validate <crate>` | `slate.crate.validate` | Validates crate file and reports up to 10 errors. |
| `/sla crate simulate <crate> <rolls>` | `slate.crate.simulate` | Async simulation; capped to 250,000 rolls. |
| `/sla crate list` | `slate.crate.list` | Lists loaded crates for admins. |
| `/sla crate info <crate>` | `slate.crate.info` | Shows crate mode/structure and reward counts. |
| `/sla crate create <crate>` | `slate.crate.create` | Creates a minimal valid crate file and loads it. The id is 1 to 64 ASCII letters, digits, `_`, `-`, `.` or `+`, and starts with a letter or a digit. |
| `/sla crate clone <source> <target>` | `slate.crate.clone` | Writes the text of a crate file as a new crate file under a new id, beside it, and loads it. Refused when the text does not load. The new id follows the rules of `create`. |
| `/sla crate rename <old> <new>` | `slate.crate.rename` | Writes the crate file under the new id, deletes the old file once it is kept in `backups/crates`, and reloads both files. Refused when the text of the file does not load, as `clone` is. The new id follows the rules of `create`. Key items, virtual keys and anchors follow the crate id, so those of the old id stay with it and do not open the renamed crate; the reply warns of this. |
| `/sla crate delete <crate> --confirm` | `slate.crate.delete` | Deletes a crate file once it is kept in `backups/crates`, then removes the crate's anchors in the worlds loaded on this server from the database, with the holograms and displays Slate drew for them, and tells how many anchors it removed; `remove` alias also available. The crate's anchors in worlds not loaded on this server stay, and the reply names those worlds. Anchors are stored by world key, so servers sharing a MySQL, MariaDB or PostgreSQL database that have a world of the same key share its anchors, and keep the removed ones in effect until `/sla anchor refresh` or a restart. |
| `/sla crate get <crate> <path>` | `slate.crate.get` | Reads a YAML field by path from crate file, such as `max-pulls` or `key.item-id`. An old camelCase name, such as `maxPulls`, reads the setting under its kebab-case name. |
| `/sla crate set <crate> <path> <value>` | `slate.crate.set` | Writes a YAML field by path and reloads the crate. Refused when the crate would not load, or when its file changed on disk since Slate loaded it. An old camelCase name, such as `requiredKeys`, writes the setting under its kebab-case name, `required-keys`, and the reply names that path. A crate with `state: archived` takes no change from a command or the editor other than one to its `state`, so `/sla crate set <crate> state active` restores it, as a click on the editor's Status field does. |
| `/sla crate unset <crate> <path>` | `slate.crate.unset` | Removes a YAML field by path and reloads the crate, refused as `set` is. An old camelCase name removes the setting under its kebab-case name. On an archived crate only `state` can be removed, which makes the crate `active`. |
| `/sla crate addreward <crate> hand <reward> ...` | `slate.crate.addreward` | Adds current held item as a reward using serialized item data. |
| `/sla crate addreward <crate> inventory <prefix> ...` | `slate.crate.addreward` | Adds each non-empty inventory slot as separate rewards. |
| `/sla crate addreward <crate> item <reward> <minecraft-item>` | `slate.crate.addreward` | Parses item strings (including component syntax) into rewards. |

Every command that writes a crate file (`create`, `clone`, `rename`, `delete`, `set`, `unset`, `addreward`, and the reward and tier commands below) writes it off the server threads and replies once the write is done. The new text must load as a crate, or the file is left as it was and the reply tells why. `delete`, `clone` and `rename` refuse a crate file that is not saved as UTF-8. `set`, `unset`, `addreward` and the reward and tier commands start from the crate file as Slate last loaded it, and write nothing when the file changed on disk since: run `/sla reload` and the command again. When the file on disk does not load, the reload keeps the crate as it was and the command keeps refusing: fix the file by hand, or make the change in the editor and overwrite the file from its conflict menu. The file as it was is kept in `plugins/Slate/backups/crates`, the newest `backups.crate-versions` versions of each file. The editor writes crate files the same way, and when a file changed on disk after its edit started, it offers to reload the file from disk or to overwrite it.

#### Settings only `set` changes

The editor has no field for the settings below. Change them with `/sla crate set <crate> <path> <value>`, and remove one with `/sla crate unset <crate> <path>`, or edit the crate file and run `/sla reload`. The editor's Info tab, which a click on the crate at the top of the editor opens, shows the pity, seasonal window, selection and empty chance settings with the path of each, and its Preview tab names the path of each preview setting it shows.

| Setting | Paths | Values |
|---|---|---|
| Pity | `pity.enabled`, `pity.opens-required`, `pity.guaranteed-tier` | `true` or `false`, a number of opens, and a tier of the crate that has at least one reward. Pity needs `selection.structure: tiers`, and a crate with `pity.enabled: true` does not load without a `pity.guaranteed-tier`, so set the tier before you turn pity on. |
| Seasonal windows | `seasonal.windows` | A list of windows, each with a `starts` and an `ends` instant, with or without quotes: `/sla crate set gold seasonal.windows [{starts: 2026-12-01T00:00:00Z, ends: 2027-01-06T00:00:00Z}]`. Without quotes, a date, such as `2026-12-01`, and a time with no zone, such as `2026-12-01T18:30:00`, are read as UTC. A quoted ISO-8601 instant with an offset, such as `"2026-12-01T18:30:00+02:00"`, names any zone, and so does the same instant without quotes. In quotes, a value with no `Z` and no offset, such as `"2026-12-01"`, is no instant: a crate with `state: seasonal` does not load with it, and a crate in another state drops the window. A crate with `state: seasonal` opens only inside a window, and the editor's Status field offers `seasonal` only on a crate that has a window. |
| Selection mode and structure | `selection.mode`, `selection.structure` | `weighted` or `percent`, and `flat` or `tiers`. A tiered crate is weighted. |
| Empty chance | `selection.allow-empty`, `selection.empty-weight` | `true` or `false`, and the weight of no reward, 0 or more. On a weighted flat crate with `allow-empty: true`, `empty-weight` is the weight of drawing no reward, beside the weights of the rewards. On a percent crate with `allow-empty: true`, the chance the rewards leave below 100 is the chance of no reward. A tiered crate takes no empty chance. |
| Preview menu | `preview.enabled`, `preview.rows`, `preview.content-slots`, `preview.show-chances`, `preview.show-tiers`, `preview.border-material`, `preview.nav-prev-slot`, `preview.nav-next-slot`, `preview.nav-close-slot`, `preview.info-slot` | As the bundled crate files write them. |
| Reward broadcast message | `prizes.<reward>.broadcast-message` | The MiniMessage text sent to every player and the console, after `broadcast-prefix`, when a player wins the reward while its `broadcast` is `true`, which the reward editor's Broadcast field turns on and off. It takes the placeholders a reward message takes. |
| Reward currency grants | `prizes.<reward>.grants` | A list of grants, each `type: currency` with an `amount` of money: `/sla crate set gold prizes.coins.grants [{type: currency, amount: 250.50}]`. The reward editor shows the grants of a reward and keeps them when it saves the reward. |

### Probability: Reward Commands

Aggregate access accepted by this namespace:
- `slate.admin.reward`
- `slate.admin.probability`

| Command | Direct Permission | Notes |
|---|---|---|
| `/sla reward weight <crate> <reward> <weight>` | `slate.reward.weight` | Weighted mode only; clears `chance` field for reward. |
| `/sla reward chance <crate> <reward> <chance>` | `slate.reward.chance` | Flat percent mode only; writes the `chance` with no `weight`. Without `selection.allow-empty: true` the chances of the crate must total 100, so a change that leaves another total is not written, by this command or by the reward editor, which edits one reward at a time: change the chances in the crate file and run `/sla reload`. With `allow-empty: true` the chances may total less than 100, and the rest is the chance of no reward. |
| `/sla reward tier <crate> <reward> <tier>` | `slate.reward.tier` | Tiered structure only; tier must exist in crate. |

The reward commands and the Save button of the reward editor write only the settings they change. The other settings of each reward, such as its currency `grants`, and its comments stay as they are written in the file, and so do the rewards left unchanged. A reward of a percent crate is written with its `chance` and no `weight`, and one of a weighted crate with its `weight` and no `chance`.

### Probability: Tier Commands

Aggregate access accepted by this namespace:
- `slate.admin.probability`

| Command | Direct Permission | Notes |
|---|---|---|
| `/sla tier list <crate>` | `slate.tier.list` | Lists tier ids and weights. |
| `/sla tier create <crate> <tier>` | `slate.tier.create` | Creates tier with default `name=tier`, `weight=1`. |
| `/sla tier delete <crate> <tier>` | `slate.tier.delete` | Fails if any rewards still reference tier. |
| `/sla tier rename <crate> <old-tier> <new-tier>` | `slate.tier.rename` | Renames tier and rewrites reward tier references, and `pity.guaranteed-tier` when it names the tier. |
| `/sla tier weight <crate> <tier> <weight>` | `slate.tier.weight` | Updates tier weight. |
| `/sla tier info <crate> <tier>` | `slate.tier.info` | Shows name, weight, computed tier chance, reward count. |
| `/sla tier rewards <crate> <tier>` | `slate.tier.rewards` | Shows rewards in tier with local/effective chance. |

### Debug

| Command | Permission | Notes |
|---|---|---|
| `/sla debug helditem` | `slate.admin.debug.item` | Prints held item type, display, lore, model data, and PDC keys. |
| `/sla debug key` | `slate.admin.debug.item` | Prints held-item physical key diagnostics (PDC, model data, strict match, recognized crate). |
| `/sla debug crate [crate]` | `slate.admin.debug.crate` | Lists loaded crate diagnostics or details for one crate. |
| `/sla debug player` | `slate.admin.debug.player` | Prints current player identity, location, health, and key player permissions. |
| `/sla debug eligibility <crate>` | `slate.admin.debug.eligibility` | Checks current player's open permission, world, keys, opens, pity, and cooldown for a crate. |
| `/sla debug placeholder <crate> [reward]` | `slate.admin.debug.placeholder` | Dumps computed probability placeholder values. |
| `/sla debug database` | `slate.admin.debug.database` | Shows the database type, pool size and timeout Slate started with, which the running database uses. A reload does not change them. |
| `/sla debug storage` | `slate.admin.debug.database` | Shows the database, whether storage is open, the connections of each pool in use and idle, the threads waiting for one and the pool's maximum, and the JDBC driver name and version. Shows no host, user, password or file path. |
| `/sla debug scheduler` | `slate.admin.debug.scheduler` | Shows detected scheduler platform and dispatcher. |
| `/sla debug integrations` | `slate.admin.debug.integrations` | Shows the item resolution probes and whether a Vault economy is found (`economy[vault=ready]` or `economy[vault=none]`), then one line per integration: the Vault economy, WorldGuard, PlaceholderAPI and each custom item plugin. A line reads `<plugin> on`, or names the state with the reason and how to fix it, such as Vault with no economy plugin registered. |
| `/sla debug metrics` | `slate.admin.debug.integrations` | Shows `metrics.enabled` as Slate read it at startup, then whether bStats runs, the FastStats SDK name and version with whether FastStats submits metrics and Slate's charts, and whether FastStats error tracking is on. Shows no token or server id. |
| `/sla debug dump` | `slate.admin.debug.dump` | Writes a support file to `plugins/Slate/diagnostics` and replies with its path. See [Support File](#support-file-sla-debug-dump). |
| `/sla debug toggle` | `slate.admin.debug.toggle` | Turns debug mode on or off in memory. A reload keeps it, unless the `debug` value in `config.yml` differs from the one the load before it read; then it is set to that value, as it is at startup. |

### Support File (`/sla debug dump`)

`/sla debug dump` writes the file to attach to a bug report, `plugins/Slate/diagnostics/diagnostics-<yyyy-MM-dd-HH-mm-ss>.txt`, and replies with its path. The folder keeps the newest 10 files and deletes older ones. The file holds, in this order:

- `Server`: Slate's version, the server name and Minecraft version, the Java version and the scheduler (`Paper` or `Folia`).
- `Platform`: the platform Slate detected (`Paper`, `Purpur` or `Folia`) and the server's full version with its build.
- `Plugins`: each installed plugin with its version, `(disabled)` after one that is not enabled.
- `Storage`: the lines of `/sla debug storage`.
- `Settings`: `Waiting for a restart`, with the `database` keys of `config.yml` whose value differs from the one Slate started with, or `none`.
- `Integrations`: one line per integration, as `/sla debug integrations` lists them.
- `Metrics`: the lines of `/sla debug metrics`.
- `Crates`: the number of loaded crates.
- `config.yml`, every crate file and every `.yml` file of `locales`, leaving out a file or folder whose name starts with a dot as the crate loader does, with passwords, tokens, keys, connection URLs, host names, IP addresses, UUIDs, email addresses and file paths hidden.
- `Recent log`: the last 200 messages Slate logged since it was enabled, with the stack trace of each error, hidden the same way.

A section longer than 64 lines is cut, with a line that counts the lines left out. The hiding is no proof that nothing personal is left: a player name in a log line stays. Read the file before you share it.

### Maintenance And Utility Commands

| Command | Permission | Status |
|---|---|---|
| `/sla pity get <player> <crate>` | `slate.admin.pity` | Reads stored pity count for target player/crate. |
| `/sla pity reset <player> <crate>` | `slate.admin.pity` | Resets pity count to 0 for target player/crate. |
| `/sla backup` | `slate.admin.backup` | Copies the running SQLite database to `plugins/Slate/backups/manual-admin-<time>.db` and keeps the newest 10 of those copies. On MySQL, MariaDB and PostgreSQL it names the database server's own tools instead. |
| `/sla restore <backupFile>` | `slate.admin.restore` | Restores the SQLite database from a `manual-`, `data-` or `slate-<seconds>.db.bak` file in `plugins/Slate/backups` while the server runs, first copying the database as it is to `manual-pre-restore-<time>.db`. Database writes wait until it ends. Any other path is refused. The copies Slate takes on its own before a start upgrades the database layout (`data-<version>-<time>.db`), and before a start or `/sla reload` upgrades `config.yml` or a crate file (`manual-before-config-<time>.db`), are among these files, and the console names the command that restores each. On MySQL, MariaDB and PostgreSQL it names the database server's own tools instead. |
| `/sla audit [limit] [--player <name\|uuid>] [--crate <id>] [--state <state>[,<state>...]] [--since <time>] [--until <time>] [--page <n>]` | `slate.admin.audit` | Lists the receipts of openings newest first, `limit` a page (default 10, at most 100), with the time opened in server time, the receipt id, the player, the crate, the keys debited, the state and the reward, under a header with how many match, how many keys they took and did not refund, and how many keys the matching openings whose outcome is not known (`created` and `unknown`) debited. The options filter by player (the UUID of an online or cached player of that name, otherwise the name the receipt records), crate, state (`created`, `key_consumed`, `charging`, `prize_selected`, `delivered`, `failed`, `recoverable`, `refunding`, `unknown`) and time opened, and pick the page. A time is a duration before now (`30m`, `12h`, `7d`, `2w`, `1d12h`), a date (`2026-12-01`, which `--until` includes), a date and time in server time (`2026-12-01T18:30`) or an instant (`2026-12-01T18:30:00Z`). With no option other than `--until`, page 1 then lists the openings, claims and key gives for staff to check by hand, up to `limit` (default 20) of each: those whose outcome is not known, unfinished openings from before Slate 0.8.0, which startup recovery never ends, openings and claims of any server left unfinished for over an hour, with the server id, and queued physical key gives whose delivery has been unfinished for over an hour, whose keys may have arrived. With `--player` and no `--state`, it also lists the player's key gives on the same page, newest first, matching `--crate`, `--since` and `--until`: the time, the amount, the key type, the crate, the source (`command`, `store`, `give-all`, `offline-delivery`, `editor` or `api`, or the name a newer Slate sharing the database stored), the store transaction id, the server, and where the keys went (placed in the inventory, dropped at the world and block, credited as virtual keys, or queued until the player is online); the page count is that of whichever list is longer. In chat, a receipt id runs `/slate audit <id>` when clicked, and `[Previous]` and `[Next]` run the page before or after. |
| `/sla audit <id>` | `slate.admin.audit` | Shows one receipt in full: the player and UUID, the crate, the key type, the server, the open and last change times, the keys debited, the amount charged, the pity count before and after, the limits, the reward, its chance, the roll and its seed, the selector version, the crate file hash, the error, each delivery step with its status, and the receipt's history. `id` may be the start of a receipt id, such as the 8 characters a list row shows; when several receipts start with it, the newest 10 are listed. |

---

## `/crates` Player Commands

Base access for `/crates` is guarded by `slate.player.menu`.

Every `slate.player.*` node defaults to every player, so a server without a permission plugin gives each player the commands below. `slate.preview.<crate>` and `slate.open.<crate>` are not registered with the server: Slate grants each one unless a permission plugin sets it, and refuses it when it is set to false. A `default` written for one of these nodes in Bukkit's `permissions.yml` is not read: to refuse a node without a permission plugin, list it as a `false` child of a `permissions.yml` node that the player holds. Every admin node defaults to operators only.

| Command | Permission | Additional Permission Rule | Notes |
|---|---|---|---|
| `/crates` | `slate.player.menu` | _(none)_ | Prints usage hint. |
| `/crates menu` | `slate.player.menu` | _(none)_ | Opens the crate menu GUI. |
| `/crates list` | `slate.player.list` | _(none)_ | Lists loaded crate ids. |
| `/crates preview <crate>` | `slate.player.preview` | `slate.preview.<crate>` not set to false (see above) | Opens configured preview GUI (falls back to text preview when GUI preview is disabled). |
| `/crates open <crate> [amount]` | `slate.player.open` | `slate.open.<crate>` not set to false (see above) | Opens crate (bulk amount capped by config). |
| `/crates claim` | `slate.player.claim` | _(none)_ | Attempts to deliver pending rewards. One claim runs per player at a time. |
| `/crates locate` | `slate.player.locate` | _(none)_ | Shows nearest anchor in current world. |
| `/crates history [crate]` | `slate.player.history` | _(none)_ | Shows recent crate open history (optionally filtered by crate). |
| `/crates pity [crate]` | `slate.player.pity` | _(none)_ | Shows current pity counter(s) for player. |

---

## `/keys` Player Commands

| Command | Permission | Notes |
|---|---|---|
| `/keys` | `slate.player.keys` | Shows total virtual keys and per-crate breakdown. |
| `/keys <crate>` | `slate.player.keys` | Shows virtual keys for a single crate. |

---

## Flag Reference

Flags are currently parsed only for `/sla key ...` commands.

| Flag | Applies To | Behavior |
|---|---|---|
| `--virtual` | `key give/take/set` | Forces virtual mode. |
| `--physical` | `key give/take` | Forces physical mode. A take needs the target online; a give to an offline target is queued until the target joins. |
| `--silent` | `key give` | The player is not told that keys arrived. |
| `--confirm` | `key clear` | Required safety flag; command fails without it. |
| `--transaction <id>` | `key give` | The store's transaction id, 1 to 128 characters with no spaces. The give credits once per transaction id, player and crate, also when the store runs the command again or another server sharing the database runs it. |
| `--reason "<text>"` | `key give/take/set/clear` | Optional reason text appended to response output. |

### Flag Parsing Notes

| Rule | Detail |
|---|---|
| Token parsing | Flags are split on whitespace. |
| Reason parsing | `--reason` captures remaining substring after marker and trims quotes. |
| Transaction parsing | `--transaction` takes the next word. Put it before `--reason`, which captures the rest of the command. |
| Mode conflict | Passing both `--physical` and explicit `--virtual` is rejected. |
| Default mode | `key give/take/set` defaults to virtual when `--physical` is absent. |

---

## Permission Catalog

This is the current permission key set defined in `SlatePermissions`.

| Permission |
|---|
| `slate.player.menu` |
| `slate.player.list` |
| `slate.player.preview` |
| `slate.player.open` |
| `slate.player.claim` |
| `slate.player.locate` |
| `slate.player.history` |
| `slate.player.pity` |
| `slate.player.keys` |
| `slate.animation.skip` |
| `slate.preview.<crate>` _(prefix rule)_ |
| `slate.open.<crate>` _(prefix rule)_ |
| `slate.admin.help` |
| `slate.admin.version` |
| `slate.admin.health` |
| `slate.admin.reload` |
| `slate.admin.audit` |
| `slate.admin.key.give` |
| `slate.admin.key.give-all` |
| `slate.admin.key.take` |
| `slate.admin.key.set` |
| `slate.admin.key.clear` |
| `slate.admin.key.balance` |
| `slate.admin.anchor.set` |
| `slate.admin.anchor.remove` |
| `slate.admin.anchor.list` |
| `slate.admin.anchor.tp` |
| `slate.admin.anchor.refresh` |
| `slate.admin.debug.item` |
| `slate.admin.debug.crate` |
| `slate.admin.debug.player` |
| `slate.admin.debug.eligibility` |
| `slate.admin.debug.placeholder` |
| `slate.admin.debug.database` |
| `slate.admin.debug.scheduler` |
| `slate.admin.debug.integrations` |
| `slate.admin.debug.dump` |
| `slate.admin.debug.toggle` |
| `slate.admin.crate` |
| `slate.admin.reward` |
| `slate.crate.chances` |
| `slate.crate.validate` |
| `slate.crate.simulate` |
| `slate.crate.list` |
| `slate.crate.info` |
| `slate.crate.create` |
| `slate.crate.clone` |
| `slate.crate.rename` |
| `slate.crate.delete` |
| `slate.crate.get` |
| `slate.crate.set` |
| `slate.crate.unset` |
| `slate.crate.addreward` |
| `slate.reward.weight` |
| `slate.reward.chance` |
| `slate.reward.tier` |
| `slate.tier.list` |
| `slate.tier.create` |
| `slate.tier.delete` |
| `slate.tier.rename` |
| `slate.tier.weight` |
| `slate.tier.info` |
| `slate.tier.rewards` |
| `slate.admin.probability` |
| `slate.admin.pity` |
| `slate.admin.backup` |
| `slate.admin.restore` |

