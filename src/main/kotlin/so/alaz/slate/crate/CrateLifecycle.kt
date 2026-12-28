package so.alaz.slate.crate

import java.time.Instant
import java.util.Date

enum class CrateState {
    ACTIVE,
    DISABLED,
    HIDDEN,
    ARCHIVED,
    SEASONAL,
    ;

    companion object {
        fun parse(raw: String?): CrateState? = when (raw?.trim()?.lowercase()) {
            null, "", "active" -> ACTIVE
            "disabled" -> DISABLED
            "hidden" -> HIDDEN
            "archived" -> ARCHIVED
            "seasonal" -> SEASONAL
            else -> null
        }
    }
}

data class SeasonalWindow(
    val startsAt: Instant,
    val endsAt: Instant,
) {
    fun isActive(now: Instant): Boolean = !now.isBefore(startsAt) && now.isBefore(endsAt)

    companion object {
        /**
         * The instant [value], a `starts` or `ends` of a window as YAML reads it, gives: a [Date] as its instant,
         * which is how YAML reads a timestamp without quotes, such as `2026-12-01T00:00:00Z`, and any other value as
         * the ISO-8601 instant its text holds. Null for null and for text that is no ISO-8601 instant.
         */
        fun instantOf(value: Any?): Instant? = when (value) {
            null -> null
            is Date -> value.toInstant()
            else -> runCatching { Instant.parse(value.toString()) }.getOrNull()
        }
    }
}

data class CrateLifecycleConfig(
    val state: CrateState = CrateState.ACTIVE,
    val seasonalWindows: List<SeasonalWindow> = emptyList(),
) {
    fun isOpenInSeason(now: Instant): Boolean {
        if (state != CrateState.SEASONAL) return true
        return seasonalWindows.any { it.isActive(now) }
    }
}

data class CratePermissionRequirements(
    val open: Set<String> = emptySet(),
    val preview: Set<String> = emptySet(),
    val list: Set<String> = emptySet(),
)

data class CrateRegionRequirements(
    val allow: Set<String> = emptySet(),
    val deny: Set<String> = emptySet(),
    val requireWorldGuard: Boolean = false,
)

data class CrateRequirements(
    val permissions: CratePermissionRequirements = CratePermissionRequirements(),
    val regions: CrateRegionRequirements = CrateRegionRequirements(),
)

