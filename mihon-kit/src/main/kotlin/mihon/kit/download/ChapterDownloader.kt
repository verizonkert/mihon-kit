package mihon.kit.download

import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import mihon.kit.MihonKit
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * ChapterDownloader handles sequentially or concurrently fetching chapter pages,
 * resolving image URLs, applying source headers, retrying transient errors,
 * supporting HTTP 206 partial resume, and saving pages to local storage.
 */
object ChapterDownloader {

    @Volatile
    internal var testClientOverride: okhttp3.OkHttpClient? = null

    /**
     * Downloads an entire chapter to the given destination directory, emitting progress events.
     */
    fun downloadChapter(
        sourceId: Long,
        chapter: SChapter,
        outputDir: File,
        pages: List<Page>? = null,
        saveAsCbz: Boolean = false,
        manga: eu.kanade.tachiyomi.source.model.SManga? = null,
        config: DownloadConfig = DownloadConfig(),
    ): Flow<DownloadStatus> = channelFlow {
        send(DownloadStatus.Queued)

        val source = MihonKit.getSource(sourceId)
            ?: throw IllegalArgumentException("Source $sourceId not found")

        if (!outputDir.exists()) {
            outputDir.mkdirs()
        }

        if (config.checkStorageBeforeDownload) {
            try {
                DownloadStorageChecker.requireEnoughSpace(outputDir, config.minFreeSpaceBytes)
            } catch (e: InsufficientStorageException) {
                send(DownloadStatus.Error(e))
                return@channelFlow
            }
        }

        val pageList = try {
            if (!pages.isNullOrEmpty()) pages else source.getPageList(chapter)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            send(DownloadStatus.Error(t))
            return@channelFlow
        }

        if (pageList.isEmpty()) {
            send(DownloadStatus.Completed(outputDir, emptyList()))
            return@channelFlow
        }

        val totalPages = pageList.size
        val digitCount = totalPages.toString().length.coerceAtLeast(3)
        val completedCount = AtomicInteger(0)
        val resultFiles = arrayOfNulls<File>(totalPages)

        try {
            val concurrency = config.concurrency.coerceAtLeast(1)
            if (concurrency == 1) {
                for ((index, page) in pageList.withIndex()) {
                    val file = downloadSinglePage(source, page, index, digitCount, outputDir, config)
                    resultFiles[index] = file
                    val done = completedCount.incrementAndGet()
                    send(DownloadStatus.Downloading(done.toFloat() / totalPages, done, totalPages))
                }
            } else {
                val semaphore = Semaphore(concurrency)
                coroutineScope {
                    pageList.mapIndexed { index, page ->
                        async {
                            semaphore.withPermit {
                                val file = downloadSinglePage(source, page, index, digitCount, outputDir, config)
                                resultFiles[index] = file
                                val done = completedCount.incrementAndGet()
                                send(DownloadStatus.Downloading(done.toFloat() / totalPages, done, totalPages))
                            }
                        }
                    }.awaitAll()
                }
            }
        } catch (e: CancellationException) {
            if (config.cleanupTmpOnCancel) {
                cleanupTmpFiles(outputDir)
            }
            throw e
        } catch (t: Throwable) {
            send(DownloadStatus.Error(t))
            return@channelFlow
        }

        val downloadedFiles = resultFiles.filterNotNull()

        if (saveAsCbz) {
            val sanitizedName = chapter.name.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
            val cbzFile = File(outputDir.parentFile ?: outputDir, "$sanitizedName.cbz")
            val packedFile = CbzPacker.packageToCbz(
                sourceDir = outputDir,
                targetCbzFile = cbzFile,
                manga = manga,
                chapter = chapter,
                deleteSourceAfter = true,
            )
            send(DownloadStatus.Completed(packedFile.parentFile ?: packedFile, listOf(packedFile)))
        } else {
            send(DownloadStatus.Completed(outputDir, downloadedFiles))
        }
    }.flowOn(Dispatchers.IO)

