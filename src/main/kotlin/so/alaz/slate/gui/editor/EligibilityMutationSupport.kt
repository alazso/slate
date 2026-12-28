package so.alaz.slate.gui.editor

import so.alaz.slate.gui.GuiClickContext

/**
 * Mutations for the crate "Eligibility" tab: permissions, region allow and deny lists, and the WorldGuard toggle.
 *
 * Stored under `requirements:` in the crate YAML.
 */
internal object EligibilityMutationSupport {

    /** A permission list of the crate's requirements, with the key of the question that sets it. */
    enum class PermissionScope(val yamlKey: String, val questionKey: String) {
        OPEN("open", "messages.gui.ask.eligibility.permissions_open"),
        PREVIEW("preview", "messages.gui.ask.eligibility.permissions_preview"),
        LIST("list", "messages.gui.ask.eligibility.permissions_list"),
    }

    /** A region list of the crate's requirements, with the key of the question that sets it. */
    enum class RegionScope(val yamlKey: String, val questionKey: String) {
        ALLOW("allow", "messages.gui.ask.eligibility.regions_allow"),
        DENY("deny", "messages.gui.ask.eligibility.regions_deny"),
    }

    suspend fun promptSetPermissions(context: GuiClickContext, crateId: String, scope: PermissionScope): Boolean {
        val current = EditorCrateAccess.findCrate(crateId)?.requirements?.permissions
        val shown = when (scope) {
            PermissionScope.OPEN -> current?.open
            PermissionScope.PREVIEW -> current?.preview
            PermissionScope.LIST -> current?.list
        }
        val raw = EditorPromptSupport.prompt(
            context,
            scope.questionKey,
            initial = shown?.joinToString(", ").orEmpty(),
        ) ?: return false
        val perms = raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        return EditorMutationSupport.applyMutation(
            context.player,
            crateId,
            successHotbarKey = "messages.gui.editor.eligibility.permissions_updated",
            successPlaceholders = mapOf("scope" to scope.name.lowercase(), "permissions" to perms.joinToString().ifBlank { "none" }),
        ) { _, yaml ->
            val path = "requirements.permissions.${scope.yamlKey}"
            if (perms.isEmpty()) yaml.set(path, null) else yaml.set(path, perms)
            EditorMutationSupport.MutationDecision.Apply
        }
    }

    suspend fun promptSetRegions(context: GuiClickContext, crateId: String, scope: RegionScope): Boolean {
        val current = EditorCrateAccess.findCrate(crateId)?.requirements?.regions
        val shown = when (scope) {
            RegionScope.ALLOW -> current?.allow
            RegionScope.DENY -> current?.deny
        }
        val raw = EditorPromptSupport.prompt(
            context,
            scope.questionKey,
            initial = shown?.joinToString(", ").orEmpty(),
        ) ?: return false
        val regions = raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        return EditorMutationSupport.applyMutation(
            context.player,
            crateId,
            successHotbarKey = "messages.gui.editor.eligibility.regions_updated",
            successPlaceholders = mapOf("scope" to scope.name.lowercase(), "regions" to regions.joinToString().ifBlank { "none" }),
        ) { _, yaml ->
            val path = "requirements.regions.${scope.yamlKey}"
            if (regions.isEmpty()) yaml.set(path, null) else yaml.set(path, regions)
            EditorMutationSupport.MutationDecision.Apply
        }
    }

    suspend fun toggleRequireWorldGuard(context: GuiClickContext, crateId: String): Boolean {
        val crate = EditorCrateAccess.findCrate(crateId) ?: return false
        val current = crate.requirements.regions.requireWorldGuard
        val next = !current
        return EditorMutationSupport.applyMutation(
            context.player,
            crateId,
            successHotbarKey = "messages.gui.editor.eligibility.worldguard_toggled",
            successPlaceholders = mapOf("state" to if (next) "ON" else "OFF"),
        ) { _, yaml ->
            yaml.set("requirements.regions.require-worldguard", next)
            EditorMutationSupport.MutationDecision.Apply
        }
    }
}
