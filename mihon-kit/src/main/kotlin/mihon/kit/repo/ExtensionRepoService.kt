package mihon.kit.repo

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import mihon.kit.MihonKit
import mihon.kit.model.AvailableExtension
import mihon.kit.model.ExtensionRepo
import mihon.kit.model.ExtensionRepoDto
import mihon.kit.model.ExtensionUpdateInfo
import mihon.kit.model.LoadedExtension
import mihon.kit.model.RepoCatalogRefreshResult
import mihon.kit.model.RepoHealthStatus
import mihon.kit.model.RepoRefreshResult
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Service to manage and fetch online extension catalogs and extension repositories,
 * matching Mihon's repository specification with URL validation, priority ordering,
 * health diagnostics, update detection, and trusted fingerprint management.
 */
class ExtensionRepoService private constructor(
    private val client: OkHttpClient,
    private val json: Json,
    private val prefs: SharedPreferences,
    private val defaultDownloadDirProvider: () -> File,
) {

    constructor(
        context: Context,
        client: OkHttpClient = MihonKit.getOkHttpClient(),
        json: Json = Json {
            ignoreUnknownKeys = true
            isLenient = true
            explicitNulls = false
        },
    ) : this(
        client = client,
        json = json,
        prefs = context.getSharedPreferences("mihon_extension_repos", Context.MODE_PRIVATE),
        defaultDownloadDirProvider = { File(context.cacheDir, "extension_apks") },
    )

    internal constructor(
        client: OkHttpClient,
        prefs: SharedPreferences,
        defaultDownloadDir: File = File("build/tmp/extension_apks"),
        json: Json = Json {
            ignoreUnknownKeys = true
            isLenient = true
            explicitNulls = false
        },
    ) : this(
        client = client,
        json = json,
        prefs = prefs,
        defaultDownloadDirProvider = { defaultDownloadDir },
    )

    private val legacyReposKey = "saved_repos"
    private val orderedReposKey = "saved_repos_ordered"
    private val trustedFingerprintsKey = "trusted_fingerprints"

    /**
     * Validates that [rawUrl] is a well-formed `http` or `https` URL and returns its normalized base URL.
     *
     * @throws IllegalArgumentException if [rawUrl] is blank, malformed, or uses an unsupported scheme.
     */
    fun validateRepoUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        require(trimmed.isNotEmpty()) { "Repository URL must not be blank." }
        val parsed = trimmed.toHttpUrlOrNull()
            ?: throw IllegalArgumentException("Invalid repository URL: '$rawUrl'")
        require(parsed.scheme == "https" || parsed.scheme == "http") {
            "Repository URL must use http or https: '$rawUrl'"
        }
        return normalizeRepoUrl(trimmed)
    }

    /**
     * Resolves and normalizes repository URL to its root base URL.
     * E.g.
     * `https://raw.githubusercontent.com/keiyoushi/extensions/repo/index.min.json` -> `https://raw.githubusercontent.com/keiyoushi/extensions/repo`
     */
    fun normalizeRepoUrl(rawUrl: String): String {
        var url = rawUrl.trim()
        if (url.endsWith("/")) {
            url = url.dropLast(1)
        }
        val suffixesToRemove = listOf(
            "/index.min.json",
            "/index.json",
            "/index.pb",
            "/repo.json",
            "/meta/repo.json",
        )
        for (suffix in suffixesToRemove) {
            if (url.endsWith(suffix, ignoreCase = true)) {
                url = url.substring(0, url.length - suffix.length)
                break
            }
        }
        return url
    }

    /**
     * Fetches metadata for a repository (from `repo.json` or `meta/repo.json`).
     *
     * @param requireReachable If `true`, throws [IllegalStateException] when `repo.json` cannot be fetched.
     */
    suspend fun fetchRepoDetails(
        rawUrl: String,
        requireReachable: Boolean = false,
    ): ExtensionRepo = withContext(Dispatchers.IO) {
        val baseUrl = validateRepoUrl(rawUrl)

        val repoJsonUrls = listOf(
            "$baseUrl/repo.json",
            "$baseUrl/meta/repo.json",
        )

        var lastException: Exception? = null
        var lastHttpCode: Int? = null

        for (targetUrl in repoJsonUrls) {
            try {
                val req = Request.Builder().url(targetUrl).build()
                client.newCall(req).execute().use { response ->
                    if (response.isSuccessful) {
                        val body = response.body.string()
                        val dto = json.decodeFromString<ExtensionRepoDto>(body)
                        val meta = dto.meta
                        val name = meta?.name ?: meta?.shortName ?: baseUrl.substringAfterLast("/")
                        return@withContext ExtensionRepo(
                            baseUrl = baseUrl,
                            name = name,
                            shortName = meta?.shortName,
                            website = meta?.website,
                            signingKeyFingerprint = meta?.signingKeyFingerprint?.trim()?.lowercase(),
                        )
                    } else {
                        lastHttpCode = response.code
                    }
                }
            } catch (e: Exception) {
                lastException = e
            }
        }

        if (requireReachable) {
            throw IllegalStateException(
                "Repository metadata unreachable at $baseUrl (HTTP ${lastHttpCode ?: "N/A"}): ${lastException?.message ?: "No repo.json found"}",
                lastException,
            )
        }

        val fallbackName = baseUrl.substringAfterLast("/").ifEmpty { baseUrl }
        ExtensionRepo(
            baseUrl = baseUrl,
            name = fallbackName,
        )
    }

    /**
     * Retrieves all saved extension repositories ordered by [ExtensionRepo.priority] ascending
     * (lower number = higher precedence).
     */
    fun getSavedRepos(): List<ExtensionRepo> {
        val orderedJson = prefs.getString(orderedReposKey, null)
        if (!orderedJson.isNullOrBlank()) {
            val parsed = runCatching {
                json.decodeFromString(ListSerializer(ExtensionRepo.serializer()), orderedJson)
            }.getOrNull()
            if (parsed != null) {
                return parsed.sortedBy { it.priority }
            }
        }

        // Migrate legacy unordered StringSet if present
        val rawSet = prefs.getStringSet(legacyReposKey, emptySet()) ?: emptySet()
        return rawSet.mapNotNull { serialized ->
            runCatching { json.decodeFromString<ExtensionRepo>(serialized) }.getOrNull()
        }.mapIndexed { index, repo ->
            repo.copy(priority = index)
        }.also { migrated ->
            if (migrated.isNotEmpty()) {
                saveRepos(migrated)
            }
        }
    }

    /**
     * Adds an extension repository after validating its URL and fetching its details.
     *
     * @param rawUrl Repository base URL or index/metadata URL.
     * @param priority Optional explicit priority (lower = higher precedence). Defaults to appending at the end.
     * @param requireReachable If `true`, fails when `repo.json` cannot be reached.
     */
    suspend fun addRepo(
        rawUrl: String,
        priority: Int? = null,
        requireReachable: Boolean = false,
    ): ExtensionRepo = withContext(Dispatchers.IO) {
        val fetched = fetchRepoDetails(rawUrl, requireReachable = requireReachable)
        val existingList = getSavedRepos()
        val existing = existingList.firstOrNull { it.baseUrl.equals(fetched.baseUrl, ignoreCase = true) }
        val resolvedPriority = priority ?: existing?.priority ?: ((existingList.maxOfOrNull { it.priority } ?: -1) + 1)

        val repo = fetched.copy(
            priority = resolvedPriority,
            enabled = existing?.enabled ?: true,
        )
        val updated = existingList
            .filterNot { it.baseUrl.equals(repo.baseUrl, ignoreCase = true) }
            .plus(repo)
            .sortedBy { it.priority }

        saveRepos(updated)
        repo.signingKeyFingerprint?.let { trustFingerprint(it) }
        repo
    }

    /**
     * Removes an extension repository by URL.
     *
     * @return `true` if a matching repository was removed, `false` otherwise.
     */
    fun removeRepo(baseUrl: String): Boolean {
        val normalized = normalizeRepoUrl(baseUrl)
        val current = getSavedRepos()
        val updated = current.filterNot { it.baseUrl.equals(normalized, ignoreCase = true) }
        if (updated.size == current.size) return false
        saveRepos(updated)
        return true
    }

    /**
     * Updates the [priority] of a saved repository (lower number = higher precedence).
     *
     * @return `true` if the repository was found and updated.
     */
    fun setRepoPriority(baseUrl: String, priority: Int): Boolean {
        val normalized = normalizeRepoUrl(baseUrl)
        val current = getSavedRepos()
        var found = false
        val updated = current.map { repo ->
            if (repo.baseUrl.equals(normalized, ignoreCase = true)) {
                found = true
                repo.copy(priority = priority)
            } else {
                repo
            }
        }.sortedBy { it.priority }
        if (found) saveRepos(updated)
        return found
    }

    /**
     * Enables or disables a saved repository without removing it.
     */
    fun setRepoEnabled(baseUrl: String, enabled: Boolean): Boolean {
        val normalized = normalizeRepoUrl(baseUrl)
        val current = getSavedRepos()
        var found = false
        val updated = current.map { repo ->
            if (repo.baseUrl.equals(normalized, ignoreCase = true)) {
                found = true
                repo.copy(enabled = enabled)
            } else {
                repo
            }
        }
        if (found) saveRepos(updated)
        return found
    }

    private fun saveRepos(repos: List<ExtensionRepo>) {
        val sorted = repos.sortedBy { it.priority }
        val orderedJson = json.encodeToString(ListSerializer(ExtensionRepo.serializer()), sorted)
        val serializedSet = sorted.map { json.encodeToString(ExtensionRepo.serializer(), it) }.toSet()
        prefs.edit()
            .putString(orderedReposKey, orderedJson)
            .putStringSet(legacyReposKey, serializedSet)
            .apply()
    }

    /**
     * Checks the health and reachability of a repository by querying its catalog index.
     */
    suspend fun checkRepoHealth(repo: ExtensionRepo): RepoRefreshResult = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        try {
            val items = fetchRepoCatalog(repo)
            RepoRefreshResult(
                repo = repo.copy(lastRefreshedAt = now),
                status = RepoHealthStatus.HEALTHY,
                extensionCount = items.size,
                refreshedAt = now,
            )
        } catch (e: HttpStatusException) {
            RepoRefreshResult(
                repo = repo,
                status = RepoHealthStatus.INVALID_RESPONSE,
                errorMessage = e.message,
                refreshedAt = now,
            )
        } catch (e: SerializationException) {
            RepoRefreshResult(
                repo = repo,
                status = RepoHealthStatus.PARSE_ERROR,
                errorMessage = e.message,
                refreshedAt = now,
            )
        } catch (e: IllegalArgumentException) {
            RepoRefreshResult(
                repo = repo,
                status = RepoHealthStatus.PARSE_ERROR,
                errorMessage = e.message,
                refreshedAt = now,
            )
        } catch (e: IOException) {
            RepoRefreshResult(
                repo = repo,
                status = RepoHealthStatus.UNREACHABLE,
                errorMessage = e.message,
                refreshedAt = now,
            )
        } catch (e: Exception) {
            RepoRefreshResult(
                repo = repo,
                status = RepoHealthStatus.UNREACHABLE,
                errorMessage = e.message,
                refreshedAt = now,
            )
        }
    }

    /**
     * Fetches all available extensions from a given repository's `index.min.json` (or `index.json`).
     */
    suspend fun fetchRepoCatalog(repo: ExtensionRepo): List<AvailableExtension> = withContext(Dispatchers.IO) {
        val baseUrl = repo.baseUrl.trimEnd('/')
        val indexUrls = listOf(
            "$baseUrl/index.min.json",
            "$baseUrl/index.json",
        )

        var lastError: Exception? = null

        for (indexUrl in indexUrls) {
            try {
                val req = Request.Builder().url(indexUrl).build()
                client.newCall(req).execute().use { response ->
                    if (!response.isSuccessful) {
                        lastError = HttpStatusException(response.code, indexUrl)
                        return@use
                    }

                    val body = response.body.string()
                    val jsonElement = json.parseToJsonElement(body)
                    val array = jsonElement.jsonArray

                    return@withContext array.mapNotNull { element ->
                        runCatching {
                            val item = json.decodeFromJsonElement<AvailableExtension>(element)
                            item.copy(
                                repoBaseUrl = baseUrl,
                                repoSigningKeyFingerprint = repo.signingKeyFingerprint,
                            )
                        }.getOrNull()
                    }
                }
            } catch (e: Exception) {
                lastError = e
            }
        }

        throw lastError ?: IllegalStateException("Failed to fetch catalog from $baseUrl")
    }

    /**
     * Refreshes all enabled saved repositories, returning deduplicated extensions and per-repo health/error reports.
     *
     * Duplicate resolution: highest [AvailableExtension.code] wins; ties are broken by repository
     * [ExtensionRepo.priority] (lower number = higher precedence).
     */
    suspend fun refreshAllRepos(): RepoCatalogRefreshResult = withContext(Dispatchers.IO) {
        val saved = getSavedRepos()
        val enabledRepos = saved.filter { it.enabled }.sortedBy { it.priority }
        val repoPriorityMap = enabledRepos.associate { it.baseUrl to it.priority }

        val allAvailable = mutableListOf<AvailableExtension>()
        val results = mutableListOf<RepoRefreshResult>()
        val updatedSaved = saved.toMutableList()

        for (repo in enabledRepos) {
            val now = System.currentTimeMillis()
            val result = try {
                val items = fetchRepoCatalog(repo)
                allAvailable.addAll(items)
                val idx = updatedSaved.indexOfFirst { it.baseUrl == repo.baseUrl }
                if (idx >= 0) {
                    updatedSaved[idx] = updatedSaved[idx].copy(lastRefreshedAt = now)
                }
                RepoRefreshResult(
                    repo = repo.copy(lastRefreshedAt = now),
                    status = RepoHealthStatus.HEALTHY,
                    extensionCount = items.size,
                    refreshedAt = now,
                )
            } catch (e: HttpStatusException) {
                RepoRefreshResult(repo, RepoHealthStatus.INVALID_RESPONSE, errorMessage = e.message, refreshedAt = now)
            } catch (e: SerializationException) {
                RepoRefreshResult(repo, RepoHealthStatus.PARSE_ERROR, errorMessage = e.message, refreshedAt = now)
            } catch (e: IllegalArgumentException) {
                RepoRefreshResult(repo, RepoHealthStatus.PARSE_ERROR, errorMessage = e.message, refreshedAt = now)
            } catch (e: Exception) {
                RepoRefreshResult(repo, RepoHealthStatus.UNREACHABLE, errorMessage = e.message, refreshedAt = now)
            }
            results.add(result)
        }

        if (enabledRepos.isNotEmpty()) {
            saveRepos(updatedSaved)
        }

        val deduplicated = allAvailable
            .groupBy { it.pkg }
            .values
            .mapNotNull { group ->
                group.minWithOrNull(
                    compareByDescending<AvailableExtension> { it.code }
                        .thenBy { repoPriorityMap[it.repoBaseUrl] ?: Int.MAX_VALUE },
                )
            }

        RepoCatalogRefreshResult(
            extensions = deduplicated,
            repoResults = results,
        )
    }

    /**
     * Fetches available extensions from ALL enabled saved repositories, deduplicating by package name
     * (favoring higher version code, with ties broken by repository priority).
     */
    suspend fun fetchAllAvailableExtensions(): List<AvailableExtension> {
        return refreshAllRepos().extensions
    }

    /**
     * Compares [installedExtensions] against [availableExtensions] (or fetches from saved repos if null)
     * and returns entries where a newer `versionCode` is available.
     */
    suspend fun findAvailableUpdates(
        installedExtensions: List<LoadedExtension> = MihonKit.getAllExtensions(),
        availableExtensions: List<AvailableExtension>? = null,
    ): List<ExtensionUpdateInfo> = withContext(Dispatchers.IO) {
        val catalog = availableExtensions ?: fetchAllAvailableExtensions()
        val byPkg = catalog.associateBy { it.pkg }
        installedExtensions.mapNotNull { installed ->
            val available = byPkg[installed.packageName] ?: return@mapNotNull null
            if (available.code > installed.versionCode) {
                ExtensionUpdateInfo(installed = installed, available = available, hasNewerCode = true)
            } else {
                null
            }
        }
    }

    // =========================================================================
    // Repository Trust Management (SHA-256 Fingerprints)
    // =========================================================================

    /**
     * Adds a SHA-256 certificate [fingerprint] to the trusted allowlist.
     */
    fun trustFingerprint(fingerprint: String) {
        val clean = fingerprint.trim().lowercase()
        if (clean.isEmpty()) return
        val updated = getTrustedFingerprints() + clean
        prefs.edit().putStringSet(trustedFingerprintsKey, updated).apply()
    }

    /**
     * Removes a SHA-256 certificate [fingerprint] from the trusted allowlist.
     */
    fun revokeFingerprint(fingerprint: String) {
        val clean = fingerprint.trim().lowercase()
        val updated = getTrustedFingerprints() - clean
        prefs.edit().putStringSet(trustedFingerprintsKey, updated).apply()
    }

    /**
     * Returns all trusted SHA-256 fingerprints (lowercase hex).
     */
    fun getTrustedFingerprints(): Set<String> {
        return prefs.getStringSet(trustedFingerprintsKey, emptySet())
            ?.map { it.trim().lowercase() }
            ?.toSet()
            ?: emptySet()
    }

    /**
     * Returns `true` if [fingerprint] is in the trusted allowlist or matches a saved repo's pinned key.
     */
    fun isFingerprintTrusted(fingerprint: String?): Boolean {
        val clean = fingerprint?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return false
        if (clean in getTrustedFingerprints()) return true
        return getSavedRepos().any { it.signingKeyFingerprint?.equals(clean, ignoreCase = true) == true }
    }

    /**
     * Updates or clears the pinned [signingKeyFingerprint] for a saved repository.
     */
    fun updateRepoSigningFingerprint(baseUrl: String, fingerprint: String?): Boolean {
        val normalized = normalizeRepoUrl(baseUrl)
        val cleanFp = fingerprint?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val current = getSavedRepos()
        var found = false
        val updated = current.map { repo ->
            if (repo.baseUrl.equals(normalized, ignoreCase = true)) {
                found = true
                repo.copy(signingKeyFingerprint = cleanFp)
            } else {
                repo
            }
        }
        if (found) {
            saveRepos(updated)
            if (cleanFp != null) trustFingerprint(cleanFp)
        }
        return found
    }

    /**
     * Downloads an available extension APK file to local cache/directory for loading or installation.
     */
    suspend fun downloadExtensionApk(
        extension: AvailableExtension,
        destinationDir: File = defaultDownloadDirProvider(),
    ): File = withContext(Dispatchers.IO) {
        if (!destinationDir.exists()) {
            destinationDir.mkdirs()
        }

        val destinationFile = File(destinationDir, extension.apk)
        val downloadUrl = extension.apkUrl

        val req = Request.Builder().url(downloadUrl).build()
        client.newCall(req).execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("Failed to download APK from $downloadUrl (HTTP ${response.code})")
            }

            val body = response.body
            body.byteStream().use { input ->
                FileOutputStream(destinationFile).use { output ->
                    input.copyTo(output)
                }
            }
        }

        destinationFile
    }

    private class HttpStatusException(
        val code: Int,
        url: String,
    ) : IOException("HTTP $code from $url")
}
