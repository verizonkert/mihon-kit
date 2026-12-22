package mihon.kit

import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.SourceFactory
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import kotlinx.coroutines.runBlocking
import mihon.kit.loader.closeClassLoaderSafely
import mihon.kit.loader.formatDependencyErrorMessage
import mihon.kit.model.ExtensionCompatibility
import mihon.kit.model.ExtensionFailureReason
import mihon.kit.model.ExtensionLoadException
import mihon.kit.model.ExtensionRuntimeException
import mihon.kit.model.LoadedExtension
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.Closeable

class ExtensionRuntimeTest {

    @AfterEach
    fun tearDown() {
        MihonKit.unloadAllExtensions()
        MihonKit.clearLoadFailures()
    }

    @Test
    fun `compatibility detection accepts supported libVersion range and rejects unsupported`() {
        assertTrue(ExtensionCompatibility.isSupported(1.2))
        assertTrue(ExtensionCompatibility.isSupported(1.4))
        assertTrue(ExtensionCompatibility.isSupported(1.6))
        assertTrue(ExtensionCompatibility.isSupported(1.9))

        assertFalse(ExtensionCompatibility.isSupported(1.1))
        assertFalse(ExtensionCompatibility.isSupported(2.0))
        assertFalse(ExtensionCompatibility.isSupported(Double.NaN))

        val ex = assertThrows(ExtensionLoadException::class.java) {
            ExtensionCompatibility.validateOrThrow("eu.kanade.tachiyomi.extension.test", 2.5)
        }
        assertEquals(ExtensionFailureReason.UNSUPPORTED_LIB_VERSION, ex.failure.reason)
        assertEquals("eu.kanade.tachiyomi.extension.test", ex.failure.packageName)
    }

    @Test
    fun `lifecycle unloadExtension removes sources closes AutoCloseable and closes ClassLoader`() {
        val closeableLoader = TrackingCloseableClassLoader(javaClass.classLoader!!)
        val source = TrackingCloseableSource(id = 1001L, name = "TestSource")
        val ext = LoadedExtension(
            name = "Test Ext",
            packageName = "eu.kanade.tachiyomi.extension.test.one",
            versionName = "1.0",
            versionCode = 1L,
            libVersion = 1.4,
            lang = "en",
            isNsfw = false,
            sources = listOf(source),
        )

        MihonKit.registerLoadedExtensionForTesting(ext, closeableLoader)
        assertNotNull(MihonKit.getSource(1001L))
        assertEquals(1, MihonKit.getAllExtensions().size)

        val unloaded = MihonKit.unloadExtension(ext.packageName)
        assertTrue(unloaded)
        assertNull(MihonKit.getSource(1001L))
        assertTrue(MihonKit.getAllExtensions().isEmpty())
        assertTrue(source.closed, "AutoCloseable source should be closed on unload")
        assertTrue(closeableLoader.closed, "Closeable ClassLoader should be closed on unload")
        assertFalse(MihonKit.unloadExtension(ext.packageName))
    }

    @Test
    fun `instantiateSources supports single Source, SourceFactory, and relative class names`() {
        val loader = javaClass.classLoader!!
        val pkg = "mihon.kit"

        val single = MihonKit.instantiateSources(pkg, ".ExtensionRuntimeTest\$FakeSingleSource", loader)
        assertEquals(1, single.size)
        assertEquals(2001L, single.first().id)

        val multi = MihonKit.instantiateSources(pkg, FakeSourceFactory::class.java.name, loader)
        assertEquals(2, multi.size)
        assertEquals(listOf(3001L, 3002L), multi.map { it.id })
    }

    @Test
    fun `instantiateSources classifies invalid class and missing dependency with diagnostics`() {
        val loader = javaClass.classLoader!!
        val pkg = "mihon.kit"

        val invalidEx = assertThrows(ExtensionLoadException::class.java) {
            MihonKit.instantiateSources(pkg, NotASource::class.java.name, loader)
        }
        assertEquals(ExtensionFailureReason.INVALID_SOURCE_CLASS, invalidEx.failure.reason)

        val missingEx = assertThrows(ExtensionLoadException::class.java) {
            MihonKit.instantiateSources(pkg, "mihon.kit.NonExistentSourceClass", loader)
        }
        assertEquals(ExtensionFailureReason.MISSING_DEPENDENCY, missingEx.failure.reason)
        assertTrue(missingEx.failure.message.contains("Missing dependency class"))
    }

