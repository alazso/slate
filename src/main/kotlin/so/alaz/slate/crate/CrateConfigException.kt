package so.alaz.slate.crate

/**
 * Thrown when the configuration of a crate cannot be used on this server, such as a crate file without prizes or a
 * key provider whose plugin is not installed. Its message names the crate and the reason. Callers show or log the
 * message and do not report this exception as an error.
 */
internal open class CrateConfigException(message: String) : IllegalStateException(message)
