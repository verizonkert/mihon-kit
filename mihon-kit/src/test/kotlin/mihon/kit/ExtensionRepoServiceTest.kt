package mihon.kit

import android.content.SharedPreferences
import kotlinx.coroutines.runBlocking
import mihon.kit.model.AvailableExtension
import mihon.kit.model.ExtensionRepo
import mihon.kit.model.LoadedExtension
import mihon.kit.model.RepoHealthStatus
import mihon.kit.repo.ExtensionRepoService
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException

class ExtensionRepoServiceTest {

    private fun mockClient(handler: (String) -> Pair<Int, String>): OkHttpClient {
        return OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                val (code, body) = handler(url)
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code in 200..299) "OK" else "Error")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
    }

    private fun newService(
        client: OkHttpClient,
        prefs: SharedPreferences = InMemorySharedPreferences(),
    ): ExtensionRepoService = ExtensionRepoService(client = client, prefs = prefs)

    @Test
    fun `validateRepoUrl rejects invalid URLs and normalizes valid ones`() {
        val service = newService(mockClient { 404 to "" })

        assertThrows(IllegalArgumentException::class.java) { service.validateRepoUrl("") }
        assertThrows(IllegalArgumentException::class.java) { service.validateRepoUrl("not-a-url") }
        assertThrows(IllegalArgumentException::class.java) { service.validateRepoUrl("ftp://example.com/repo") }

        assertEquals(
            "https://raw.githubusercontent.com/keiyoushi/extensions/repo",
            service.validateRepoUrl("https://raw.githubusercontent.com/keiyoushi/extensions/repo/index.pb"),
        )
        assertEquals(
            "https://raw.githubusercontent.com/keiyoushi/extensions/repo",
            service.validateRepoUrl("https://raw.githubusercontent.com/keiyoushi/extensions/repo/index.min.json"),
        )
    }

    @Test
    fun `addRepo persistence across restarts preserves priority order`() = runBlocking {
        val prefs = InMemorySharedPreferences()
        val client = mockClient { url ->
            when {
                url.endsWith("repo1/repo.json") -> 200 to """{"meta":{"name":"Repo One","signingKeyFingerprint":"AAAA"}}"""
                url.endsWith("repo2/repo.json") -> 200 to """{"meta":{"name":"Repo Two","signingKeyFingerprint":"BBBB"}}"""
                else -> 404 to ""
            }
        }

        val service1 = newService(client, prefs)
        service1.addRepo("https://example.com/repo1", priority = 2)
        service1.addRepo("https://example.com/repo2", priority = 1)

        // Simulate app restart with a new ExtensionRepoService reading the same SharedPreferences
        val service2 = newService(client, prefs)
        val saved = service2.getSavedRepos()
        assertEquals(listOf("Repo Two", "Repo One"), saved.map { it.name })
        assertEquals(listOf(1, 2), saved.map { it.priority })

        // Re-prioritize repo1 ahead of repo2
        assertTrue(service2.setRepoPriority("https://example.com/repo1", priority = 0))
        assertEquals(listOf("Repo One", "Repo Two"), service2.getSavedRepos().map { it.name })
    }

    @Test
    fun `refreshAllRepos reports health and resolves duplicates by code then priority`() = runBlocking {
        val prefs = InMemorySharedPreferences()
        val client = mockClient { url ->
            when (url) {
                "https://example.com/r1/repo.json" -> 200 to """{"meta":{"name":"Primary","signingKeyFingerprint":"1111"}}"""
                "https://example.com/r2/repo.json" -> 200 to """{"meta":{"name":"Secondary","signingKeyFingerprint":"2222"}}"""
                "https://example.com/bad/repo.json" -> 200 to """{"meta":{"name":"Broken"}}"""
                "https://example.com/down/repo.json" -> 200 to """{"meta":{"name":"Down"}}"""
                "https://example.com/r1/index.min.json" -> 200 to """[
                    {"name":"SameCode","pkg":"ext.tie","apk":"r1.apk","lang":"en","code":10,"version":"1.0"},
                    {"name":"Older","pkg":"ext.upgrade","apk":"old.apk","lang":"en","code":5,"version":"1.5"}
                ]"""
                "https://example.com/r2/index.min.json" -> 200 to """[
                    {"name":"SameCode","pkg":"ext.tie","apk":"r2.apk","lang":"en","code":10,"version":"1.0"},
                    {"name":"Newer","pkg":"ext.upgrade","apk":"new.apk","lang":"en","code":9,"version":"1.9"}
                ]"""
                "https://example.com/bad/index.min.json", "https://example.com/bad/index.json" -> 200 to "{not-valid-json"
                "https://example.com/down/index.min.json", "https://example.com/down/index.json" -> 503 to "Service Unavailable"
                else -> 404 to ""
            }
        }

        val service = newService(client, prefs)
        service.addRepo("https://example.com/r1", priority = 0)
        service.addRepo("https://example.com/r2", priority = 1)
        service.addRepo("https://example.com/bad", priority = 2)
        service.addRepo("https://example.com/down", priority = 3)

        val refresh = service.refreshAllRepos()
        assertEquals(4, refresh.repoResults.size)

        val statuses = refresh.repoResults.associate { it.repo.name to it.status }
        assertEquals(RepoHealthStatus.HEALTHY, statuses["Primary"])
        assertEquals(RepoHealthStatus.HEALTHY, statuses["Secondary"])
        assertEquals(RepoHealthStatus.PARSE_ERROR, statuses["Broken"])
        assertEquals(RepoHealthStatus.INVALID_RESPONSE, statuses["Down"])

        val byPkg = refresh.extensions.associateBy { it.pkg }
        // Tie on code=10 -> Primary (priority 0) wins and carries Primary's fingerprint
        assertEquals("https://example.com/r1", byPkg["ext.tie"]?.repoBaseUrl)
        assertEquals("1111", byPkg["ext.tie"]?.repoSigningKeyFingerprint)

        // Higher code=9 wins over code=5
        assertEquals(9L, byPkg["ext.upgrade"]?.code)
        assertEquals("2222", byPkg["ext.upgrade"]?.repoSigningKeyFingerprint)
    }

    @Test
    fun `checkRepoHealth detects UNREACHABLE on IOException`() = runBlocking {
        val prefs = InMemorySharedPreferences()
        val failingClient = OkHttpClient.Builder()
            .addInterceptor { throw IOException("DNS resolution failed") }
            .build()
        val service = newService(failingClient, prefs)
        val health = service.checkRepoHealth(ExtensionRepo("https://unreachable.example", "Unreachable"))
        assertEquals(RepoHealthStatus.UNREACHABLE, health.status)
        assertNotNull(health.errorMessage)
    }

    @Test
    fun `findAvailableUpdates detects newer versionCode`() = runBlocking {
        val service = newService(mockClient { 404 to "" })
        val installed = listOf(
            LoadedExtension("Ext A", "pkg.a", "1.0", 10L, 1.4, "en", false, emptyList()),
            LoadedExtension("Ext B", "pkg.b", "2.0", 20L, 1.4, "en", false, emptyList()),
        )
        val available = listOf(
            AvailableExtension("Ext A", "pkg.a", "a.apk", "en", 12L, "1.2"),
            AvailableExtension("Ext B", "pkg.b", "b.apk", "en", 20L, "2.0"),
        )

        val updates = service.findAvailableUpdates(installed, available)
        assertEquals(1, updates.size)
        assertEquals("pkg.a", updates.first().installed.packageName)
        assertEquals(12L, updates.first().available.code)
        assertTrue(updates.first().hasNewerCode)
    }

    @Test
    fun `trust management tracks pins and revokes fingerprints`() = runBlocking {
        val prefs = InMemorySharedPreferences()
        val client = mockClient { url ->
            if (url.endsWith("repo.json")) {
                200 to """{"meta":{"name":"Trusted Repo","signingKeyFingerprint":"ABCDEF1234"}}"""
            } else {
                404 to ""
            }
        }
        val service = newService(client, prefs)
        service.addRepo("https://example.com/repo")

        assertTrue(service.isFingerprintTrusted("abcdef1234"))
        assertFalse(service.isFingerprintTrusted("deadbeef"))

        service.trustFingerprint("DEADBEEF")
        assertTrue(service.isFingerprintTrusted("deadbeef"))

        service.revokeFingerprint("deadbeef")
        assertFalse(service.isFingerprintTrusted("deadbeef"))

        assertTrue(service.updateRepoSigningFingerprint("https://example.com/repo", "9999"))
        assertEquals("9999", service.getSavedRepos().first().signingKeyFingerprint)
        assertTrue(service.isFingerprintTrusted("9999"))
    }

    private class InMemorySharedPreferences : SharedPreferences {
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
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {
                if (key != null) pending[key] = values?.toSet()
            }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (clearAll) data.clear()
                pending.forEach { (k, v) ->
                    if (v == null) data.remove(k) else data[k] = v
                }
            }
        }
    }
}
