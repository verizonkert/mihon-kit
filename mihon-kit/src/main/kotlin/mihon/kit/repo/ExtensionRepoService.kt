package mihon.kit.repo

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import mihon.kit.MihonKit
import mihon.kit.model.AvailableExtension
import mihon.kit.model.ExtensionBatchItemResult
import mihon.kit.model.ExtensionCompatibility
import mihon.kit.model.ExtensionDownloadConfig
import mihon.kit.model.ExtensionRepo
import mihon.kit.model.ExtensionRepoDto
import mihon.kit.model.ExtensionUpdateInfo
import mihon.kit.model.LoadedExtension
import mihon.kit.model.RemoteArtifactMetadata
import mihon.kit.model.RepoCatalogRefreshResult
import mihon.kit.model.RepoHealthStatus
import mihon.kit.model.RepoRefreshResult
import mihon.kit.security.ExtensionSecurityValidator
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Service to manage and fetch online extension catalogs and extension repositories,
 * matching Mihon's repository specification with URL validation, priority ordering,
 * HTTP conditional caching, health diagnostics, update detection, atomic/resumable APK downloads,
 * and trusted fingerprint management.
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
    private val repoCachePrefix = "repo_index_cache_"

    @Serializable
    private data class CachedRepoIndex(
        val url: String,
        val eTag: String? = null,
        val lastModified: String? = null,
        val body: String,
    )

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

    fun removeRepo(baseUrl: String): Boolean {
        val normalized = normalizeRepoUrl(baseUrl)
        val current = getSavedRepos()
        val updated = current.filterNot { it.baseUrl.equals(normalized, ignoreCase = true) }
        if (updated.size == current.size) return false
        saveRepos(updated)
        return true
    }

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
     * Clears all HTTP conditional repository index caches (`ETag` / `Last-Modified` / cached JSON).
     */
    fun clearRepositoryCache() {
        val keys = prefs.all.keys.filter { it.startsWith(repoCachePrefix) }
        if (keys.isEmpty()) return
        val editor = prefs.edit()
        keys.forEach { editor.remove(it) }
        editor.apply()
    }

    suspend fun checkRepoHealth(repo: ExtensionRepo, forceRefresh: Boolean = true): RepoRefreshResult = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        try {
            val items = fetchRepoCatalog(repo, forceRefresh = forceRefresh)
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
        } catch (e: IOException) {
            RepoRefreshResult(repo, RepoHealthStatus.UNREACHABLE, errorMessage = e.message, refreshedAt = now)
        } catch (e: Exception) {
            RepoRefreshResult(repo, RepoHealthStatus.UNREACHABLE, errorMessage = e.message, refreshedAt = now)
        }
    }

    /**
     * Fetches all available extensions from a repository's `index.min.json` (or `index.json`),
     * supporting HTTP conditional caching (`ETag` / `Last-Modified` / `304 Not Modified`) and
     * [forceRefresh] (`CacheControl.FORCE_NETWORK`).
     */
    suspend fun fetchRepoCatalog(
        repo: ExtensionRepo,
        forceRefresh: Boolean = false,
    ): List<AvailableExtension> = withContext(Dispatchers.IO) {
        val baseUrl = repo.baseUrl.trimEnd('/')
        val indexUrls = listOf(
            "$baseUrl/index.min.json",
            "$baseUrl/index.json",
        )

        var lastError: Exception? = null

        for (indexUrl in indexUrls) {
            try {
                val cacheKey = "$repoCachePrefix${indexUrl.hashCode()}"
                val cached = if (!forceRefresh) loadCachedIndex(cacheKey) else null

                val reqBuilder = Request.Builder().url(indexUrl)
                if (forceRefresh) {
                    reqBuilder.cacheControl(CacheControl.FORCE_NETWORK)
                } else if (cached != null) {
                    cached.eTag?.let { reqBuilder.header("If-None-Match", it) }
                    cached.lastModified?.let { reqBuilder.header("If-Modified-Since", it) }
                }

                client.newCall(reqBuilder.build()).execute().use { response ->
                    if (response.code == 304 && cached != null) {
                        return@withContext parseIndexBody(cached.body, baseUrl, repo.signingKeyFingerprint)
                    }

                    if (!response.isSuccessful) {
                        lastError = HttpStatusException(response.code, indexUrl)
                        return@use
                    }

                    val body = response.body.string()
                    val parsed = parseIndexBody(body, baseUrl, repo.signingKeyFingerprint)

                    saveCachedIndex(
                        cacheKey,
                        CachedRepoIndex(
                            url = indexUrl,
                            eTag = response.header("ETag"),
                            lastModified = response.header("Last-Modified"),
                            body = body,
                        ),
                    )
                    return@withContext parsed
                }
            } catch (e: Exception) {
                lastError = e
            }
        }

        throw lastError ?: IllegalStateException("Failed to fetch catalog from $baseUrl")
    }

    private fun parseIndexBody(
        body: String,
        baseUrl: String,
        signingKeyFingerprint: String?,
    ): List<AvailableExtension> {
        val jsonElement = json.parseToJsonElement(body)
        val array = jsonElement.jsonArray
        return array.mapNotNull { element ->
            runCatching {
                val item = json.decodeFromJsonElement<AvailableExtension>(element)
                item.copy(
                    repoBaseUrl = baseUrl,
                    repoSigningKeyFingerprint = signingKeyFingerprint,
                )
            }.getOrNull()
        }
    }

    private fun loadCachedIndex(key: String): CachedRepoIndex? {
        val raw = prefs.getString(key, null) ?: return null
        return runCatching { json.decodeFromString(CachedRepoIndex.serializer(), raw) }.getOrNull()
    }

    private fun saveCachedIndex(key: String, entry: CachedRepoIndex) {
        prefs.edit().putString(key, json.encodeToString(CachedRepoIndex.serializer(), entry)).apply()
    }

    /**
     * Standalone multi-repo index fetch for caller-supplied [repoUrls], without mutating saved repos.
     */
    suspend fun fetchRepositories(
        repoUrls: List<String>,
        forceRefresh: Boolean = false,
    ): RepoCatalogRefreshResult = withContext(Dispatchers.IO) {
        val repos = repoUrls.mapIndexed { index, rawUrl ->
            val base = validateRepoUrl(rawUrl)
            ExtensionRepo(
                baseUrl = base,
                name = base.substringAfterLast("/").ifEmpty { base },
                priority = index,
            )
        }
        refreshRepoList(repos, forceRefresh = forceRefresh, persistTimestamps = false)
    }

    suspend fun refreshAllRepos(forceRefresh: Boolean = false): RepoCatalogRefreshResult = withContext(Dispatchers.IO) {
        val enabledRepos = getSavedRepos().filter { it.enabled }.sortedBy { it.priority }
        refreshRepoList(enabledRepos, forceRefresh = forceRefresh, persistTimestamps = true)
    }

    private suspend fun refreshRepoList(
        repos: List<ExtensionRepo>,
        forceRefresh: Boolean,
        persistTimestamps: Boolean,
    ): RepoCatalogRefreshResult {
        val repoPriorityMap = repos.associate { it.baseUrl to it.priority }
        val allAvailable = mutableListOf<AvailableExtension>()
        val results = mutableListOf<RepoRefreshResult>()
        val saved = if (persistTimestamps) getSavedRepos().toMutableList() else mutableListOf()

        for (repo in repos) {
            val now = System.currentTimeMillis()
            val result = try {
                val items = fetchRepoCatalog(repo, forceRefresh = forceRefresh)
                allAvailable.addAll(items)
                if (persistTimestamps) {
                    val idx = saved.indexOfFirst { it.baseUrl == repo.baseUrl }
                    if (idx >= 0) {
                        saved[idx] = saved[idx].copy(lastRefreshedAt = now)
                    }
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

        if (persistTimestamps && repos.isNotEmpty()) {
            saveRepos(saved)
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

        return RepoCatalogRefreshResult(
            extensions = deduplicated,
            repoResults = results,
        )
    }

    suspend fun fetchAllAvailableExtensions(forceRefresh: Boolean = false): List<AvailableExtension> {
        return refreshAllRepos(forceRefresh = forceRefresh).extensions
    }

    /**
     * Compares [installedExtensions] against [availableExtensions] (or fetches from saved repos if null),
     * filtering by runtime/app compatibility, detecting same-version rebuilds (`sha256`), and flagging breaking changes.
     */
    suspend fun findAvailableUpdates(
        installedExtensions: List<LoadedExtension> = MihonKit.getAllExtensions(),
        availableExtensions: List<AvailableExtension>? = null,
        appVersionCode: Long? = null,
        includeSameVersionRebuilds: Boolean = true,
    ): List<ExtensionUpdateInfo> = withContext(Dispatchers.IO) {
        val catalog = availableExtensions ?: fetchAllAvailableExtensions()
        val compatibleByPkg = catalog
            .filter { isExtensionCompatible(it, appVersionCode) }
            .groupBy { it.pkg }
            .mapValues { (_, list) -> list.maxByOrNull { it.code }!! }

        installedExtensions.mapNotNull { installed ->
            val available = compatibleByPkg[installed.packageName] ?: return@mapNotNull null
            val hasNewerCode = available.code > installed.versionCode
            val isRebuild = includeSameVersionRebuilds &&
                available.code == installed.versionCode &&
                !available.sha256.isNullOrBlank() &&
                !installed.sha256.isNullOrBlank() &&
                !available.sha256.equals(installed.sha256, ignoreCase = true)

            if (!hasNewerCode && !isRebuild) return@mapNotNull null

            val breaking = available.isBreakingChange ||
                (available.breakingChangeVersion != null && installed.versionCode < available.breakingChangeVersion) ||
                isMajorSemverBump(installed.versionName, available.version)

            ExtensionUpdateInfo(
                installed = installed,
                available = available,
                hasNewerCode = hasNewerCode,
                isRebuild = isRebuild,
                isBreakingChange = breaking,
                repoUrl = available.repoBaseUrl,
                oldVersion = installed.versionName,
                newVersion = available.version,
            )
        }
    }

    fun isExtensionCompatible(extension: AvailableExtension, appVersionCode: Long? = null): Boolean {
        val libOk = extension.libVersion?.let { ExtensionCompatibility.isSupported(it) } ?: true
        if (!libOk) return false
        if (appVersionCode != null) {
            if (extension.minAppVersion != null && appVersionCode < extension.minAppVersion) return false
            if (extension.maxAppVersion != null && appVersionCode > extension.maxAppVersion) return false
        }
        return true
    }

    private fun isMajorSemverBump(oldVersion: String, newVersion: String): Boolean {
        val oldMajor = oldVersion.trim().removePrefix("v").substringBefore('.').toIntOrNull() ?: return false
        val newMajor = newVersion.trim().removePrefix("v").substringBefore('.').toIntOrNull() ?: return false
        return newMajor > oldMajor
    }

    /**
     * Fetches pre-download HTTP `HEAD` metadata (`Content-Length`, `Last-Modified`, `ETag`),
     * gracefully falling back when a server returns `405` or `501`.
     */
    suspend fun fetchExtensionMetadata(extension: AvailableExtension): RemoteArtifactMetadata = withContext(Dispatchers.IO) {
        val req = Request.Builder().head().url(extension.apkUrl).build()
        client.newCall(req).execute().use { response ->
            if (response.code == 405 || response.code == 501) {
                return@withContext RemoteArtifactMetadata(headSupported = false)
            }
            if (!response.isSuccessful) {
                throw HttpStatusException(response.code, extension.apkUrl)
            }
            val length = response.header("Content-Length")?.toLongOrNull()
            RemoteArtifactMetadata(
                contentLength = length,
                lastModified = response.header("Last-Modified"),
                eTag = response.header("ETag"),
                headSupported = true,
            )
        }
    }

    // =========================================================================
    // Repository Trust Management (SHA-256 Fingerprints)
    // =========================================================================

    fun trustFingerprint(fingerprint: String) {
        val clean = fingerprint.trim().lowercase()
        if (clean.isEmpty()) return
        val updated = getTrustedFingerprints() + clean
        prefs.edit().putStringSet(trustedFingerprintsKey, updated).apply()
    }

    fun revokeFingerprint(fingerprint: String) {
        val clean = fingerprint.trim().lowercase()
        val updated = getTrustedFingerprints() - clean
        prefs.edit().putStringSet(trustedFingerprintsKey, updated).apply()
    }

    fun getTrustedFingerprints(): Set<String> {
        return prefs.getStringSet(trustedFingerprintsKey, emptySet())
            ?.map { it.trim().lowercase() }
            ?.toSet()
            ?: emptySet()
    }

    fun isFingerprintTrusted(fingerprint: String?): Boolean {
        val clean = fingerprint?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return false
        if (clean in getTrustedFingerprints()) return true
        return getSavedRepos().any { it.signingKeyFingerprint?.equals(clean, ignoreCase = true) == true }
    }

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

    // =========================================================================
    // Atomic, Resumable, Verified APK Downloading & Cache Management
    // =========================================================================

    suspend fun downloadExtensionApk(
        extension: AvailableExtension,
        destinationDir: File = defaultDownloadDirProvider(),
        config: ExtensionDownloadConfig = ExtensionDownloadConfig(),
    ): File = withContext(Dispatchers.IO) {
        if (!destinationDir.exists()) {
            destinationDir.mkdirs()
        }

        val finalFile = File(destinationDir, File(extension.apk).name)
        val expectedSha = config.expectedSha256 ?: extension.sha256

        // Serve from local cache if valid
        if (finalFile.exists() && finalFile.length() > 0L) {
            if (expectedSha.isNullOrBlank()) {
                return@withContext finalFile
            }
            val matches = runCatching {
                ExtensionSecurityValidator.verifyFileSha256(finalFile, expectedSha, deleteOnMismatch = true)
            }.isSuccess
            if (matches) {
                return@withContext finalFile
            }
        }

        val partFile = File(destinationDir, "${finalFile.name}.part")
        val metaFile = File(destinationDir, "${finalFile.name}.part.meta")
        val downloadUrl = extension.apkUrl
        val maxAttempts = config.maxRetries.coerceAtLeast(0) + 1
        var lastError: Throwable? = null

        for (attempt in 1..maxAttempts) {
            try {
                downloadApkWithResume(downloadUrl, partFile, metaFile, finalFile, config)
                if (!expectedSha.isNullOrBlank()) {
                    ExtensionSecurityValidator.verifyFileSha256(finalFile, expectedSha, deleteOnMismatch = true)
                }
                return@withContext finalFile
            } catch (e: CancellationException) {
                throw e
            } catch (e: SecurityException) {
                throw e
            } catch (e: IOException) {
                lastError = e
                if (attempt < maxAttempts && config.retryDelayMs > 0L) {
                    delay(config.retryDelayMs)
                }
            }
        }

        throw lastError ?: IOException("Failed to download APK from $downloadUrl")
    }

    private fun downloadApkWithResume(
        downloadUrl: String,
        partFile: File,
        metaFile: File,
        finalFile: File,
        config: ExtensionDownloadConfig,
    ) {
        var existingBytes = if (config.resume && partFile.exists()) partFile.length() else 0L
        var retriedFrom416 = false

        while (true) {
            val reqBuilder = Request.Builder().url(downloadUrl)
            if (existingBytes > 0L) {
                reqBuilder.header("Range", "bytes=$existingBytes-")
                val validator = readPartValidator(metaFile)
                if (!validator.isNullOrBlank()) {
                    reqBuilder.header("If-Range", validator)
                }
            }

            client.newCall(reqBuilder.build()).execute().use { response ->
                if (response.code == 416 && !retriedFrom416) {
                    partFile.delete()
                    metaFile.delete()
                    existingBytes = 0L
                    retriedFrom416 = true
                    return@use
                }

                if (!response.isSuccessful) {
                    throw IOException("Failed to download APK from $downloadUrl (HTTP ${response.code})")
                }

                val isPartial = response.code == 206 && existingBytes > 0L
                if (!isPartial && partFile.exists()) {
                    partFile.delete()
                    existingBytes = 0L
                }

                val validator = response.header("ETag") ?: response.header("Last-Modified")
                if (!validator.isNullOrBlank()) {
                    metaFile.writeText(validator)
                }

                val body = response.body
                val contentLength = body.contentLength()
                val totalBytes = if (contentLength > 0L) {
                    if (isPartial) existingBytes + contentLength else contentLength
                } else {
                    -1L
                }

                if (totalBytes > 0L && totalBytes > config.maxBytes) {
                    partFile.delete()
                    metaFile.delete()
                    throw IOException("Download size $totalBytes exceeds maxBytes limit (${config.maxBytes})")
                }

                var bytesRead = if (isPartial) existingBytes else 0L
                val buffer = ByteArray(32 * 1024)
                body.byteStream().use { input ->
                    FileOutputStream(partFile, isPartial).use { output ->
                        var read: Int
                        while (input.read(buffer).also { read = it } != -1) {
                            bytesRead += read
                            if (bytesRead > config.maxBytes) {
                                partFile.delete()
                                metaFile.delete()
                                throw IOException("Download exceeded maxBytes limit (${config.maxBytes})")
                            }
                            output.write(buffer, 0, read)
                            config.onProgress?.invoke(bytesRead, totalBytes)
                        }
                    }
                }

                if (finalFile.exists()) finalFile.delete()
                if (!partFile.renameTo(finalFile)) {
                    partFile.copyTo(finalFile, overwrite = true)
                    partFile.delete()
                }
                metaFile.delete()
                return
            }
        }
    }

    private fun readPartValidator(metaFile: File): String? {
        return if (metaFile.exists()) metaFile.readText().trim().takeIf { it.isNotEmpty() } else null
    }

    /**
     * Downloads multiple extension APKs, returning per-item [ExtensionBatchItemResult.Success] or
     * [ExtensionBatchItemResult.Failure] without aborting the batch on individual errors.
     */
    suspend fun downloadExtensionApksBatch(
        extensions: List<AvailableExtension>,
        destinationDir: File = defaultDownloadDirProvider(),
        config: ExtensionDownloadConfig = ExtensionDownloadConfig(),
    ): List<ExtensionBatchItemResult<File>> = withContext(Dispatchers.IO) {
        extensions.map { ext ->
            try {
                ExtensionBatchItemResult.Success(
                    pkg = ext.pkg,
                    value = downloadExtensionApk(ext, destinationDir, config),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                ExtensionBatchItemResult.Failure(pkg = ext.pkg, cause = t)
            }
        }
    }

    /**
     * Deletes all cached extension APKs and `.part` files in [destinationDir].
     */
    fun clearDownloadCache(destinationDir: File = defaultDownloadDirProvider()): Int {
        if (!destinationDir.exists() || !destinationDir.isDirectory) return 0
        var removed = 0
        destinationDir.listFiles()?.forEach { file ->
            if (file.isFile && file.delete()) removed++
        }
        return removed
    }

    /**
     * Removes cached files matching [pkgOrPrefix], optionally preserving files containing [keepVersion].
     */
    fun removeCachedItem(
        pkgOrPrefix: String,
        keepVersion: String? = null,
        destinationDir: File = defaultDownloadDirProvider(),
    ): Int {
        if (!destinationDir.exists() || !destinationDir.isDirectory) return 0
        var removed = 0
        destinationDir.listFiles()?.forEach { file ->
            if (file.isFile && file.name.contains(pkgOrPrefix, ignoreCase = true)) {
                val shouldKeep = !keepVersion.isNullOrBlank() && file.name.contains(keepVersion, ignoreCase = true)
                if (!shouldKeep && file.delete()) {
                    removed++
                }
            }
        }
        return removed
    }

    private class HttpStatusException(
        val code: Int,
        url: String,
    ) : IOException("HTTP $code from $url")
}
