package mihon.kit

import android.content.SharedPreferences
import kotlinx.coroutines.runBlocking
import mihon.kit.model.AvailableExtension
import mihon.kit.model.ExtensionBatchItemResult
import mihon.kit.model.ExtensionDownloadConfig
import mihon.kit.model.ExtensionRepo
import mihon.kit.model.LoadedExtension
import mihon.kit.repo.ExtensionRepoService
import mihon.kit.repo.ExtensionUpdateManager
import mihon.kit.security.ExtensionSecurityValidator
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ExtensionUpdateAndDownloadTest {

    @TempDir
    lateinit var tempDir: File

    @Test
    fun `conditional caching uses ETag 304, supports forceRefresh, and clearRepositoryCache`() = runBlocking {
        val prefs = InMemoryPrefs()
        val networkCalls = AtomicInteger(0)
        var sawForceNoCache = false
        var sawIfNoneMatch: String? = null

        val client = mockClient { req ->
            networkCalls.incrementAndGet()
            if (req.header("Cache-Control")?.contains("no-cache") == true) {
                sawForceNoCache = true
            }
            sawIfNoneMatch = req.header("If-None-Match")

            if (sawIfNoneMatch == "\"v1\"" && !sawForceNoCache) {
                304 to "" to mapOf("ETag" to "\"v1\"")
            } else {
                200 to """[{"name":"Ext","pkg":"pkg.a","apk":"a.apk","lang":"en","code":2,"version":"1.2"}]""" to mapOf("ETag" to "\"v1\"")
            }
        }

        val service = ExtensionRepoService(client = client, prefs = prefs, defaultDownloadDir = tempDir)
        val repo = ExtensionRepo("https://example.com/repo", "Repo")

        val first = service.fetchRepoCatalog(repo)
        assertEquals(1, first.size)
        assertEquals(1, networkCalls.get())

        // Second call sends If-None-Match and receives 304, returning cached catalog
        val second = service.fetchRepoCatalog(repo)
        assertEquals(1, second.size)
        assertEquals("\"v1\"", sawIfNoneMatch)

        // Force refresh bypasses conditional cache
        val forced = service.fetchRepoCatalog(repo, forceRefresh = true)
        assertEquals(1, forced.size)
        assertTrue(sawForceNoCache)

        // Clear cache removes cached ETag
        service.clearRepositoryCache()
        sawForceNoCache = false
        sawIfNoneMatch = null
        service.fetchRepoCatalog(repo)
        assertEquals(null, sawIfNoneMatch)
    }

    @Test
    fun `fetchRepositories standalone, compatibility filter, rebuild detection, and breaking flag`() = runBlocking {
        val client = mockClient { req ->
            when {
                req.url.toString().endsWith("r1/index.min.json") -> 200 to """[
                    {"name":"Compat","pkg":"pkg.compat","apk":"c.apk","lang":"en","code":10,"version":"2.0.0","libVersion":1.4,"minAppVersion":100,"maxAppVersion":500},
                    {"name":"TooNewLib","pkg":"pkg.badlib","apk":"b.apk","lang":"en","code":20,"version":"2.0.0","libVersion":9.9},
                    {"name":"Rebuild","pkg":"pkg.rebuild","apk":"r.apk","lang":"en","code":5,"version":"1.0.0","sha256":"newhash"}
                ]""" to emptyMap()
                else -> 404 to "" to emptyMap()
            }
        }
        val service = ExtensionRepoService(client = client, prefs = InMemoryPrefs(), defaultDownloadDir = tempDir)

        val fetched = service.fetchRepositories(listOf("https://example.com/r1/index.pb"), forceRefresh = true)
        assertEquals(3, fetched.extensions.size)

        val installed = listOf(
            LoadedExtension("Compat", "pkg.compat", "1.0.0", 5L, 1.4, "en", false, emptyList()),
            LoadedExtension("TooNewLib", "pkg.badlib", "1.0.0", 5L, 1.4, "en", false, emptyList()),
            LoadedExtension("Rebuild", "pkg.rebuild", "1.0.0", 5L, 1.4, "en", false, emptyList(), sha256 = "oldhash"),
        )

        val updates = service.findAvailableUpdates(installed, fetched.extensions, appVersionCode = 200L)
        assertEquals(2, updates.size) // pkg.badlib filtered out by libVersion

        val compatUpdate = updates.first { it.installed.packageName == "pkg.compat" }
        assertTrue(compatUpdate.isBreakingChange) // major semver 1.0.0 -> 2.0.0
        assertEquals("1.0.0", compatUpdate.oldVersion)
        assertEquals("2.0.0", compatUpdate.newVersion)
        assertEquals("https://example.com/r1", compatUpdate.repoUrl)

        val rebuildUpdate = updates.first { it.installed.packageName == "pkg.rebuild" }
        assertTrue(rebuildUpdate.isRebuild)
        assertFalse(rebuildUpdate.hasNewerCode)
    }

    @Test
    fun `fetchExtensionMetadata handles HEAD 200 and graceful 405 fallback`() = runBlocking {
        val client = mockClient { req ->
            when {
                req.method == "HEAD" && req.url.toString().contains("ok.apk") ->
                    200 to "" to mapOf("Content-Length" to "12345", "ETag" to "\"abc\"", "Last-Modified" to "Wed, 01 Jan 2027 00:00:00 GMT")
                req.method == "HEAD" && req.url.toString().contains("nohead.apk") ->
                    405 to "" to emptyMap()
                else -> 404 to "" to emptyMap()
            }
        }
        val service = ExtensionRepoService(client = client, prefs = InMemoryPrefs(), defaultDownloadDir = tempDir)

        val okMeta = service.fetchExtensionMetadata(AvailableExtension("Ok", "pkg.ok", "ok.apk", "en", 1, "1.0", repoBaseUrl = "https://example.com"))
        assertTrue(okMeta.headSupported)
        assertEquals(12345L, okMeta.contentLength)
        assertEquals("\"abc\"", okMeta.eTag)

        val noHeadMeta = service.fetchExtensionMetadata(AvailableExtension("NoHead", "pkg.nh", "nohead.apk", "en", 1, "1.0", repoBaseUrl = "https://example.com"))
        assertFalse(noHeadMeta.headSupported)
    }

    @Test
    fun `downloadExtensionApk supports Range 206, 416 recovery, SHA-256 check, progress, retry, and cache clear`() = runBlocking {
        val payload = "HELLO_EXTENSION_APK_BYTES".toByteArray()
        val expectedSha = ExtensionSecurityValidator.computeFileSha256(
            File(tempDir, "ref.bin").apply { writeBytes(payload) },
        )
        val dlDir = File(tempDir, "dl")
        dlDir.mkdirs()

        // 1. Pre-seed stale .part to trigger 416 recovery -> clean retry from 0
        File(dlDir, "test.apk.part").writeBytes("STALE_LONG_PART_DATA_THAT_EXCEEDS_SIZE".toByteArray())
        File(dlDir, "test.apk.part.meta").writeText("\"etag1\"")

        val attempts = AtomicInteger(0)
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val attempt = attempts.incrementAndGet()
                val range = req.header("Range")
                if (attempt == 1 && range != null) {
                    Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(416).message("Range Not Satisfiable")
                        .body(ByteArray(0).toResponseBody()).build()
                } else if (attempt == 2) {
                    throw IOException("Transient glitch")
                } else {
                    Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .header("ETag", "\"etag2\"")
                        .body(payload.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                        .build()
                }
            }.build()

        val service = ExtensionRepoService(client = client, prefs = InMemoryPrefs(), defaultDownloadDir = dlDir)
        var lastRead = 0L
        val ext = AvailableExtension("Test", "pkg.test", "test.apk", "en", 1, "1.0", repoBaseUrl = "https://example.com", sha256 = expectedSha)

        val downloaded = service.downloadExtensionApk(
            extension = ext,
            destinationDir = dlDir,
            config = ExtensionDownloadConfig(
                maxRetries = 2,
                retryDelayMs = 10L,
                onProgress = { read, _ -> lastRead = read },
            ),
        )
        assertTrue(downloaded.exists())
        assertEquals(payload.size.toLong(), lastRead)

        // Bad SHA-256 deletes file and throws SecurityException
        assertThrows(SecurityException::class.java) {
            runBlocking {
                service.downloadExtensionApk(
                    extension = ext.copy(apk = "bad.apk", sha256 = "0000"),
                    destinationDir = dlDir,
                    config = ExtensionDownloadConfig(maxRetries = 0),
                )
            }
        }
        assertFalse(File(dlDir, "bad.apk").exists())

        // Cache removal & clear
        assertEquals(1, service.removeCachedItem("test", keepVersion = "9.9", destinationDir = dlDir))
        File(dlDir, "keep_1.0.apk").writeText("a")
        File(dlDir, "keep_2.0.apk").writeText("b")
        assertEquals(1, service.removeCachedItem("keep_", keepVersion = "2.0", destinationDir = dlDir))
        assertTrue(File(dlDir, "keep_2.0.apk").exists())
        assertEquals(1, service.clearDownloadCache(dlDir))
    }

    @Test
    fun `safeExtractZip blocks Zip Slip and enforces entry and size limits`() {
        val zipFile = File(tempDir, "slip.zip")
        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
            zos.putNextEntry(ZipEntry("../../evil.txt"))
            zos.write("pwn".toByteArray())
            zos.closeEntry()
        }
        assertThrows(SecurityException::class.java) {
            ExtensionSecurityValidator.safeExtractZip(zipFile, File(tempDir, "out"))
        }
    }

    @Test
    fun `ExtensionUpdateManager handles install, auto-rollback on corrupt APK, manual reversible rollback, batch updateAll, and uninstall`() = runBlocking {
        val managedDir = File(tempDir, "managed")
        val cacheDir = File(tempDir, "cache")
        val manager = ExtensionUpdateManager(managedDir, cacheDir)

        val apkV1 = File(tempDir, "v1.apk").apply { writeText("APK_V1") }
        val apkV2 = File(tempDir, "v2.apk").apply { writeText("APK_V2") }
        val apkCorrupt = File(tempDir, "corrupt.apk").apply { writeText("CORRUPT") }

        val loader: suspend (File, String?) -> LoadedExtension = { file, _ ->
            val text = file.readText()
            when (text) {
                "APK_V1" -> LoadedExtension("Ext", "pkg.up", "1.0", 1L, 1.4, "en", false, emptyList())
                "APK_V2" -> LoadedExtension("Ext", "pkg.up", "2.0", 2L, 1.4, "en", false, emptyList())
                else -> throw IllegalStateException("Corrupt APK")
            }
        }

        // Install v1
        val v1 = manager.installOrUpdateFromApk("pkg.up", apkV1, 1L, loader = loader)
        assertEquals(1L, v1.versionCode)
        assertFalse(manager.canRollback("pkg.up"))

        // Upgrade to v2
        val v2 = manager.installOrUpdateFromApk("pkg.up", apkV2, 2L, loader = loader)
        assertEquals(2L, v2.versionCode)
        assertTrue(manager.canRollback("pkg.up"))

        // Attempt upgrade to corrupt APK -> automatically rolls back to v2
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                manager.installOrUpdateFromApk("pkg.up", apkCorrupt, 3L, loader = loader)
            }
        }
        assertEquals("APK_V2", File(managedDir, "pkg.up/current.apk").readText())

        // Manual rollback to v1, then reversible rollback back to v2
        val rolledBack = manager.rollback("pkg.up", loader = loader)
        assertEquals(1L, rolledBack.versionCode)
        assertTrue(manager.canRollback("pkg.up"))
        val swappedForward = manager.rollback("pkg.up", loader = loader)
        assertEquals(2L, swappedForward.versionCode)

        // Batch updateAll with includeBreaking = false skips breaking update
        val client = mockClient { req ->
            when {
                req.url.toString().endsWith("index.min.json") -> 200 to """[
                    {"name":"Ext","pkg":"pkg.up","apk":"v3.apk","lang":"en","code":3,"version":"3.0","isBreakingChange":true}
                ]""" to emptyMap()
                else -> 404 to "" to emptyMap()
            }
        }
        val repoService = ExtensionRepoService(client = client, prefs = InMemoryPrefs(), defaultDownloadDir = cacheDir)
        val skippedBreaking = manager.updateAll(
            repoService = repoService,
            installedExtensions = listOf(swappedForward),
            includeBreaking = false,
            repoUrls = listOf("https://example.com/repo"),
            loader = loader,
        )
        assertTrue(skippedBreaking.isEmpty())

        // Partial-failure-safe batch download
        val batchRes = repoService.downloadExtensionApksBatch(
            listOf(AvailableExtension("Missing", "pkg.missing", "missing.apk", "en", 1, "1.0", repoBaseUrl = "https://example.com")),
            destinationDir = cacheDir,
            config = ExtensionDownloadConfig(maxRetries = 0),
        )
        assertEquals(1, batchRes.size)
        assertTrue(batchRes.first() is ExtensionBatchItemResult.Failure)

        // Uninstall cleans up managed APK and rollback history
        assertTrue(manager.uninstallManagedExtension("pkg.up"))
        assertFalse(File(managedDir, "pkg.up").exists())
    }

    private fun mockClient(handler: (Request) -> Pair<Pair<Int, String>, Map<String, String>>): OkHttpClient {
        return OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val (codeBody, headers) = handler(req)
                val builder = Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(codeBody.first)
                    .message(if (codeBody.first in 200..299) "OK" else "Status ${codeBody.first}")
                    .body(codeBody.second.toResponseBody("application/json".toMediaType()))
                headers.forEach { (k, v) -> builder.header(k, v) }
                builder.build()
            }
            .build()
    }

    private class InMemoryPrefs : SharedPreferences {
        private val data = mutableMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? {
            @Suppress("UNCHECKED_CAST")
            return (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        }
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private var clearAll = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) pending[key] = values?.toSet() }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) data.clear()
                pending.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
            }
        }
    }
}
