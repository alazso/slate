package so.alaz.slate.crate

data class CrateAnimationConfig(
    val enabled: Boolean = false,
    val template: String = "csgo",
    val tickInterval: Int = 1,
    val durationTicks: Int = 80,
    val spinSpeedMultiplier: Double = 1.0,
    val revealTailTicks: Int = 5,
    val soundTick: String? = null,
    val soundReveal: String? = null,
    val soundTickVolume: Float = 1.0f,
    val soundTickPitch: Float = 1.0f,
    /** Pitch added to [soundTickPitch] by the last tick of the slowdown; 0 keeps every tick at the same pitch. */
    val soundTickPitchRise: Float = 0.0f,
    val soundRevealVolume: Float = 1.0f,
    val soundRevealPitch: Float = 1.0f,
    val skipPermission: String = "slate.animation.skip",
    val decoyCount: Int = 20,
) {
    companion object {
        /** The pitch range the Minecraft client plays; values outside it are clamped by the client. */
        const val MIN_PITCH = 0.5f
        const val MAX_PITCH = 2.0f

        /** The values `animation.template` takes, the first of them its default. */
        val TEMPLATES: List<String> = listOf("csgo", "slot-machine", "agency-pick")
    }
}

data class CratePreviewConfig(
    val enabled: Boolean = true,
    val rows: Int = 6,
    val borderMaterial: String = "BLACK_STAINED_GLASS_PANE",
    val contentSlots: List<Int> = listOf(10, 11, 12, 13, 14, 15, 16, 19, 20, 21, 22, 23, 24, 25, 28, 29, 30, 31, 32, 33, 34),
    val navPrevSlot: Int = 48,
    val navNextSlot: Int = 50,
    val navCloseSlot: Int = 49,
    val infoSlot: Int = 4,
    val showChances: Boolean = true,
    val showTiers: Boolean = true,
)

data class CrateInteractionConfig(
    val leftClickAction: CrateLeftClickAction = CrateLeftClickAction.NONE,
)

enum class CrateLeftClickAction {
    NONE,
    OPEN_PREVIEW,
    ;

    companion object {
        fun parse(raw: String?): CrateLeftClickAction? = when (raw?.trim()?.lowercase()) {
            null, "", "none", "off", "disabled" -> NONE
            "open-preview", "open_preview", "preview", "preview-open", "preview_open" -> OPEN_PREVIEW
            else -> null
        }
    }
}

