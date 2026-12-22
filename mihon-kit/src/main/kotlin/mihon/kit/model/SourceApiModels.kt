package mihon.kit.model

import android.content.SharedPreferences
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.util.Locale

/**
 * Unified result wrapper for [mihon.kit.MihonKit] source operations.
 */
sealed interface SourceResult<out T> {
    data class Success<T>(val data: T) : SourceResult<T>
    data class Error(
        val cause: Throwable,
        val message: String = cause.message ?: cause::class.java.simpleName,
    ) : SourceResult<Nothing>

    fun getOrNull(): T? = (this as? Success)?.data
    fun exceptionOrNull(): Throwable? = (this as? Error)?.cause
}

inline fun <T, R> SourceResult<T>.map(transform: (T) -> R): SourceResult<R> = when (this) {
    is SourceResult.Success -> SourceResult.Success(transform(data))
    is SourceResult.Error -> this
}

/**
 * Describes the capabilities supported by a loaded [eu.kanade.tachiyomi.source.Source].
 */
data class SourceCapabilities(
    val sourceId: Long,
    val supportsLatest: Boolean,
    val supportsSearch: Boolean,
    val supportsFilters: Boolean,
    val isConfigurable: Boolean,
    val isHttpSource: Boolean,
    val isUnmetered: Boolean,
    val normalizedLang: String,
)

/**
 * Availability state of a source based on recent runtime calls.
 */
enum class SourceAvailability {
    UNKNOWN,
    AVAILABLE,
    DEGRADED,
    UNAVAILABLE,
}

/**
 * Runtime health and error tracking state for a specific source.
 */
data class SourceState(
    val sourceId: Long,
    val availability: SourceAvailability = SourceAvailability.UNKNOWN,
    val consecutiveFailures: Int = 0,
    val lastSuccessAt: Long? = null,
    val lastErrorAt: Long? = null,
    val lastErrorMessage: String? = null,
)

/**
 * Type-safe wrapper around a source's [SharedPreferences].
 */
class TypedSourcePreferences(private val prefs: SharedPreferences) {
    fun getString(key: String, default: String? = null): String? = prefs.getString(key, default)
    fun putString(key: String, value: String?) {
        prefs.edit().putString(key, value).apply()
    }

    fun getBoolean(key: String, default: Boolean = false): Boolean = prefs.getBoolean(key, default)
    fun putBoolean(key: String, value: Boolean) {
        prefs.edit().putBoolean(key, value).apply()
    }

    fun getInt(key: String, default: Int = 0): Int = prefs.getInt(key, default)
    fun putInt(key: String, value: Int) {
        prefs.edit().putInt(key, value).apply()
    }

    fun getLong(key: String, default: Long = 0L): Long = prefs.getLong(key, default)
    fun putLong(key: String, value: Long) {
        prefs.edit().putLong(key, value).apply()
    }

    fun getFloat(key: String, default: Float = 0f): Float = prefs.getFloat(key, default)
    fun putFloat(key: String, value: Float) {
        prefs.edit().putFloat(key, value).apply()
    }

    fun getStringSet(key: String, default: Set<String> = emptySet()): Set<String> =
        prefs.getStringSet(key, default) ?: default

    fun putStringSet(key: String, value: Set<String>) {
        prefs.edit().putStringSet(key, value).apply()
    }

    fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }

    fun clear() {
        prefs.edit().clear().apply()
    }
}

@Serializable
data class SerializedFilterEntry(
    val name: String,
    val type: String,
    val intValue: Int? = null,
    val boolValue: Boolean? = null,
    val stringValue: String? = null,
    val sortAscending: Boolean? = null,
    val children: List<SerializedFilterEntry> = emptyList(),
)

/**
 * Serializes and restores mutable [FilterList] states to/from JSON so apps can persist
 * user-selected extension filters across screens or restarts.
 */
object FilterSerializer {
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    fun serialize(filters: FilterList): String {
        val entries = filters.list.mapNotNull { toEntry(it) }
        return json.encodeToString(ListSerializer(SerializedFilterEntry.serializer()), entries)
    }

