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

### Removed

- Ledger economy support and the `currency.ledger.enabled` setting.
- The internal Slate currency, with its player and admin commands and its currency manager menu. Existing internal currency balances stay in the database but are no longer read.
- The `slate` currency provider.
- Redis cluster coordination and the `cluster.redis` config section.
- The `/sla session` and `/sla migrate` commands and the `slate.admin.session` and `slate.admin.migrate` permissions.

### Fixed

- Opening a crate with a held key no longer places the key item or uses the clicked block.
- The debug command reads held item tags by their stored type.
