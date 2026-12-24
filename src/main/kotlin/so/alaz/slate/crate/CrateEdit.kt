package so.alaz.slate.crate

import java.io.File
import org.bukkit.configuration.file.YamlConfiguration
import so.alaz.taffy.config.AtomicWriter

/**
 * An edit of the crate file [file] of [crate], which starts from the bytes [crate] was loaded from: [yaml] holds them
 * parsed with their comments, and [baseRevision] is their [AtomicWriter.revision]. Changes are made to [yaml], and
 * [CrateWriter.save] writes [text] only while the file still holds those bytes.
 */
class CrateEdit(
    val crate: CrateDefinition,
    val file: File,
    val yaml: YamlConfiguration,
    val baseRevision: String,
) {
    /** The text of the file with the changes made to [yaml]. */
    fun text(): String = yaml.saveToString()
}