    fun restore(filters: FilterList, serializedJson: String): FilterList {
        if (serializedJson.isBlank()) return filters
        val entries = runCatching {
            json.decodeFromString(ListSerializer(SerializedFilterEntry.serializer()), serializedJson)
        }.getOrNull() ?: return filters

        val byKey = entries.associateBy { "${it.type}:${it.name}" }
        filters.list.forEach { filter ->
            applyEntry(filter, byKey)
        }
        return filters
    }

    private fun toEntry(filter: Any?): SerializedFilterEntry? = when (filter) {
        is Filter.Select<*> -> SerializedFilterEntry(filter.name, "select", intValue = filter.state)
        is Filter.Text -> SerializedFilterEntry(filter.name, "text", stringValue = filter.state)
        is Filter.CheckBox -> SerializedFilterEntry(filter.name, "checkbox", boolValue = filter.state)
        is Filter.TriState -> SerializedFilterEntry(filter.name, "tristate", intValue = filter.state)
        is Filter.Sort -> SerializedFilterEntry(
            name = filter.name,
            type = "sort",
            intValue = filter.state?.index,
            sortAscending = filter.state?.ascending,
        )
        is Filter.Group<*> -> SerializedFilterEntry(
            name = filter.name,
            type = "group",
            children = filter.state.mapNotNull { toEntry(it) },
        )
        else -> null
    }

    private fun applyEntry(filter: Any?, byKey: Map<String, SerializedFilterEntry>) {
        when (filter) {
            is Filter.Select<*> -> {
                val entry = byKey["select:${filter.name}"] ?: return
                val idx = entry.intValue ?: return
                if (idx in filter.values.indices) filter.state = idx
            }
            is Filter.Text -> {
                val entry = byKey["text:${filter.name}"] ?: return
                entry.stringValue?.let { filter.state = it }
            }
            is Filter.CheckBox -> {
                val entry = byKey["checkbox:${filter.name}"] ?: return
                entry.boolValue?.let { filter.state = it }
            }
            is Filter.TriState -> {
                val entry = byKey["tristate:${filter.name}"] ?: return
                val state = entry.intValue ?: return
                if (state in Filter.TriState.STATE_IGNORE..Filter.TriState.STATE_EXCLUDE) {
                    filter.state = state
                }
            }
            is Filter.Sort -> {
                val entry = byKey["sort:${filter.name}"] ?: return
                val idx = entry.intValue
                val asc = entry.sortAscending
                if (idx != null && asc != null && idx in filter.values.indices) {
                    filter.state = Filter.Sort.Selection(idx, asc)
                }
            }
            is Filter.Group<*> -> {
                val entry = byKey["group:${filter.name}"] ?: return
                val childMap = entry.children.associateBy { "${it.type}:${it.name}" }
                filter.state.forEach { child -> applyEntry(child, childMap) }
            }
        }
    }
}

/**
 * Utility helpers for normalizing source languages, manga metadata, and chapter lists.
 */
object SourceDataUtils {
    fun normalizeLanguage(lang: String?): String {
        val clean = lang?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return when {
            clean.isEmpty() -> "other"
            clean == "multi" || clean == "all" -> "all"
            else -> clean.replace('_', '-')
        }
    }

    fun normalizeMangaMetadata(manga: SManga): SManga {
        return manga.copy().apply {
            title = title.trim()
            author = author?.trim()?.takeIf { it.isNotEmpty() }
            artist = artist?.trim()?.takeIf { it.isNotEmpty() }
            description = description?.trim()?.takeIf { it.isNotEmpty() }
            genre = genre
                ?.split(",")
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.distinct()
                ?.joinToString(", ")
                ?.takeIf { it.isNotEmpty() }
        }
    }

    fun deduplicateAndSortChapters(
        chapters: List<SChapter>,
        descending: Boolean = true,
    ): List<SChapter> {
        val unique = chapters.distinctBy { it.url }
        return if (descending) {
            unique.sortedByDescending { it.chapter_number }
        } else {
            unique.sortedBy { it.chapter_number }
        }
    }
}
