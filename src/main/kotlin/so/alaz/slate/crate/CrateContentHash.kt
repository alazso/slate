package so.alaz.slate.crate

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

/** The content hash of a crate file: the lowercase hexadecimal SHA-256 of its bytes, 64 characters long. */
object CrateContentHash {
    /** The hash of the bytes of [file]. Throws [java.io.IOException] when the file cannot be read. */
    fun of(file: Path): String = of(Files.readAllBytes(file))

    /** The hash of [bytes]. */
    fun of(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
}
