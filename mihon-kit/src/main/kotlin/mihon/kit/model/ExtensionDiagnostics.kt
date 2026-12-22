package mihon.kit.model

/**
 * Categorized reason why an extension APK or package failed to load or execute.
 */
enum class ExtensionFailureReason {
    /** The specified APK file does not exist or is not a readable file. */
    APK_NOT_FOUND,

    /** PackageManager could not parse the APK archive or its ApplicationInfo. */
    INVALID_ARCHIVE,

    /** Required manifest `<meta-data>` entries (such as `tachiyomi.extension.class`) are missing. */
    MISSING_METADATA,

    /** Declared `tachiyomix.extensionLib` version is outside the supported compatibility range. */
    UNSUPPORTED_LIB_VERSION,

    /** APK signing certificate does not match the expected repository fingerprint. */
    SIGNATURE_MISMATCH,

    /** APK signing certificate could not be extracted or verified. */
    SIGNATURE_ERROR,

    /** A required class or native `.so` library could not be resolved (`NoClassDefFoundError` / `UnsatisfiedLinkError`). */
    MISSING_DEPENDENCY,

    /** Source class could not be instantiated via its no-arg constructor. */
    CLASS_INSTANTIATION_FAILED,

    /** Declared class does not implement `Source` or `SourceFactory`. */
    INVALID_SOURCE_CLASS,

    /** Binary linkage incompatibility (`LinkageError` / `NoSuchMethodError`) with `source-api`. */
    LINKAGE_ERROR,

    /** Any other unexpected failure during extension loading. */
    UNKNOWN,
}

/**
 * Structured diagnostic report describing why an extension failed to load.
 */
data class ExtensionLoadFailure(
    val packageName: String,
    val reason: ExtensionFailureReason,
    val message: String,
    val cause: Throwable? = null,
)

/**
 * Result of scanning and loading installed extensions, preserving both loaded extensions
 * and per-package failure diagnostics.
 */
data class ExtensionBatchLoadResult(
    val loaded: List<LoadedExtension>,
    val failures: List<ExtensionLoadFailure>,
)

/**
 * Exception thrown when an extension fails to load with a structured [ExtensionLoadFailure].
 */
class ExtensionLoadException(
    val failure: ExtensionLoadFailure,
) : IllegalStateException(failure.message, failure.cause)

/**
 * Exception thrown when a loaded extension encounters a binary linkage or runtime crash
 * during source execution, isolating host callers from raw [LinkageError]s.
 */
class ExtensionRuntimeException(
    val sourceId: Long,
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/**
 * Validates extension `tachiyomix.extensionLib` API compatibility against `source-api`.
 */
object ExtensionCompatibility {
    /** Minimum supported `tachiyomix.extensionLib` version. */
    const val MIN_LIB_VERSION: Double = 1.2

    /** Maximum supported `tachiyomix.extensionLib` version. */
    const val MAX_LIB_VERSION: Double = 1.9

    /**
     * Returns `true` if [libVersion] is within the supported range `[MIN_LIB_VERSION, MAX_LIB_VERSION]`.
     */
    fun isSupported(libVersion: Double): Boolean {
        return !libVersion.isNaN() && libVersion >= MIN_LIB_VERSION && libVersion <= MAX_LIB_VERSION
    }

    /**
     * Throws [ExtensionLoadException] with [ExtensionFailureReason.UNSUPPORTED_LIB_VERSION]
     * if [libVersion] is outside the supported range.
     */
    fun validateOrThrow(packageName: String, libVersion: Double) {
        if (!isSupported(libVersion)) {
            throw ExtensionLoadException(
                ExtensionLoadFailure(
                    packageName = packageName,
                    reason = ExtensionFailureReason.UNSUPPORTED_LIB_VERSION,
                    message = "Extension '$packageName' targets unsupported libVersion $libVersion " +
                        "(supported range: $MIN_LIB_VERSION..$MAX_LIB_VERSION).",
                ),
            )
        }
    }
}
