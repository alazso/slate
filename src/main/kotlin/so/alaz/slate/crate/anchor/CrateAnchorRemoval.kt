package so.alaz.slate.crate.anchor

/**
 * The anchors of one crate a removal by world took out of storage, [removed], and those of the same crate it left in
 * storage because their world was not one it was given, [kept].
 */
data class CrateAnchorRemoval(
    val removed: List<CrateAnchor>,
    val kept: List<CrateAnchor>,
)
