package so.alaz.slate.gui.editor

import org.bukkit.Material
import org.bukkit.inventory.ItemStack
import so.alaz.slate.command.sub.CommandMessages
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.gui.GuiClickContext
import so.alaz.slate.gui.GuiText
import so.alaz.slate.gui.GuiTitle
import so.alaz.slate.gui.SlateGui
import so.alaz.slate.gui.StaticSlot
import so.alaz.slate.message.OwnerText
import so.alaz.slate.message.SlateText

class KeyEditorGui(
    private val crate: CrateDefinition,
) : SlateGui(GuiTitle.template("Key: <crate>", mapOf("crate" to crate.id)), 5) {
    internal val draft = KeyEditorDraft.fromCrate(crate)
    private var dirty = false

    override suspend fun onBeforeOpen(player: org.bukkit.entity.Player) {
        slot(13, StaticSlot(buildPreviewItem(player)))
        slot(4, StaticSlot(buildStateCard()))

        slot(19, EditorTileFactory.actionTile(Material.NAME_TAG, "<yellow>Edit Name</yellow>", "<gray><name></gray>", mapOf("name" to OwnerText(draft.name))) {
            val value = EditorPromptSupport.prompt(it, "messages.gui.ask.key.name", initial = draft.name)
            if (value != null) {
                draft.name = value
                dirty = true
            }
        })
        slot(20, EditorTileFactory.actionTile(Material.BOOK, "<yellow>Edit Lore</yellow>", "<gray>Use | to split lines</gray>") {
            val lines = EditorPromptSupport.promptLines(it, "messages.gui.ask.key.lore", draft.lore)
            if (lines != null) {
                draft.lore = lines
                dirty = true
            }
        })
        slot(21, EditorTileFactory.actionTile(Material.IRON_INGOT, "<yellow>Edit Material</yellow>", "<gray>${draft.material.name}</gray>") {
            val value = EditorPromptSupport.prompt(it, "messages.gui.ask.key.material", initial = draft.material.name) { text ->
                if (KeyEditorInputParser.parseMaterial(text) != null) {
                    null
                } else {
                    EditorPromptSupport.reason("messages.gui.ask.key.material_invalid", mapOf("value" to text))
                }
            }
            val material = value?.let(KeyEditorInputParser::parseMaterial)
            if (material != null) {
                draft.material = material
                dirty = true
            }
        })
        slot(22, EditorTileFactory.actionTile(Material.GLOWSTONE_DUST, "<yellow>Toggle Glowing</yellow>", "<gray>${draft.glowing}</gray>") {
            draft.glowing = !draft.glowing
            dirty = true
        })
        val (providerDetailsKey, providerDetailsValues) = draft.providerDetails()
        val providerTile = EditorTileFactory.actionTile(
            Material.COMPASS,
            "<yellow>Cycle Provider</yellow>",
            "<gray>${draft.provider.providerId}</gray>",
            details = GuiText.lore(providerDetailsKey, providerDetailsValues),
        ) {
            draft.provider = KeyEditorDraft.nextProvider(draft.provider)
            dirty = true
        }
        slot(23, providerTile)
        slot(24, EditorTileFactory.actionTile(Material.PAPER, "<yellow>Edit Provider Item Id</yellow>", "<gray>${draft.providerItemId ?: "none"}</gray>") {
            val value = EditorPromptSupport.prompt(it, "messages.gui.ask.key.item_id", initial = draft.providerItemId.orEmpty())
            if (value != null) {
                draft.providerItemId = value.ifBlank { null }
                dirty = true
            }
        })
        slot(25, EditorTileFactory.actionTile(Material.REPEATER, "<yellow>Edit Custom Model Data</yellow>", "<gray>${draft.customModelData.ifEmpty { listOf("none") }.joinToString(", ")}</gray>") {
            val parsed = EditorPromptSupport.promptValue(
                it,
                "messages.gui.ask.key.custom_model_data",
                "messages.gui.ask.key.custom_model_data_invalid",
                initial = draft.customModelData.joinToString(", "),
                parse = KeyEditorInputParser::parseCustomModelData,
            )
            if (parsed != null) {
                draft.customModelData = parsed
                dirty = true
            }
        })
        slot(28, EditorTileFactory.actionTile(Material.ITEM_FRAME, "<yellow>Edit Custom Item Model</yellow>", "<gray>${draft.customItemId ?: "none"}</gray>") {
            val value = EditorPromptSupport.prompt(it, "messages.gui.ask.key.item_model", initial = draft.customItemId.orEmpty())
            if (value != null) {
                draft.customItemId = value.ifBlank { null }
                dirty = true
            }
        })
        slot(30, EditorTileFactory.actionTile(Material.LIME_DYE, "<green>Save Key Changes</green>", "<gray>Writes key.* YAML fields</gray>") {
            saveDraft(it)
        })

        val refresh = ItemStack(Material.CLOCK)
        refresh.editMeta { meta -> meta.displayName(SlateText.code("<aqua>Refresh Preview</aqua>")) }
        slot(31, StaticSlot(refresh))

        val back = ItemStack(Material.ARROW)
        back.editMeta { meta -> meta.displayName(SlateText.code("<gray>Back</gray>")) }
        slot(39, StaticSlot(back) { context -> EditorNavigationSupport.openGui(context, CrateEditorGui(crate)) })
        val close = ItemStack(Material.BARRIER)
        close.editMeta { meta -> meta.displayName(SlateText.code("<red>Close</red>")) }
        slot(40, StaticSlot(close) { it.session.closeRequested = true })
        fillEmptySlots { EditorBackgroundSupport.fillerSlot() }
    }

    private suspend fun buildPreviewItem(player: org.bukkit.entity.Player): ItemStack {
        val preview = KeyEditorPreviewResolver.buildPreview(draft, player)
        preview.editMeta { meta ->
            val lore = (meta.lore()?.toMutableList() ?: mutableListOf())
            lore += SlateText.code("<dark_gray>--- Live Preview ---</dark_gray>")
            lore += SlateText.code("<gray>Admin context: <white><player></white></gray>", mapOf("player" to player.name))
            lore += SlateText.code("<gray>Provider: <white>${draft.provider.providerId}</white></gray>")
            lore += SlateText.code("<gray>Material: <white>${draft.material.name}</white></gray>")
            meta.lore(lore)
        }
        return preview
    }

    private fun buildStateCard(): ItemStack {
        val card = ItemStack(Material.WRITABLE_BOOK)
        card.editMeta { meta ->
            meta.displayName(SlateText.code("<gold>Key Editor State</gold>"))
            meta.lore(
                listOf(
                    "<gray>Dirty: <white>$dirty</white></gray>",
                    "<gray>Provider: <white>${draft.provider.providerId}</white></gray>",
                    "<gray>Material: <white>${draft.material.name}</white></gray>",
                ).map { SlateText.code(it) },
            )
        }
        return card
    }

    private suspend fun saveDraft(context: GuiClickContext) {
        val loaded = EditorCrateAccess.edit(crate.id, crate)
        if (loaded == null) {
            CommandMessages.raw(context.player, "<red>Crate file for '{crate}' is missing.</red>", mapOf("crate" to crate.id), withPrefix = true)
            return
        }
        val mutability = EditorCrateAccess.mutability(loaded.crate)
        if (!mutability.allowed) {
            CommandMessages.raw(context.player, "<red>{warning}</red>", mapOf("warning" to (mutability.warning ?: "This crate cannot be edited.")), withPrefix = true)
            return
        }
        if (!dirty) {
            CommandMessages.raw(context.player, "<gray>No key changes to save.</gray>", withPrefix = true)
            return
        }

        draft.writeToYaml(loaded.yaml)
        if (!EditorCrateAccess.save(context.player, loaded) { KeyEditorGui(it) }) return
        val refreshed = EditorCrateAccess.findCrate(crate.id)
        if (refreshed != null) {
            dirty = false
            EditorNavigationSupport.openGui(context, KeyEditorGui(refreshed))
            CommandMessages.raw(context.player, "<green>Saved key settings for '{crate}'.</green>", mapOf("crate" to crate.id), withPrefix = true)
        } else {
            CommandMessages.raw(context.player, "<red>Saved, but crate could not be reloaded into runtime.</red>", withPrefix = true)
        }
    }

    override suspend fun onClick(context: GuiClickContext, session: so.alaz.slate.gui.GuiSession, slot: so.alaz.slate.gui.GuiSlot?) {
        super.onClick(context, session, slot)
        if (!session.closeRequested) {
            rebuild(context.player)
        }
    }

}

