package mihon.kit

import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mihon.kit.download.ChapterDownloader
import mihon.kit.download.DownloadConfig
import mihon.kit.download.DownloadRetryPolicy
import mihon.kit.download.DownloadStatus
import mihon.kit.download.DownloadStorageChecker
import mihon.kit.download.InsufficientStorageException
import mihon.kit.model.LoadedExtension
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class ChapterDownloaderTest {

    @TempDir
    lateinit var tempDir: File

    @AfterEach
    fun tearDown() {
        ChapterDownloader.testClientOverride = null
        MihonKit.unloadAllExtensions()
    }

    @Test
    fun `sequential download emits Queued, Downloading, Completed and supports CBZ`() = runBlocking {
        val source = FakeDownloadSource(id = 8001L)
        register(source)
        ChapterDownloader.testClientOverride = mockImageClient { req ->
            200 to "IMG_${req.url}".toByteArray()
        }

        val outDir = File(tempDir, "ch1")
        val chapter = SChapter.create().apply { url = "/ch1"; name = "Chapter 1"; chapter_number = 1f }
        val manga = SManga.create().apply { title = "Test Manga"; author = "Author" }

        val statuses = ChapterDownloader.downloadChapter(
            sourceId = 8001L,
            chapter = chapter,
            outputDir = outDir,
            saveAsCbz = true,
            manga = manga,
            config = DownloadConfig(checkStorageBeforeDownload = false),
        ).toList()

        assertTrue(statuses.first() is DownloadStatus.Queued)
        assertTrue(statuses.any { it is DownloadStatus.Downloading })
        val completed = statuses.last() as DownloadStatus.Completed
        assertEquals(1, completed.pageFiles.size)
        assertTrue(completed.pageFiles.first().name.endsWith(".cbz"))
        assertTrue(completed.pageFiles.first().exists())
    }

    @Test
    fun `partial resume sends Range header and appends HTTP 206 bytes onto existing tmp file`() = runBlocking {
        var receivedRange: String? = null
        val source = FakeDownloadSource(
            id = 8002L,
            pages = listOf(Page(0, imageUrl = "https://example.com/p1.png")),
        )
        register(source)
        ChapterDownloader.testClientOverride = mockImageClient { req ->
            receivedRange = req.header("Range")
            206 to "PART2".toByteArray()
        }

        val outDir = File(tempDir, "resume_ch").apply { mkdirs() }
        File(outDir, "001.tmp").writeBytes("PART1".toByteArray())

        val chapter = SChapter.create().apply { url = "/c"; name = "Ch" }
        val statuses = ChapterDownloader.downloadChapter(
            sourceId = 8002L,
            chapter = chapter,
            outputDir = outDir,
            config = DownloadConfig(checkStorageBeforeDownload = false),
        ).toList()

        assertEquals("bytes=5-", receivedRange)
        val completed = statuses.last() as DownloadStatus.Completed
        assertEquals("PART1PART2", completed.pageFiles.first().readText())
    }

    @Test
    fun `retry policy retries transient failures and succeeds`() = runBlocking {
        val attempts = AtomicInteger(0)
        val source = FakeDownloadSource(
            id = 8003L,
            pages = listOf(Page(0, imageUrl = "https://example.com/p1.png")),
        )
        register(source)
        ChapterDownloader.testClientOverride = mockImageClient { _ ->
            if (attempts.incrementAndGet() < 3) {
                503 to ByteArray(0)
            } else {
                200 to "OK_BYTES".toByteArray()
            }
        }

        val outDir = File(tempDir, "retry_ch")
        val chapter = SChapter.create().apply { url = "/c"; name = "Ch" }
        val statuses = ChapterDownloader.downloadChapter(
            sourceId = 8003L,
            chapter = chapter,
            outputDir = outDir,
            config = DownloadConfig(
                checkStorageBeforeDownload = false,
                retryPolicy = DownloadRetryPolicy(maxRetries = 2, initialDelayMs = 10L, backoffMultiplier = 1.0),
            ),
        ).toList()

        assertEquals(3, attempts.get())
        val completed = statuses.last() as DownloadStatus.Completed
        assertEquals("OK_BYTES", completed.pageFiles.first().readText())
    }

    @Test
    fun `concurrent page downloads complete all pages in order`() = runBlocking {
        val source = FakeDownloadSource(
            id = 8004L,
            pages = (0..3).map { Page(it, imageUrl = "https://example.com/p$it.png") },
        )
        register(source)
        ChapterDownloader.testClientOverride = mockImageClient { req ->
            val idx = req.url.encodedPath.substringAfter("/p").substringBefore(".png")
            200 to "PAGE_$idx".toByteArray()
        }

        val outDir = File(tempDir, "concurrent_ch")
        val chapter = SChapter.create().apply { url = "/c"; name = "Ch" }
        val statuses = ChapterDownloader.downloadChapter(
            sourceId = 8004L,
            chapter = chapter,
            outputDir = outDir,
            config = DownloadConfig(concurrency = 3, checkStorageBeforeDownload = false),
        ).toList()

        val completed = statuses.last() as DownloadStatus.Completed
        assertEquals(4, completed.pageFiles.size)
        assertEquals(listOf("PAGE_0", "PAGE_1", "PAGE_2", "PAGE_3"), completed.pageFiles.map { it.readText() })
    }

    @Test
    fun `cancellation cleans up tmp files and does not emit Error`() = runBlocking {
        val source = FakeDownloadSource(
            id = 8005L,
            pages = (0..2).map { Page(it, imageUrl = "https://example.com/p$it.png") },
        )
        register(source)
        ChapterDownloader.testClientOverride = mockImageClient { _ ->
            Thread.sleep(150L)
            200 to "IMG".toByteArray()
        }

        val outDir = File(tempDir, "cancel_ch").apply { mkdirs() }
        File(outDir, "999.tmp").writeBytes("stale".toByteArray())
        val chapter = SChapter.create().apply { url = "/c"; name = "Ch" }

        val emitted = mutableListOf<DownloadStatus>()
        var cancelledProperly = false

        val job = launch {
            try {
                ChapterDownloader.downloadChapter(
                    sourceId = 8005L,
                    chapter = chapter,
                    outputDir = outDir,
                    config = DownloadConfig(checkStorageBeforeDownload = false, cleanupTmpOnCancel = true),
                ).collect { status ->
                    emitted.add(status)
                    if (status is DownloadStatus.Downloading) {
                        cancel("User cancelled")
                    }
                }
            } catch (_: CancellationException) {
                cancelledProperly = true
            }
        }
        job.join()

        assertTrue(cancelledProperly)
        assertFalse(emitted.any { it is DownloadStatus.Error })
        assertFalse(File(outDir, "999.tmp").exists(), "Stale .tmp files should be cleaned on cancel")
    }

    @Test
    fun `storage check fails with InsufficientStorageException when requiredBytes exceeds usable space`() = runBlocking {
        val source = FakeDownloadSource(id = 8006L)
        register(source)
        val outDir = File(tempDir, "storage_ch")
        val chapter = SChapter.create().apply { url = "/c"; name = "Ch" }

        assertTrue(DownloadStorageChecker.getAvailableBytes(outDir) > 0L)
        assertFalse(DownloadStorageChecker.hasEnoughSpace(outDir, Long.MAX_VALUE))

        val statuses = ChapterDownloader.downloadChapter(
            sourceId = 8006L,
            chapter = chapter,
            outputDir = outDir,
            config = DownloadConfig(checkStorageBeforeDownload = true, minFreeSpaceBytes = Long.MAX_VALUE),
        ).toList()

        val error = statuses.last() as DownloadStatus.Error
        assertTrue(error.cause is InsufficientStorageException)
    }

    private fun mockImageClient(handler: (Request) -> Pair<Int, ByteArray>): OkHttpClient {
        return OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val (code, bytes) = handler(req)
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code in 200..299) "OK" else "Error")
                    .body(bytes.toResponseBody("image/png".toMediaType()))
                    .build()
            }
            .build()
    }

    private fun register(source: FakeDownloadSource) {
        val ext = LoadedExtension(
            name = source.name,
            packageName = "pkg.dl.${source.id}",
            versionName = "1.0",
            versionCode = 1L,
            libVersion = 1.4,
            lang = "en",
            isNsfw = false,
            sources = listOf(source),
        )
        MihonKit.registerLoadedExtensionForTesting(ext, javaClass.classLoader!!)
    }

    private class FakeDownloadSource(
        override val id: Long,
        private val pages: List<Page> = listOf(
            Page(0, imageUrl = "https://example.com/1.png"),
            Page(1, imageUrl = "https://example.com/2.png"),
        ),
    ) : Source {
        override val name: String = "FakeDL"
        override val lang: String = "en"
        override val supportsLatest: Boolean = false

        override suspend fun getPopularManga(page: Int) = MangasPage(emptyList(), false)
        override suspend fun getLatestUpdates(page: Int) = MangasPage(emptyList(), false)
        override suspend fun getSearchManga(page: Int, query: String, filters: FilterList) = MangasPage(emptyList(), false)
        override suspend fun getMangaUpdate(manga: SManga, chapters: List<SChapter>, fetchDetails: Boolean, fetchChapters: Boolean) =
            SMangaUpdate(manga, chapters)
        override suspend fun getPageList(chapter: SChapter): List<Page> = pages
    }
}
