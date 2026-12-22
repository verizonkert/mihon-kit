package mihon.kit.download

import java.io.File
import java.io.IOException

/**
 * Retry policy for transient page download failures.
 */
data class DownloadRetryPolicy(
    val maxRetries: Int = 2,
    val initialDelayMs: Long = 500L,
    val backoffMultiplier: Double = 2.0,
)

/**
 * Configurable behavior for [ChapterDownloader] without tying to any UI.
 */
data class DownloadConfig(
    val concurrency: Int = 1,
    val retryPolicy: DownloadRetryPolicy = DownloadRetryPolicy(),
    val minFreeSpaceBytes: Long = 20L * 1024 * 1024,
    val cleanupTmpOnCancel: Boolean = true,
    val checkStorageBeforeDownload: Boolean = true,
)

/**
 * Thrown when available disk storage is below the required threshold before starting a download.
 */
class InsufficientStorageException(
    val availableBytes: Long,
    val requiredBytes: Long,
    message: String = "Insufficient storage space: available=$availableBytes bytes, required=$requiredBytes bytes",
) : IOException(message)

/**
 * Checks available disk space on the target filesystem before downloading.
 */
object DownloadStorageChecker {

    fun getAvailableBytes(targetDir: File): Long {
        var current: File? = targetDir
        while (current != null && !current.exists()) {
            current = current.parentFile
        }
        return current?.usableSpace ?: 0L
    }

    fun hasEnoughSpace(targetDir: File, requiredBytes: Long): Boolean {
        if (requiredBytes <= 0L) return true
        return getAvailableBytes(targetDir) >= requiredBytes
    }

    fun requireEnoughSpace(targetDir: File, requiredBytes: Long) {
        if (requiredBytes <= 0L) return
        val available = getAvailableBytes(targetDir)
        if (available < requiredBytes) {
            throw InsufficientStorageException(availableBytes = available, requiredBytes = requiredBytes)
        }
    }
}