    private suspend fun downloadSinglePage(
        source: eu.kanade.tachiyomi.source.Source,
        page: Page,
        index: Int,
        digitCount: Int,
        outputDir: File,
        config: DownloadConfig,
    ): File {
        val pageNum = index + 1
        val filenamePrefix = String.format(Locale.ENGLISH, "%0${digitCount}d", pageNum)

        val existingFile = outputDir.listFiles()?.firstOrNull {
            it.isFile && it.name.startsWith(filenamePrefix) && !it.name.endsWith(".tmp")
        }
        if (existingFile != null && existingFile.length() > 0) {
            return existingFile
        }

        if (page.imageUrl.isNullOrBlank() && source is HttpSource) {
            page.imageUrl = source.getImageUrl(page)
        }

        return downloadPageFileWithRetry(source, page, outputDir, filenamePrefix, config.retryPolicy)
    }

    private suspend fun downloadPageFileWithRetry(
        source: eu.kanade.tachiyomi.source.Source,
        page: Page,
        targetDir: File,
        filenamePrefix: String,
        retryPolicy: DownloadRetryPolicy,
    ): File {
        val maxAttempts = retryPolicy.maxRetries.coerceAtLeast(0) + 1
        var delayMs = retryPolicy.initialDelayMs.coerceAtLeast(0L)
        var lastError: Throwable? = null

        for (attempt in 1..maxAttempts) {
            try {
                return downloadPageFile(source, page, targetDir, filenamePrefix)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                lastError = t
                if (attempt < maxAttempts && delayMs > 0L) {
                    delay(delayMs)
                    delayMs = (delayMs * retryPolicy.backoffMultiplier).toLong().coerceAtLeast(delayMs)
                }
            }
        }
        throw lastError ?: IllegalStateException("Failed to download page ${page.number}")
    }

    private suspend fun downloadPageFile(
        source: eu.kanade.tachiyomi.source.Source,
        page: Page,
        targetDir: File,
        filenamePrefix: String,
    ): File = withContext(Dispatchers.IO) {
        val tmpFile = File(targetDir, "$filenamePrefix.tmp")
        val existingSize = if (tmpFile.exists()) tmpFile.length() else 0L

        val response = if (source is HttpSource && testClientOverride == null) {
            source.getImage(page, existingSize)
        } else {
            val client = testClientOverride ?: MihonKit.getOkHttpClient()
            val reqBuilder = okhttp3.Request.Builder()
                .url(page.imageUrl ?: page.url)
            if (existingSize > 0L) {
                reqBuilder.header("Range", "bytes=$existingSize-")
            }
            client.newCall(reqBuilder.build()).execute()
        }

        val extension = resolveImageExtension(response)
        val finalFile = File(targetDir, "$filenamePrefix.$extension")

        response.use { res ->
            if (!res.isSuccessful) {
                throw IllegalStateException("Failed to download image (HTTP ${res.code}): ${page.imageUrl}")
            }
            val body = res.body

            // Append if 206 Partial Content, else overwrite
            val append = res.code == 206 && tmpFile.exists()
            FileOutputStream(tmpFile, append).use { outStream ->
                body.byteStream().use { inStream ->
                    inStream.copyTo(outStream)
                }
            }
        }

        if (finalFile.exists()) {
            finalFile.delete()
        }
        tmpFile.renameTo(finalFile)
        finalFile
    }

    private fun cleanupTmpFiles(dir: File) {
        dir.listFiles()?.forEach { file ->
            if (file.isFile && file.name.endsWith(".tmp")) {
                file.delete()
            }
        }
    }

    private fun resolveImageExtension(response: Response): String {
        val mime = response.header("Content-Type")?.lowercase()
        return when {
            mime?.contains("image/png") == true -> "png"
            mime?.contains("image/jpeg") == true || mime?.contains("image/jpg") == true -> "jpg"
            mime?.contains("image/webp") == true -> "webp"
            mime?.contains("image/gif") == true -> "gif"
            mime?.contains("image/jxl") == true -> "jxl"
            mime?.contains("image/avif") == true -> "avif"
            else -> "jpg"
        }
    }
}
