package so.alaz.slate.command

import io.papermc.paper.command.brigadier.CommandSourceStack
import java.util.function.Predicate
import org.bukkit.permissions.Permissible
import so.alaz.taffy.platform.CommandHelpers

object SlatePermissions {
    const val PLAYER_MENU = "slate.player.menu"
    const val PLAYER_LIST = "slate.player.list"
    const val PLAYER_PREVIEW = "slate.player.preview"
    const val PLAYER_OPEN = "slate.player.open"
    const val PLAYER_CLAIM = "slate.player.claim"
    const val PLAYER_LOCATE = "slate.player.locate"
    const val PLAYER_HISTORY = "slate.player.history"
    const val PLAYER_PITY = "slate.player.pity"
    const val PLAYER_KEYS = "slate.player.keys"
    const val ANIMATION_SKIP = "slate.animation.skip"

    const val PREVIEW_CRATE_PREFIX = "slate.preview."
    const val OPEN_CRATE_PREFIX = "slate.open."

    const val ADMIN_HELP = "slate.admin.help"
    const val ADMIN_VERSION = "slate.admin.version"
    const val ADMIN_HEALTH = "slate.admin.health"
    const val ADMIN_RELOAD = "slate.admin.reload"
    const val ADMIN_AUDIT = "slate.admin.audit"

    const val ADMIN_KEY_GIVE = "slate.admin.key.give"
    const val ADMIN_KEY_GIVE_ALL = "slate.admin.key.give-all"
    const val ADMIN_KEY_TAKE = "slate.admin.key.take"
    const val ADMIN_KEY_SET = "slate.admin.key.set"
    const val ADMIN_KEY_CLEAR = "slate.admin.key.clear"
    const val ADMIN_KEY_BALANCE = "slate.admin.key.balance"

    const val ADMIN_ANCHOR_SET = "slate.admin.anchor.set"
    const val ADMIN_ANCHOR_REMOVE = "slate.admin.anchor.remove"
    const val ADMIN_ANCHOR_LIST = "slate.admin.anchor.list"
    const val ADMIN_ANCHOR_TP = "slate.admin.anchor.tp"
    const val ADMIN_ANCHOR_REFRESH = "slate.admin.anchor.refresh"

    const val ADMIN_DEBUG_ITEM = "slate.admin.debug.item"
    const val ADMIN_DEBUG_CRATE = "slate.admin.debug.crate"
    const val ADMIN_DEBUG_PLAYER = "slate.admin.debug.player"
    const val ADMIN_DEBUG_ELIGIBILITY = "slate.admin.debug.eligibility"
    const val ADMIN_DEBUG_PLACEHOLDER = "slate.admin.debug.placeholder"
    const val ADMIN_DEBUG_DATABASE = "slate.admin.debug.database"
    const val ADMIN_DEBUG_SCHEDULER = "slate.admin.debug.scheduler"
    const val ADMIN_DEBUG_INTEGRATIONS = "slate.admin.debug.integrations"
    const val ADMIN_DEBUG_DUMP = "slate.admin.debug.dump"
    const val ADMIN_DEBUG_TOGGLE = "slate.admin.debug.toggle"

    const val ADMIN_CRATE = "slate.admin.crate"
    const val ADMIN_REWARD = "slate.admin.reward"
    const val CRATE_CHANCES = "slate.crate.chances"
    const val CRATE_VALIDATE = "slate.crate.validate"
    const val CRATE_SIMULATE = "slate.crate.simulate"
    const val CRATE_LIST = "slate.crate.list"
    const val CRATE_INFO = "slate.crate.info"
    const val CRATE_CREATE = "slate.crate.create"
    const val CRATE_CLONE = "slate.crate.clone"
    const val CRATE_RENAME = "slate.crate.rename"
    const val CRATE_DELETE = "slate.crate.delete"
    const val CRATE_GET = "slate.crate.get"
    const val CRATE_SET = "slate.crate.set"
    const val CRATE_UNSET = "slate.crate.unset"
    const val CRATE_ADD_REWARD = "slate.crate.addreward"
    const val CRATE_EDITOR = "slate.crate.editor"
    const val REWARD_WEIGHT = "slate.reward.weight"
    const val REWARD_CHANCE = "slate.reward.chance"
    const val REWARD_TIER = "slate.reward.tier"
    const val TIER_LIST = "slate.tier.list"
    const val TIER_CREATE = "slate.tier.create"
    const val TIER_DELETE = "slate.tier.delete"
    const val TIER_RENAME = "slate.tier.rename"
    const val TIER_WEIGHT = "slate.tier.weight"
    const val TIER_INFO = "slate.tier.info"
    const val TIER_REWARDS = "slate.tier.rewards"
    const val ADMIN_PROBABILITY = "slate.admin.probability"
    const val ADMIN_PITY = "slate.admin.pity"
    const val ADMIN_BACKUP = "slate.admin.backup"
    const val ADMIN_RESTORE = "slate.admin.restore"

    /**
     * The requirement of a command node that passes when the sender holds any of [nodes], each tested through
     * [CommandHelpers.permission].
     */
    fun anyOf(vararg nodes: String): Predicate<CommandSourceStack> {
        require(nodes.isNotEmpty()) { "anyOf needs at least one permission node" }
        return nodes.map(CommandHelpers::permission).reduce { either, other -> either.or(other) }
    }

    /** Whether [permissible] may open the crate [crateId]: see [holdsCrateNode] for `slate.open.<crate>`. */
    fun mayOpenCrate(permissible: Permissible, crateId: String): Boolean =
        holdsCrateNode(permissible, OPEN_CRATE_PREFIX + crateId)

    /** Whether [permissible] may preview the crate [crateId]: see [holdsCrateNode] for `slate.preview.<crate>`. */
    fun mayPreviewCrate(permissible: Permissible, crateId: String): Boolean =
        holdsCrateNode(permissible, PREVIEW_CRATE_PREFIX + crateId)

    /**
     * Whether [permissible] holds the per-crate [node]. Per-crate nodes are not registered with the server, where an
     * unregistered node defaults to operators only, so a node that no permission plugin or attachment sets for
     * [permissible] is granted, and a node set to false is refused. Reads the permissions of [permissible], so call on
     * the thread that owns it.
     */
    private fun holdsCrateNode(permissible: Permissible, node: String): Boolean =
        !permissible.isPermissionSet(node) || permissible.hasPermission(node)
}
