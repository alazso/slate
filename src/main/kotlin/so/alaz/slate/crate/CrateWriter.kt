package so.alaz.slate.crate

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.withContext
import so.alaz.slate.config.BackupsConfig
import so.alaz.slate.probability.ProbabilityVariableService
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.config.AtomicWriter

/**
 * Writes the crate files of [crates]. Each write builds the whole new text, checks it with [CrateManager.problems]
 * and writes it through [AtomicWriter.replace] against the revision of the bytes it started from, which keeps the
 * file as it was in [versionsFolder], the newest [versionsKept] versions of each file. A file that holds other
 * bytes by then is not written, and the write gives [Result.Conflict].
 *
 * Every write ends in [reload] of the files it wrote. The file work runs on [io]; the crates read are put in effect
 * on [itemThread], a thread that may build items. [beforeRead] runs with the files of each [reload] before it reads
 * them.
 */
class CrateWriter(
    private val crates: CrateManager,
    private val versionsFolder: Path,
    private val versionsKept: () -> Int,
    private val io: CoroutineContext,
    private val itemThread: CoroutineContext,
    private val beforeRead: suspend (Collection<File>) -> Unit = {},
    private val refresh: () -> Unit,
) {
    /** What a write did with [file]. */
    sealed interface Result {
        val file: File

        /** [file] was written, and [summary] is the [reload] that followed. */
        data class Saved(override val file: File, val summary: ReloadSummary) : Result {
            /** What the [reload] did with [file]. */
            val outcome: ReloadFileOutcome? get() = summary.fileOutcomes[file.path]
        }

        /** The new text of [file] does not load as a crate, for [reason]; nothing was written. */
        data class Invalid(override val file: File, val reason: String) : Result

        /**
         * [file] holds other bytes than those the write started from, of the revision [currentRevision], or
         * [AtomicWriter.ABSENT] when it is gone; nothing was written.
         */
        data class Conflict(override val file: File, val currentRevision: String) : Result

        /** [file] could not be read or written, for [reason]. */
        data class Failed(override val file: File, val reason: String) : Result
    }

    /** Writes the text of [edit] to its file, against [CrateEdit.baseRevision]. */
    suspend fun save(edit: CrateEdit): Result = save(edit.file, edit.text(), edit.baseRevision)

    /** Writes [text] to [file] when the file holds the bytes of the revision [baseRevision]. */
    suspend fun save(file: File, text: String, baseRevision: String): Result {
        crates.problems(file, text)?.let { return Result.Invalid(file, it) }
        return when (val written = withContext(io) { replace(file, text, baseRevision) }) {
            is Outcome.Wrote -> Result.Saved(file, reload(listOf(file)))
            is Outcome.Refused -> written.result
        }
    }

    /** Writes [text] as the new crate file [file], which must not exist. */
    suspend fun create(file: File, text: String): Result = save(file, text, AtomicWriter.ABSENT)

    /** Writes the text of the crate file [source] as the new crate file [target]. */
    suspend fun copy(source: File, target: File): Result {
        val text = when (val read = withContext(io) { read(source) }) {
            is Read.Text -> read.text
            is Read.Refused -> return read.result
        }
        return create(target, text)
    }

    /**
     * Writes the text of the crate file [source] as the new crate file [target] and deletes [source], once its text
     * is kept in [versionsFolder]. The [reload] that follows reads both files, also when [source] could not be
     * deleted, which gives [Result.Failed].
     */
    suspend fun rename(source: File, target: File): Result {
        val text = when (val read = withContext(io) { read(source) }) {
            is Read.Text -> read.text
            is Read.Refused -> return read.result
        }
        crates.problems(target, text)?.let { return Result.Invalid(target, it) }
        val revision = AtomicWriter.revision(text.toByteArray(StandardCharsets.UTF_8))
        val created = withContext(io) {
            (replace(source, text, revision) as? Outcome.Refused) ?: replace(target, text, AtomicWriter.ABSENT)
        }
        if (created is Outcome.Refused) return created.result
        val removed = withContext(io) { remove(source) }
        val summary = reload(listOf(source, target))
        crates.forgetLastGood(source.name.dropLast(CRATE_SUFFIX_LENGTH))
        return (removed as? Outcome.Refused)?.result ?: Result.Saved(target, summary)
    }

    /** Deletes the crate file [file], once its text is kept in [versionsFolder]. */
    suspend fun delete(file: File): Result {
        val deleted = withContext(io) {
            when (val read = read(file)) {
                is Read.Refused -> Outcome.Refused(read.result)
                is Read.Text -> {
                    val revision = AtomicWriter.revision(read.text.toByteArray(StandardCharsets.UTF_8))
                    (replace(file, read.text, revision) as? Outcome.Refused) ?: remove(file)
                }
            }
        }
        if (deleted is Outcome.Refused) return deleted.result
        val summary = reload(listOf(file))
        crates.forgetLastGood(file.name.dropLast(CRATE_SUFFIX_LENGTH))
        return Result.Saved(file, summary)
    }

    /**
     * Runs [beforeRead] with [files], reads them again through [CrateManager.readFiles] and puts them in effect
     * through [CrateManager.applyReads], then clears the chance placeholders of [ProbabilityVariableService] and runs
     * [refresh].
     */
    suspend fun reload(files: Collection<File>): ReloadSummary {
        beforeRead(files)
        val reads = withContext(io) { crates.readFiles(files) }
        val summary = withContext(itemThread) { crates.applyReads(reads) }
        ProbabilityVariableService.clearCache()
        refresh()
        return summary
    }

    private fun keep(): Int =
        versionsKept().coerceIn(BackupsConfig.MIN_CRATE_VERSIONS, BackupsConfig.MAX_CRATE_VERSIONS)

    private fun replace(file: File, text: String, baseRevision: String): Outcome = try {
        when (val result = AtomicWriter.replace(file.toPath(), text, baseRevision, versionsFolder, keep())) {
            is AtomicWriter.Written -> Outcome.Wrote
            is AtomicWriter.Conflict -> Outcome.Refused(Result.Conflict(file, result.currentRevision()))
        }
    } catch (failure: IOException) {
        Outcome.Refused(failed(file, "write", failure))
    }

    private fun remove(file: File): Outcome = try {
        Files.delete(file.toPath())
        Outcome.Wrote
    } catch (_: NoSuchFileException) {
        Outcome.Refused(Result.Conflict(file, AtomicWriter.ABSENT))
    } catch (failure: IOException) {
        Outcome.Refused(failed(file, "delete", failure))
    }

    /** The text of [file], which must be UTF-8. */
    private fun read(file: File): Read {
        val bytes = try {
            Files.readAllBytes(file.toPath())
        } catch (_: NoSuchFileException) {
            return Read.Refused(Result.Conflict(file, AtomicWriter.ABSENT))
        } catch (failure: IOException) {
            return Read.Refused(failed(file, "read", failure))
        }
        return try {
            Read.Text(
                StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString(),
            )
        } catch (_: CharacterCodingException) {
            Read.Refused(Result.Invalid(file, "it is not saved as UTF-8"))
        }
    }

    private fun failed(file: File, action: String, failure: IOException): Result.Failed {
        val reason = "could not $action the file: ${failure.message ?: failure.javaClass.simpleName}"
        LogUtil.warn("${file.path}: $reason")
        return Result.Failed(file, reason)
    }

    private sealed interface Outcome {
        data object Wrote : Outcome

        data class Refused(val result: Result) : Outcome
    }

    private sealed interface Read {
        data class Text(val text: String) : Read

        data class Refused(val result: Result) : Read
    }

    private companion object {
        const val CRATE_SUFFIX_LENGTH = 4
    }
}
