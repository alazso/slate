package so.alaz.slate.gui.editor

import org.bukkit.Material
import org.bukkit.entity.Display
import org.bukkit.entity.ItemDisplay
import org.bukkit.inventory.ItemStack
import so.alaz.slate.command.sub.CommandMessages
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.gui.GuiClickContext
import so.alaz.slate.gui.GuiSession
import so.alaz.slate.gui.GuiSlot
import so.alaz.slate.gui.GuiTitle
import so.alaz.slate.gui.SlateGui
import so.alaz.slate.gui.StaticSlot
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.message.SlateText

class DisplayEditorGui(
    private val crate: CrateDefinition,
) : SlateGui(GuiTitle.template("Display: <crate>", mapOf("crate" to crate.id)), 6) {
    internal val draft = DisplayEditorDraft.fromCrate(crate)

    override suspend fun onBeforeOpen(player: org.bukkit.entity.Player) {
        val stateCard = ItemStack(Material.ITEM_FRAME)
        stateCard.editMeta { meta ->
            meta.displayName(SlateText.code("<gold>Display Settings</gold>"))
            meta.lore(
                listOf(
                    "<gray>Dirty: <white>${draft.dirty}</white></gray>",
                    "<gray>Enabled: <white>${draft.state.enabled}</white></gray>",
                    "<gray>View range: <white>${draft.state.viewRange}</white></gray>",
                    "<gray>Billboard: <white>${draft.state.billboard.name}</white></gray>",
                    "<gray>Line spacing: <white>${draft.state.lineSpacing}</white></gray>",
                    "<gray>Lines: <white>${draft.state.lines.size}</white></gray>",
                    "<gray>Item enabled: <white>${draft.state.item.enabled}</white></gray>",
                    "<gray>Item material: <white>${draft.state.item.material.name}</white></gray>",
                    "<gray>Item offset: <white>${draft.state.item.heightOffset}</white></gray>",
                    "<gray>Item scale: <white>${draft.state.item.scale}</white></gray>",
                    "<gray>Item transform: <white>${draft.state.item.transform.name}</white></gray>",
                ).map { SlateText.code(it) },
            )
        }
        slot(13, StaticSlot(stateCard))

        slot(19, EditorTileFactory.actionTile(Material.LEVER, "<yellow>Toggle Enabled</yellow>", "<gray>${draft.state.enabled}</gray>") {
            draft.setEnabled(!draft.state.enabled)
        })
        slot(20, EditorTileFactory.actionTile(Material.SPYGLASS, "<yellow>Edit View Range</yellow>", "<gray>${draft.state.viewRange}</gray>") { context ->
            val value = EditorPromptSupport.promptValue(
                context,
                "messages.gui.ask.display.view_range",
                "messages.gui.ask.display.view_range_invalid",
                initial = draft.state.viewRange.toString(),
                check = { if (it > 0f) null else "messages.gui.ask.display.view_range_positive" },
            ) { DisplayEditorInputParser.parseFloat(it) } ?: return@actionTile
            draft.setViewRange(value)
        })
        slot(21, EditorTileFactory.actionTile(Material.ENDER_EYE, "<yellow>Edit Billboard</yellow>", "<gray>${draft.state.billboard.name}</gray>") { context ->
            val billboard = EditorPromptSupport.promptValue(
                context,
                "messages.gui.ask.display.billboard",
                "messages.gui.ask.display.billboard_invalid",
                initial = draft.state.billboard.name.lowercase(),
            ) { DisplayEditorInputParser.parseBillboard(it) } ?: return@actionTile
            draft.setBillboard(billboard)
        })
        slot(22, EditorTileFactory.actionTile(Material.BOOKSHELF, "<yellow>Edit Lines</yellow>", "<gray>${draft.state.lines.size} lines</gray>") { context ->
            val lines = EditorPromptSupport.promptLines(context, "messages.gui.ask.display.lines", draft.state.lines)
                ?: return@actionTile
            draft.setLines(lines)
        })
        slot(23, EditorTileFactory.actionTile(Material.STRING, "<yellow>Edit Line Spacing</yellow>", "<gray>${draft.state.lineSpacing}</gray>") { context ->
            val value = EditorPromptSupport.promptValue(
                context,
                "messages.gui.ask.display.line_spacing",
                "messages.gui.ask.display.line_spacing_invalid",
                initial = draft.state.lineSpacing.toString(),
                check = { if (it > 0.0) null else "messages.gui.ask.display.line_spacing_positive" },
            ) { DisplayEditorInputParser.parseDouble(it) } ?: return@actionTile
            draft.setLineSpacing(value)
        })

        slot(28, EditorTileFactory.actionTile(Material.ITEM_FRAME, "<yellow>Toggle Item Display</yellow>", "<gray>${draft.state.item.enabled}</gray>") {
            draft.setItemEnabled(!draft.state.item.enabled)
        })
        slot(29, EditorTileFactory.actionTile(Material.CHEST, "<yellow>Edit Item Material</yellow>", "<gray>${draft.state.item.material.name}</gray>") { context ->
            val material = EditorPromptSupport.promptValue(
                context,
                "messages.gui.ask.display.item_material",
                "messages.gui.ask.display.item_material_invalid",
                initial = draft.state.item.material.name,
            ) {
                DisplayEditorInputParser.parseMaterial(it)
            } ?: return@actionTile
            draft.setItemMaterial(material)
        })
        slot(30, EditorTileFactory.actionTile(Material.FEATHER, "<yellow>Edit Item Height Offset</yellow>", "<gray>${draft.state.item.heightOffset}</gray>") { context ->
            val value = EditorPromptSupport.promptValue(
                context,
                "messages.gui.ask.display.item_offset",
                MessageKeys.GUI_ASK_NUMBER_INVALID,
                initial = draft.state.item.heightOffset.toString(),
            ) {
                DisplayEditorInputParser.parseDouble(it)
            } ?: return@actionTile
            draft.setItemHeightOffset(value)
        })
        slot(31, EditorTileFactory.actionTile(Material.LIGHT_GRAY_DYE, "<yellow>Edit Item Scale</yellow>", "<gray>${draft.state.item.scale}</gray>") { context ->
            val value = EditorPromptSupport.promptValue(
                context,
                "messages.gui.ask.display.item_scale",
                "messages.gui.ask.display.item_scale_invalid",
                initial = draft.state.item.scale.toString(),
                check = { if (it > 0f) null else "messages.gui.ask.display.item_scale_positive" },
            ) { DisplayEditorInputParser.parseFloat(it) } ?: return@actionTile
            draft.setItemScale(value)
        })
        slot(32, EditorTileFactory.actionTile(Material.COMPASS, "<yellow>Edit Item Transform</yellow>", "<gray>${draft.state.item.transform.name}</gray>") { context ->
            val transform = EditorPromptSupport.promptValue(
                context,
                "messages.gui.ask.display.item_transform",
                "messages.gui.ask.display.item_transform_invalid",
                mapOf("transforms" to ItemDisplay.ItemDisplayTransform.entries.joinToString(", ") { it.name.lowercase() }),
                initial = draft.state.item.transform.name.lowercase(),
            ) { DisplayEditorInputParser.parseTransform(it) } ?: return@actionTile
            draft.setItemTransform(transform)
        })
        slot(33, EditorTileFactory.actionTile(Material.EMERALD, "<green>Save Display Changes</green>", "<gray>Writes display.*</gray>") {
            saveDraft(it)
        })

        val back = ItemStack(Material.ARROW)
        back.editMeta { meta -> meta.displayName(SlateText.code("<gray>Back</gray>")) }
        slot(48, StaticSlot(back) { context -> EditorNavigationSupport.openGui(context, CrateEditorGui(crate)) })

        val close = ItemStack(Material.BARRIER)
        close.editMeta { meta -> meta.displayName(SlateText.code("<red>Close</red>")) }
        slot(49, StaticSlot(close) { it.session.closeRequested = true })

        fillEmptySlots { EditorBackgroundSupport.fillerSlot() }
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
        if (!draft.dirty) {
            CommandMessages.raw(context.player, "<gray>No display changes to save.</gray>", withPrefix = true)
            return
        }

        draft.writeToYaml(loaded.yaml)
        if (!EditorCrateAccess.save(context.player, loaded) { DisplayEditorGui(it) }) return
        val refreshed = EditorCrateAccess.findCrate(crate.id)
        if (refreshed != null) {
            EditorNavigationSupport.openGui(context, DisplayEditorGui(refreshed))
            CommandMessages.raw(context.player, "<green>Saved display settings for '{crate}'.</green>", mapOf("crate" to crate.id), withPrefix = true)
        } else {
            CommandMessages.raw(context.player, "<red>Saved, but crate could not be reloaded into runtime.</red>", withPrefix = true)
        }
    }

    override suspend fun onClick(context: GuiClickContext, session: GuiSession, slot: GuiSlot?) {
        super.onClick(context, session, slot)
        if (!session.closeRequested) {
            rebuild(context.player)
        }
    }
}