    @Test
    fun `classifyLoadThrowable and formatDependencyErrorMessage handle linkage and native errors`() {
        val linkage = MihonKit.classifyLoadThrowable(
            "pkg.a",
            "pkg.a.Source",
            NoSuchMethodError("missingMethod"),
        )
        assertEquals(ExtensionFailureReason.LINKAGE_ERROR, linkage.reason)
        assertTrue(linkage.message.contains("Incompatible source-api linkage"))

        val nativeErr = MihonKit.classifyLoadThrowable(
            "pkg.b",
            "pkg.b.Source",
            UnsatisfiedLinkError("libnative.so not found"),
        )
        assertEquals(ExtensionFailureReason.MISSING_DEPENDENCY, nativeErr.reason)
        assertTrue(nativeErr.message.contains("native library"))

        val msg = formatDependencyErrorMessage(NoClassDefFoundError("okhttp3/Foo"), "pkg.c.Source")
        assertTrue(msg.contains("Missing dependency class"))
    }

    @Test
    fun `runSourceCall isolates LinkageError into ExtensionRuntimeException`() {
        val loader = TrackingCloseableClassLoader(javaClass.classLoader!!)
        val brokenSource = BrokenLinkageSource(id = 4001L)
        val ext = LoadedExtension(
            name = "Broken Ext",
            packageName = "eu.kanade.tachiyomi.extension.broken",
            versionName = "1.0",
            versionCode = 1L,
            libVersion = 1.4,
            lang = "en",
            isNsfw = false,
            sources = listOf(brokenSource),
        )

        MihonKit.registerLoadedExtensionForTesting(ext, loader)

        val runtimeEx = assertThrows(ExtensionRuntimeException::class.java) {
            runBlocking {
                MihonKit.getPopularManga(4001L, page = 1)
            }
        }
        assertEquals(4001L, runtimeEx.sourceId)
        assertTrue(runtimeEx.message!!.contains("Extension linkage error"))
    }

    @Test
    fun `closeClassLoaderSafely handles null and Closeable`() {
        closeClassLoaderSafely(null)
        val loader = TrackingCloseableClassLoader(javaClass.classLoader!!)
        closeClassLoaderSafely(loader)
        assertTrue(loader.closed)
    }

    class TrackingCloseableClassLoader(parent: ClassLoader) : ClassLoader(parent), Closeable {
        var closed = false
        override fun close() {
            closed = true
        }
    }

    open class FakeSingleSource(
        override val id: Long = 2001L,
        override val name: String = "FakeSingle",
    ) : Source {
        override val lang: String = "en"
        override val supportsLatest: Boolean = false
        override suspend fun getPopularManga(page: Int) = MangasPage(emptyList(), false)
        override suspend fun getLatestUpdates(page: Int) = MangasPage(emptyList(), false)
        override suspend fun getSearchManga(page: Int, query: String, filters: FilterList) = MangasPage(emptyList(), false)
        override suspend fun getMangaUpdate(manga: SManga, chapters: List<SChapter>, fetchDetails: Boolean, fetchChapters: Boolean) =
            SMangaUpdate(manga, chapters)
        override suspend fun getPageList(chapter: SChapter) = emptyList<Page>()
    }

    class TrackingCloseableSource(id: Long, name: String) : FakeSingleSource(id, name), AutoCloseable {
        var closed = false
        override fun close() {
            closed = true
        }
    }

    class BrokenLinkageSource(id: Long) : FakeSingleSource(id, "BrokenLinkage") {
        override suspend fun getPopularManga(page: Int): MangasPage {
            throw NoSuchMethodError("eu.kanade.tachiyomi.source.OldApi.missing()")
        }
    }

    class FakeSourceFactory : SourceFactory {
        override fun createSources(): List<Source> = listOf(
            FakeSingleSource(3001L, "Factory1"),
            FakeSingleSource(3002L, "Factory2"),
        )
    }

    class NotASource
}
