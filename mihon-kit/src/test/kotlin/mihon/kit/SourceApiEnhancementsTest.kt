package mihon.kit

import android.content.SharedPreferences
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.UnmeteredSource
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import kotlinx.coroutines.runBlocking
import mihon.kit.model.FilterSerializer
import mihon.kit.model.LoadedExtension
import mihon.kit.model.SourceAvailability
import mihon.kit.model.SourceDataUtils
import mihon.kit.model.SourceResult
import mihon.kit.model.TypedSourcePreferences
import mihon.kit.model.map
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SourceApiEnhancementsTest {

    @AfterEach
    fun tearDown() {
        MihonKit.unloadAllExtensions()
    }

    @Test
    fun `SourceResult wraps success and error states and validates page`() = runBlocking {
        val source = StubSource(id = 7001L, shouldFail = false)
        registerSource(source, "pkg.stub")

        val ok = MihonKit.getPopularMangaResult(7001L, page = 1)
        assertTrue(ok is SourceResult.Success)
        assertEquals(1, ok.getOrNull()?.mangas?.size)
        assertEquals(1, ok.map { it.mangas.size }.getOrNull())

        val badPage = MihonKit.getPopularMangaResult(7001L, page = 0)
        assertTrue(badPage is SourceResult.Error)
        assertTrue(badPage.exceptionOrNull() is IllegalArgumentException)
    }

    @Test
    fun `SourceState transitions from UNKNOWN to AVAILABLE, DEGRADED, and UNAVAILABLE`() = runBlocking {
        val source = StubSource(id = 7002L, shouldFail = false)
        registerSource(source, "pkg.state")

        assertEquals(SourceAvailability.UNKNOWN, MihonKit.getSourceState(7002L).availability)

        MihonKit.getPopularMangaResult(7002L, 1)
        assertEquals(SourceAvailability.AVAILABLE, MihonKit.getSourceState(7002L).availability)

        source.shouldFail = true
        MihonKit.getPopularMangaResult(7002L, 1)
        assertEquals(SourceAvailability.DEGRADED, MihonKit.getSourceState(7002L).availability)
        assertEquals(1, MihonKit.getSourceState(7002L).consecutiveFailures)

        MihonKit.getPopularMangaResult(7002L, 1)
        MihonKit.getPopularMangaResult(7002L, 1)
        assertEquals(SourceAvailability.UNAVAILABLE, MihonKit.getSourceState(7002L).availability)
        assertEquals(3, MihonKit.getSourceState(7002L).consecutiveFailures)

        source.shouldFail = false
        MihonKit.getPopularMangaResult(7002L, 1)
        assertEquals(SourceAvailability.AVAILABLE, MihonKit.getSourceState(7002L).availability)
        assertEquals(0, MihonKit.getSourceState(7002L).consecutiveFailures)
    }

    @Test
    fun `getSourceCapabilities inspects interfaces and normalizes language`() {
        val source = StubSource(id = 7003L, lang = "EN_US", supportsLatest = true, hasFilters = true)
        registerSource(source, "pkg.caps")

        val caps = MihonKit.getSourceCapabilities(7003L)
        assertNotNull(caps)
        assertTrue(caps!!.supportsLatest)
        assertTrue(caps.supportsFilters)
        assertTrue(caps.isUnmetered)
        assertFalse(caps.isConfigurable)
        assertEquals("en-us", caps.normalizedLang)
        assertEquals("en-us", MihonKit.getNormalizedSourceLanguage(7003L))
        assertNull(MihonKit.getSourceCapabilities(999999L))
    }

    @Test
    fun `getMangaUpdateResult normalizes metadata and deduplicates chapters`() = runBlocking {
        val source = StubSource(id = 7004L)
        registerSource(source, "pkg.update")

        val result = MihonKit.getMangaUpdateResult(
            sourceId = 7004L,
            manga = SManga.create(),
            normalizeMetadata = true,
            deduplicateChapters = true,
        )
        val update = result.getOrNull()!!
        assertEquals("Solo Leveling", update.manga.title)
        assertEquals("Action, Fantasy", update.manga.genre)
        assertNull(update.manga.author) // blank trimmed to null
        assertEquals(listOf(2f, 1f), update.chapters.map { it.chapter_number })
    }

    @Test
    fun `FilterSerializer serializes and restores all filter types`() {
        val filters = createSampleFilters()
        (filters[0] as Filter.Text).state = "solo"
        (filters[1] as Filter.CheckBox).state = true
        (filters[2] as Filter.Select<*>).state = 1
        (filters[3] as Filter.TriState).state = Filter.TriState.STATE_INCLUDE
        (filters[4] as Filter.Sort).state = Filter.Sort.Selection(1, false)
        @Suppress("UNCHECKED_CAST")
        val group = filters[5] as Filter.Group<Filter<*>>
        (group.state[0] as Filter.CheckBox).state = true

        val json = MihonKit.serializeFilters(filters)

        val fresh = createSampleFilters()
        MihonKit.restoreFilters(fresh, json)

        assertEquals("solo", (fresh[0] as Filter.Text).state)
        assertEquals(true, (fresh[1] as Filter.CheckBox).state)
        assertEquals(1, (fresh[2] as Filter.Select<*>).state)
        assertEquals(Filter.TriState.STATE_INCLUDE, (fresh[3] as Filter.TriState).state)
        assertEquals(Filter.Sort.Selection(1, false), (fresh[4] as Filter.Sort).state)
        @Suppress("UNCHECKED_CAST")
        val restoredGroup = fresh[5] as Filter.Group<Filter<*>>
        assertEquals(true, (restoredGroup.state[0] as Filter.CheckBox).state)
    }

    @Test
    fun `TypedSourcePreferences reads and writes typed values`() {
        val typed = TypedSourcePreferences(InMemoryPrefs())
        typed.putString("mirror", "https://mirror.test")
        typed.putBoolean("hq", true)
        typed.putInt("retries", 3)
        typed.putLong("ts", 123456L)
        typed.putFloat("scale", 1.5f)
        typed.putStringSet("tags", setOf("a", "b"))

        assertEquals("https://mirror.test", typed.getString("mirror"))
        assertTrue(typed.getBoolean("hq"))
        assertEquals(3, typed.getInt("retries"))
        assertEquals(123456L, typed.getLong("ts"))
        assertEquals(1.5f, typed.getFloat("scale"))
        assertEquals(setOf("a", "b"), typed.getStringSet("tags"))
    }

    @Test
    fun `normalizeLanguage handles blank, multi, and underscores`() {
        assertEquals("other", SourceDataUtils.normalizeLanguage(""))
        assertEquals("all", SourceDataUtils.normalizeLanguage("MULTI"))
        assertEquals("pt-br", SourceDataUtils.normalizeLanguage("pt_BR"))
    }

    private fun registerSource(source: Source, pkg: String) {
        val ext = LoadedExtension(
            name = source.name,
            packageName = pkg,
            versionName = "1.0",
            versionCode = 1L,
            libVersion = 1.4,
            lang = source.lang,
            isNsfw = false,
            sources = listOf(source),
        )
        MihonKit.registerLoadedExtensionForTesting(ext, javaClass.classLoader!!)
    }

    private fun createSampleFilters(): FilterList {
        class TextF : Filter.Text("Author")
        class CheckF : Filter.CheckBox("Completed")
        class SelectF : Filter.Select<String>("Type", arrayOf("All", "Manga"))
        class TriF : Filter.TriState("Action")
        class SortF : Filter.Sort("Sort", arrayOf("Popular", "Latest"))
        class GroupF : Filter.Group<Filter<*>>("Tags", listOf(CheckF()))
        return FilterList(TextF(), CheckF(), SelectF(), TriF(), SortF(), GroupF())
    }

    private class StubSource(
        override val id: Long,
        override val lang: String = "en",
        override val supportsLatest: Boolean = false,
        private val hasFilters: Boolean = false,
        var shouldFail: Boolean = false,
    ) : Source, UnmeteredSource {
        override val name: String = "Stub"

        override fun getFilterList(): FilterList =
            if (hasFilters) FilterList(Filter.Header("H")) else FilterList()

        override suspend fun getPopularManga(page: Int): MangasPage {
            if (shouldFail) throw IllegalStateException("Network down")
            return MangasPage(listOf(SManga.create().apply { title = "M1"; url = "/m1" }), false)
        }

        override suspend fun getLatestUpdates(page: Int): MangasPage = getPopularManga(page)
        override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage = getPopularManga(page)

        override suspend fun getMangaUpdate(
            manga: SManga,
            chapters: List<SChapter>,
            fetchDetails: Boolean,
            fetchChapters: Boolean,
        ): SMangaUpdate {
            val m = SManga.create().apply {
                url = "/solo"
                title = "  Solo Leveling  "
                author = "   "
                genre = "Action, Fantasy, Action, "
            }
            val c1 = SChapter.create().apply { url = "/c1"; name = "Ch 1"; chapter_number = 1f }
            val c1Dup = SChapter.create().apply { url = "/c1"; name = "Ch 1 dup"; chapter_number = 1f }
            val c2 = SChapter.create().apply { url = "/c2"; name = "Ch 2"; chapter_number = 2f }
            return SMangaUpdate(m, listOf(c1, c1Dup, c2))
        }

        override suspend fun getPageList(chapter: SChapter): List<Page> = emptyList()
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
