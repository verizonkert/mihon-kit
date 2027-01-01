package mihon.kit

import android.content.Context
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.SourceFactory
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mihon.kit.loader.closeClassLoaderSafely
import mihon.kit.loader.createExtensionClassLoader
import mihon.kit.loader.formatDependencyErrorMessage
import mihon.kit.model.ExtensionBatchLoadResult
import mihon.kit.model.ExtensionCompatibility
import mihon.kit.model.ExtensionFailureReason
import mihon.kit.model.ExtensionLoadException
import mihon.kit.model.ExtensionLoadFailure
import mihon.kit.model.ExtensionRuntimeException
import mihon.kit.model.FilterSerializer
import mihon.kit.model.LoadedExtension
import mihon.kit.model.SourceAvailability
import mihon.kit.model.SourceCapabilities
import mihon.kit.model.SourceDataUtils
import mihon.kit.model.SourceResult
import mihon.kit.model.SourceState
import mihon.kit.model.TypedSourcePreferences
import okhttp3.OkHttpClient
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.addSingleton
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * MihonKit provides an interface to dynamically load, initialize, and execute
 * Mihon / Tachiyomi extension APKs in your Android application.
 */
object MihonKit {

    private const val METADATA_SOURCE_CLASS = "tachiyomi.extension.class"
    private const val METADATA_NAME = "tachiyomix.name"
    private const val METADATA_EXTENSION_LIB = "tachiyomix.extensionLib"
    private const val METADATA_NSFW = "tachiyomi.extension.nsfw"

    private data class ExtensionRuntimeEntry(
        val extension: LoadedExtension,
        val classLoader: ClassLoader,
        val sourceIds: List<Long>,
    )

    private val sourceRegistry = ConcurrentHashMap<Long, Source>()
    private val extensionRegistry = ConcurrentHashMap<String, LoadedExtension>()
    private val runtimeRegistry = ConcurrentHashMap<String, ExtensionRuntimeEntry>()
    private val loadFailureRegistry = ConcurrentHashMap<String, ExtensionLoadFailure>()
    private val sourceStateRegistry = ConcurrentHashMap<Long, SourceState>()

    private var isInitialized = false

    /**
     * Initializes the Injekt dependency injection container required by Mihon extensions.
     * Call this once in your Application.onCreate().
     */
    @Synchronized
    fun initialize(
        context: Context,
        customOkHttpClient: OkHttpClient? = null,
    ) {
        if (isInitialized) return

        val appContext = context.applicationContext
        val app = appContext as? android.app.Application

        Injekt.addSingleton(appContext)
        if (app != null) {
            Injekt.addSingleton(app)
        }

        // Extensions require NetworkHelper from core.common
        val preferenceStore = tachiyomi.core.common.preference.AndroidPreferenceStore(appContext)
        val networkPreferences = eu.kanade.tachiyomi.network.NetworkPreferences(preferenceStore, isDebugBuild = false)
        // If no DoH provider is set by the user, default to Cloudflare DoH (1) so DNS resolution works reliably on all emulators and networks
        if (networkPreferences.dohProvider.get() == -1) {
            networkPreferences.dohProvider.set(eu.kanade.tachiyomi.network.PREF_DOH_CLOUDFLARE)
        }
        val networkHelper = eu.kanade.tachiyomi.network.NetworkHelper(
            scope = kotlinx.coroutines.GlobalScope,
            context = appContext,
            preferences = networkPreferences,
        )
        Injekt.addSingleton(networkHelper)
        val finalClient = customOkHttpClient ?: networkHelper.client
        this.okHttpClient = finalClient
        Injekt.addSingleton(finalClient)

        // Extensions require Json serializer
        val json = kotlinx.serialization.json.Json {
            ignoreUnknownKeys = true
            explicitNulls = false
        }
        Injekt.addSingleton(json)

        // Extensions require JavaScriptEngine (QuickJS headless runtime)
        val javaScriptEngine = eu.kanade.tachiyomi.network.JavaScriptEngine(appContext)
        Injekt.addSingleton(javaScriptEngine)

        isInitialized = true
    }

    /**
     * Verifies the cryptographic SHA-256 certificate fingerprint of an extension APK file.
     *
     * @param context Application context.
     * @param apkFile The extension APK file.
     * @param expectedFingerprint Expected SHA-256 fingerprint from repo.json (optional).
     */
    fun verifyApkSignature(
        context: Context,
        apkFile: File,
        expectedFingerprint: String? = null,
    ): mihon.kit.security.SignatureVerificationResult {
        return mihon.kit.security.ExtensionSecurityValidator.verifyApk(context, apkFile, expectedFingerprint)
    }

    /**
     * Dynamically loads an extension APK file.
     *
     * @param context Application context.
     * @param apkFile The extension APK file on device storage.
     * @param expectedSigningFingerprint Optional expected SHA-256 signing fingerprint. If provided and does not match, an [IllegalStateException] is thrown.
     * @return The loaded extension metadata and sources.
     */
    suspend fun loadExtensionApk(
        context: Context,
        apkFile: File,
        expectedSigningFingerprint: String? = null,
    ): LoadedExtension = withContext(Dispatchers.IO) {
        if (!apkFile.exists() || !apkFile.isFile) {
            val failure = ExtensionLoadFailure(
                packageName = apkFile.name,
                reason = ExtensionFailureReason.APK_NOT_FOUND,
                message = "APK file does not exist: ${apkFile.absolutePath}",
            )
            loadFailureRegistry[apkFile.name] = failure
            throw IllegalArgumentException(failure.message)
        }

        if (!expectedSigningFingerprint.isNullOrBlank()) {
            when (val check = verifyApkSignature(context, apkFile, expectedSigningFingerprint)) {
                is mihon.kit.security.SignatureVerificationResult.Mismatch -> {
                    val failure = ExtensionLoadFailure(
                        packageName = apkFile.name,
                        reason = ExtensionFailureReason.SIGNATURE_MISMATCH,
                        message = "Extension APK signature mismatch! Expected: ${check.expectedFingerprint}, Actual: ${check.actualFingerprint}",
                    )
                    loadFailureRegistry[apkFile.name] = failure
                    throw SecurityException(failure.message)
                }
                is mihon.kit.security.SignatureVerificationResult.Error -> {
                    val failure = ExtensionLoadFailure(
                        packageName = apkFile.name,
                        reason = ExtensionFailureReason.SIGNATURE_ERROR,
                        message = "Failed to verify APK signature: ${check.message}",
                    )
                    loadFailureRegistry[apkFile.name] = failure
                    throw SecurityException(failure.message)
                }
                is mihon.kit.security.SignatureVerificationResult.Trusted -> {
                    // Verified safe
                }
            }
        }

        val pkgManager = context.packageManager
        val flags = android.content.pm.PackageManager.GET_META_DATA or
            android.content.pm.PackageManager.GET_CONFIGURATIONS

        val pkgInfo = pkgManager.getPackageArchiveInfo(apkFile.absolutePath, flags)
            ?: throw IllegalArgumentException("Failed to parse APK archive: ${apkFile.absolutePath}")

        val appInfo = pkgInfo.applicationInfo ?: throw IllegalArgumentException("Missing applicationInfo in APK")
        appInfo.sourceDir = apkFile.absolutePath
        appInfo.publicSourceDir = apkFile.absolutePath

        loadExtensionFromPackageInfo(
            pkgManager = pkgManager,
            pkgInfo = pkgInfo,
            appInfo = appInfo,
            dexPath = apkFile.absolutePath,
            parentClassLoader = context.classLoader,
        )
    }

    /**
     * Dynamically loads an extension already installed on the Android device by package name.
     *
     * @param context Application context.
     * @param packageName Package name of the installed extension (e.g. "eu.kanade.tachiyomi.extension.all.asmhentai")
     */
    suspend fun loadInstalledExtension(context: Context, packageName: String): LoadedExtension = withContext(Dispatchers.IO) {
        val pkgManager = context.packageManager
        val flags = android.content.pm.PackageManager.GET_META_DATA or
            android.content.pm.PackageManager.GET_CONFIGURATIONS

        val pkgInfo = try {
            pkgManager.getPackageInfo(packageName, flags)
        } catch (e: Exception) {
            val failure = ExtensionLoadFailure(
                packageName = packageName,
                reason = ExtensionFailureReason.APK_NOT_FOUND,
                message = "Installed extension package not found: $packageName",
                cause = e,
            )
            loadFailureRegistry[packageName] = failure
            throw IllegalArgumentException(failure.message, e)
        }

        val appInfo = pkgInfo.applicationInfo ?: throw IllegalArgumentException("Missing applicationInfo")
        loadExtensionFromPackageInfo(
            pkgManager = pkgManager,
            pkgInfo = pkgInfo,
            appInfo = appInfo,
            dexPath = appInfo.sourceDir,
            parentClassLoader = context.classLoader,
        )
    }

    private fun loadExtensionFromPackageInfo(
        pkgManager: android.content.pm.PackageManager,
        pkgInfo: android.content.pm.PackageInfo,
        appInfo: android.content.pm.ApplicationInfo,
        dexPath: String,
        parentClassLoader: ClassLoader,
    ): LoadedExtension {
        val packageName = pkgInfo.packageName
        val metaData = appInfo.metaData ?: run {
            val failure = ExtensionLoadFailure(
                packageName = packageName,
                reason = ExtensionFailureReason.MISSING_METADATA,
                message = "Missing <meta-data> in AndroidManifest.xml for '$packageName'",
            )
            loadFailureRegistry[packageName] = failure
            throw IllegalStateException(failure.message)
        }

        val sourceClasses = metaData.getString(METADATA_SOURCE_CLASS) ?: run {
            val failure = ExtensionLoadFailure(
                packageName = packageName,
                reason = ExtensionFailureReason.MISSING_METADATA,
                message = "Extension '$packageName' does not declare '$METADATA_SOURCE_CLASS'",
            )
            loadFailureRegistry[packageName] = failure
            throw IllegalStateException(failure.message)
        }

        val extName = metaData.getString(METADATA_NAME)
            ?: appInfo.loadLabel(pkgManager)?.toString()
            ?: packageName

        val hasLibVersion = metaData.containsKey(METADATA_EXTENSION_LIB)
        val libVersion = if (hasLibVersion) metaData.getFloat(METADATA_EXTENSION_LIB).toDouble() else 1.4
        if (hasLibVersion && !ExtensionCompatibility.isSupported(libVersion)) {
            val failure = ExtensionLoadFailure(
                packageName = packageName,
                reason = ExtensionFailureReason.UNSUPPORTED_LIB_VERSION,
                message = "Extension '$packageName' targets unsupported libVersion $libVersion " +
                    "(supported range: ${ExtensionCompatibility.MIN_LIB_VERSION}..${ExtensionCompatibility.MAX_LIB_VERSION}).",
            )
            loadFailureRegistry[packageName] = failure
            throw ExtensionLoadException(failure)
        }

        val isNsfw = metaData.getInt(METADATA_NSFW, 0) == 1

        val classLoader = createExtensionClassLoader(
            dexPath = dexPath,
            librarySearchPath = appInfo.nativeLibraryDir,
            parent = parentClassLoader,
        )

        val sources = try {
            instantiateSources(packageName, sourceClasses, classLoader)
        } catch (e: ExtensionLoadException) {
            closeClassLoaderSafely(classLoader)
            loadFailureRegistry[packageName] = e.failure
            throw e
        } catch (t: Throwable) {
            closeClassLoaderSafely(classLoader)
            val failure = classifyLoadThrowable(packageName, sourceClasses, t)
            loadFailureRegistry[packageName] = failure
            throw ExtensionLoadException(failure)
        }

        // Clean up any previous runtime entry for this package before registering the new one
        unloadExtension(packageName)
        loadFailureRegistry.remove(packageName)

        sources.forEach { sourceRegistry[it.id] = it }

        val loaded = LoadedExtension(
            name = extName,
            packageName = packageName,
            versionName = pkgInfo.versionName ?: "1.0",
            versionCode = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                pkgInfo.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                pkgInfo.versionCode.toLong()
            },
            libVersion = libVersion,
            lang = sources.firstOrNull()?.lang ?: "all",
            isNsfw = isNsfw,
            sources = sources,
            sha256 = runCatching {
                mihon.kit.security.ExtensionSecurityValidator.computeFileSha256(File(dexPath))
            }.getOrNull(),
        )

        extensionRegistry[packageName] = loaded
        runtimeRegistry[packageName] = ExtensionRuntimeEntry(
            extension = loaded,
            classLoader = classLoader,
            sourceIds = sources.map { it.id },
        )
        return loaded
    }

    internal fun instantiateSources(
        packageName: String,
        sourceClasses: String,
        classLoader: ClassLoader,
    ): List<Source> {
        return sourceClasses.split(";")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { if (it.startsWith(".")) packageName + it else it }
            .flatMap { className ->
                try {
                    val clazz = Class.forName(className, false, classLoader)
                    val instance = clazz.getDeclaredConstructor().newInstance()
                    when (instance) {
                        is Source -> listOf(instance)
                        is SourceFactory -> instance.createSources()
                        else -> throw ExtensionLoadException(
                            ExtensionLoadFailure(
                                packageName = packageName,
                                reason = ExtensionFailureReason.INVALID_SOURCE_CLASS,
                                message = "Class $className does not implement Source or SourceFactory",
                            ),
                        )
                    }
                } catch (e: ExtensionLoadException) {
                    throw e
                } catch (t: Throwable) {
                    throw ExtensionLoadException(classifyLoadThrowable(packageName, className, t))
                }
            }
    }

    internal fun classifyLoadThrowable(
        packageName: String,
        className: String,
        t: Throwable,
    ): ExtensionLoadFailure {
        val reason = when (t) {
            is ClassNotFoundException, is NoClassDefFoundError, is UnsatisfiedLinkError ->
                ExtensionFailureReason.MISSING_DEPENDENCY
            is LinkageError ->
                ExtensionFailureReason.LINKAGE_ERROR
            is ReflectiveOperationException ->
                ExtensionFailureReason.CLASS_INSTANTIATION_FAILED
            else ->
                ExtensionFailureReason.UNKNOWN
        }
        return ExtensionLoadFailure(
            packageName = packageName,
            reason = reason,
            message = formatDependencyErrorMessage(t, className),
            cause = t,
        )
    }

    /**
     * Scans and loads all Mihon / Tachiyomi extensions installed on the device.
     */
    suspend fun loadAllInstalledExtensions(context: Context): List<LoadedExtension> {
        return loadAllInstalledExtensionsWithDiagnostics(context).loaded
    }

    /**
     * Scans and loads all Mihon / Tachiyomi extensions installed on the device, returning both
     * successfully loaded extensions and structured failure diagnostics for any extension that failed.
     */
    suspend fun loadAllInstalledExtensionsWithDiagnostics(context: Context): ExtensionBatchLoadResult = withContext(Dispatchers.IO) {
        val pkgManager = context.packageManager
        val flags = android.content.pm.PackageManager.GET_META_DATA or
            android.content.pm.PackageManager.GET_CONFIGURATIONS

        val packages = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            pkgManager.getInstalledPackages(android.content.pm.PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            pkgManager.getInstalledPackages(flags)
        }

        val loaded = mutableListOf<LoadedExtension>()
        val failures = mutableListOf<ExtensionLoadFailure>()

        packages.filter { pkg ->
            pkg.reqFeatures.orEmpty().any { it.name == "tachiyomi.extension" } ||
                pkg.applicationInfo?.metaData?.containsKey(METADATA_SOURCE_CLASS) == true
        }.forEach { pkg ->
            try {
                loaded.add(loadInstalledExtension(context, pkg.packageName))
            } catch (e: ExtensionLoadException) {
                failures.add(e.failure)
            } catch (t: Throwable) {
                val failure = loadFailureRegistry[pkg.packageName]
                    ?: classifyLoadThrowable(pkg.packageName, pkg.packageName, t)
                loadFailureRegistry[pkg.packageName] = failure
                failures.add(failure)
            }
        }

        ExtensionBatchLoadResult(loaded = loaded, failures = failures)
    }

    /**
     * Unloads a previously loaded extension by [packageName], removing its sources from the registry,
     * closing any [java.io.Closeable] sources, and releasing its [ClassLoader] reference.
     *
     * @return `true` if an extension was unloaded, `false` if it was not currently loaded.
     */
    fun unloadExtension(packageName: String): Boolean {
        val removedExt = extensionRegistry.remove(packageName)
        val runtime = runtimeRegistry.remove(packageName)
        if (removedExt == null && runtime == null) return false

        val sourceIds = runtime?.sourceIds ?: removedExt?.sources?.map { it.id }.orEmpty()
        sourceIds.forEach { id ->
            val src = sourceRegistry.remove(id)
            if (src is AutoCloseable) {
                runCatching { src.close() }
            }
        }

        closeClassLoaderSafely(runtime?.classLoader)
        return true
    }

    /**
     * Unloads all dynamically loaded extensions and releases their [ClassLoader] references,
     * preserving built-in [LocalSource] (`ID = 0L`).
     */
    fun unloadAllExtensions() {
        val packages = (extensionRegistry.keys + runtimeRegistry.keys).toSet()
        packages.forEach { unloadExtension(it) }
    }

    /**
     * Unloads any existing instance of the extension and reloads it from [apkFile].
     */
    suspend fun reloadExtensionApk(
        context: Context,
        apkFile: File,
        expectedSigningFingerprint: String? = null,
    ): LoadedExtension = withContext(Dispatchers.IO) {
        val pkgInfo = context.packageManager.getPackageArchiveInfo(apkFile.absolutePath, 0)
        if (pkgInfo != null) {
            unloadExtension(pkgInfo.packageName)
        }
        loadExtensionApk(context, apkFile, expectedSigningFingerprint)
    }

    /**
     * Unloads any existing instance of [packageName] and reloads it from the installed package.
     */
    suspend fun reloadInstalledExtension(context: Context, packageName: String): LoadedExtension {
        unloadExtension(packageName)
        return loadInstalledExtension(context, packageName)
    }

    /**
     * Returns all recorded extension load failures keyed by package name.
     */
    fun getLoadFailures(): List<ExtensionLoadFailure> = loadFailureRegistry.values.toList()

    /**
     * Clears recorded extension load failure diagnostics.
     */
    fun clearLoadFailures() {
        loadFailureRegistry.clear()
    }

    /**
     * Registers a [LoadedExtension] and its [ClassLoader] for internal lifecycle/test management.
     */
    internal fun registerLoadedExtensionForTesting(
        extension: LoadedExtension,
        classLoader: ClassLoader,
    ) {
        unloadExtension(extension.packageName)
        extension.sources.forEach { sourceRegistry[it.id] = it }
        extensionRegistry[extension.packageName] = extension
        runtimeRegistry[extension.packageName] = ExtensionRuntimeEntry(
            extension = extension,
            classLoader = classLoader,
            sourceIds = extension.sources.map { it.id },
        )
    }

    /**
     * Finds a registered Source by its unique ID.
     */
    fun getSource(sourceId: Long): Source? = sourceRegistry[sourceId]

    /**
     * Returns all registered Sources across all loaded extensions.
     */
    fun getAllSources(): List<Source> = sourceRegistry.values.toList()

    /**
     * Returns all loaded extensions.
     */
    fun getAllExtensions(): List<LoadedExtension> = extensionRegistry.values.toList()

    /**
     * Returns the [eu.kanade.tachiyomi.source.ConfigurableSource] if the source implements it.
     */
    fun getConfigurableSource(sourceId: Long): eu.kanade.tachiyomi.source.ConfigurableSource? {
        return getSource(sourceId) as? eu.kanade.tachiyomi.source.ConfigurableSource
    }

    /**
     * Returns the [android.content.SharedPreferences] for a configurable source.
     */
    fun getSourcePreferences(sourceId: Long): android.content.SharedPreferences? {
        val configurable = getConfigurableSource(sourceId) ?: return null
        return configurable.getSourcePreferences()
    }

    // =========================================================================
    // Convenience helper methods to interact with any Source from your app
    // =========================================================================

    private fun recordSourceSuccess(sourceId: Long) {
        val now = System.currentTimeMillis()
        sourceStateRegistry[sourceId] = SourceState(
            sourceId = sourceId,
            availability = SourceAvailability.AVAILABLE,
            consecutiveFailures = 0,
            lastSuccessAt = now,
            lastErrorAt = sourceStateRegistry[sourceId]?.lastErrorAt,
            lastErrorMessage = null,
        )
    }

    private fun recordSourceFailure(sourceId: Long, error: Throwable) {
        val now = System.currentTimeMillis()
        val prev = sourceStateRegistry[sourceId]
        val failures = (prev?.consecutiveFailures ?: 0) + 1
        val availability = if (failures >= 3) SourceAvailability.UNAVAILABLE else SourceAvailability.DEGRADED
        sourceStateRegistry[sourceId] = SourceState(
            sourceId = sourceId,
            availability = availability,
            consecutiveFailures = failures,
            lastSuccessAt = prev?.lastSuccessAt,
            lastErrorAt = now,
            lastErrorMessage = error.message ?: error::class.java.simpleName,
        )
    }

    private suspend inline fun <T> runSourceCall(
        sourceId: Long,
        operation: String,
        crossinline block: suspend (Source) -> T,
    ): T = withContext(Dispatchers.IO) {
        val source = getSource(sourceId)
            ?: throw IllegalArgumentException("Source $sourceId not found")
        try {
            val result = block(source)
            recordSourceSuccess(sourceId)
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: ExtensionRuntimeException) {
            recordSourceFailure(sourceId, e)
            throw e
        } catch (e: LinkageError) {
            val wrapped = ExtensionRuntimeException(
                sourceId = sourceId,
                message = "Extension linkage error during $operation for source '${source.name}' ($sourceId): ${e.message}",
                cause = e,
            )
            recordSourceFailure(sourceId, wrapped)
            throw wrapped
        } catch (t: Throwable) {
            recordSourceFailure(sourceId, t)
            throw t
        }
    }

    private suspend inline fun <T> runSourceResult(
        sourceId: Long,
        operation: String,
        crossinline block: suspend (Source) -> T,
    ): SourceResult<T> {
        return try {
            SourceResult.Success(runSourceCall(sourceId, operation, block))
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            SourceResult.Error(t)
        }
    }

    suspend fun getPopularManga(sourceId: Long, page: Int = 1): MangasPage {
        require(page >= 1) { "Page must be >= 1, was $page" }
        return runSourceCall(sourceId, "getPopularManga") { source ->
            source.getPopularManga(page)
        }
    }

    suspend fun getPopularMangaResult(sourceId: Long, page: Int = 1): SourceResult<MangasPage> =
        runSourceResult(sourceId, "getPopularManga") { source ->
            require(page >= 1) { "Page must be >= 1, was $page" }
            source.getPopularManga(page)
        }

    suspend fun getLatestUpdates(sourceId: Long, page: Int = 1): MangasPage {
        require(page >= 1) { "Page must be >= 1, was $page" }
        return runSourceCall(sourceId, "getLatestUpdates") { source ->
            source.getLatestUpdates(page)
        }
    }

    suspend fun getLatestUpdatesResult(sourceId: Long, page: Int = 1): SourceResult<MangasPage> =
        runSourceResult(sourceId, "getLatestUpdates") { source ->
            require(page >= 1) { "Page must be >= 1, was $page" }
            source.getLatestUpdates(page)
        }

    suspend fun searchManga(sourceId: Long, page: Int = 1, query: String = "", filters: FilterList? = null): MangasPage {
        require(page >= 1) { "Page must be >= 1, was $page" }
        return runSourceCall(sourceId, "searchManga") { source ->
            val filterList = filters ?: source.getFilterList()
            source.getSearchManga(page, query, filterList)
        }
    }

    suspend fun searchMangaResult(
        sourceId: Long,
        page: Int = 1,
        query: String = "",
        filters: FilterList? = null,
    ): SourceResult<MangasPage> = runSourceResult(sourceId, "searchManga") { source ->
        require(page >= 1) { "Page must be >= 1, was $page" }
        val filterList = filters ?: source.getFilterList()
        source.getSearchManga(page, query, filterList)
    }

    private lateinit var okHttpClient: OkHttpClient

    /**
     * Returns the OkHttpClient instance used by the library.
     */
    fun getOkHttpClient(): OkHttpClient {
        check(isInitialized) { "MihonKit is not initialized. Call MihonKit.initialize(context) first." }
        return okHttpClient
    }

    suspend fun getMangaUpdate(
        sourceId: Long,
        manga: SManga,
        chapters: List<SChapter> = emptyList(),
        fetchDetails: Boolean = true,
        fetchChapters: Boolean = true,
    ): SMangaUpdate = runSourceCall(sourceId, "getMangaUpdate") { source ->
        source.getMangaUpdate(manga, chapters, fetchDetails, fetchChapters)
    }

    suspend fun getMangaUpdateResult(
        sourceId: Long,
        manga: SManga,
        chapters: List<SChapter> = emptyList(),
        fetchDetails: Boolean = true,
        fetchChapters: Boolean = true,
        normalizeMetadata: Boolean = false,
        deduplicateChapters: Boolean = false,
    ): SourceResult<SMangaUpdate> = runSourceResult(sourceId, "getMangaUpdate") { source ->
        val raw = source.getMangaUpdate(manga, chapters, fetchDetails, fetchChapters)
        val finalManga = if (normalizeMetadata) SourceDataUtils.normalizeMangaMetadata(raw.manga) else raw.manga
        val finalChapters = if (deduplicateChapters) SourceDataUtils.deduplicateAndSortChapters(raw.chapters) else raw.chapters
        SMangaUpdate(finalManga, finalChapters)
    }

    suspend fun getPageList(sourceId: Long, chapter: SChapter): List<Page> =
        runSourceCall(sourceId, "getPageList") { source ->
            source.getPageList(chapter)
        }

    suspend fun getPageListResult(sourceId: Long, chapter: SChapter): SourceResult<List<Page>> =
        runSourceResult(sourceId, "getPageList") { source ->
            source.getPageList(chapter)
        }

    /**
     * Resolves the actual image URL for a [Page] if [Page.imageUrl] is empty,
     * with optional [forceRefresh] for expired URLs and [maxRetries].
     */
    suspend fun getImageUrl(
        sourceId: Long,
        page: Page,
        forceRefresh: Boolean = false,
        maxRetries: Int = 1,
    ): String = runSourceCall(sourceId, "getImageUrl") { source ->
        if (!forceRefresh && !page.imageUrl.isNullOrBlank()) {
            return@runSourceCall page.imageUrl!!
        }
        if (source is eu.kanade.tachiyomi.source.online.HttpSource) {
            var lastError: Throwable? = null
            repeat(maxRetries.coerceAtLeast(1)) {
                try {
                    val resolved = source.getImageUrl(page)
                    page.imageUrl = resolved
                    return@runSourceCall resolved
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    lastError = t
                }
            }
            throw lastError ?: IllegalStateException("Failed to resolve image URL for page ${page.index}")
        } else {
            page.imageUrl ?: page.url
        }
    }

    suspend fun getImageUrlResult(
        sourceId: Long,
        page: Page,
        forceRefresh: Boolean = false,
        maxRetries: Int = 1,
    ): SourceResult<String> = try {
        SourceResult.Success(getImageUrl(sourceId, page, forceRefresh, maxRetries))
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        SourceResult.Error(t)
    }

    /**
     * Returns capabilities supported by the registered source, or `null` if not found.
     */
    fun getSourceCapabilities(sourceId: Long): SourceCapabilities? {
        val source = getSource(sourceId) ?: return null
        val filters = runCatching { source.getFilterList() }.getOrNull()
        return SourceCapabilities(
            sourceId = source.id,
            supportsLatest = source.supportsLatest,
            supportsSearch = true,
            supportsFilters = !filters.isNullOrEmpty(),
            isConfigurable = source is eu.kanade.tachiyomi.source.ConfigurableSource,
            isHttpSource = source is eu.kanade.tachiyomi.source.online.HttpSource,
            isUnmetered = source is eu.kanade.tachiyomi.source.UnmeteredSource,
            normalizedLang = SourceDataUtils.normalizeLanguage(source.lang),
        )
    }

    /**
     * Returns the current runtime availability & error state for [sourceId].
     */
    fun getSourceState(sourceId: Long): SourceState {
        return sourceStateRegistry[sourceId] ?: SourceState(sourceId = sourceId)
    }

    /**
     * Returns a type-safe preferences wrapper for a [ConfigurableSource], or `null` if not configurable.
     */
    fun getTypedSourcePreferences(sourceId: Long): TypedSourcePreferences? {
        val prefs = getSourcePreferences(sourceId) ?: return null
        return TypedSourcePreferences(prefs)
    }

    /**
     * Returns the normalized ISO language tag for [sourceId], or `null` if not found.
     */
    fun getNormalizedSourceLanguage(sourceId: Long): String? {
        val source = getSource(sourceId) ?: return null
        return SourceDataUtils.normalizeLanguage(source.lang)
    }

    /**
     * Serializes a [FilterList]'s current user-selected states to JSON.
     */
    fun serializeFilters(filters: FilterList): String = FilterSerializer.serialize(filters)

    /**
     * Restores previously serialized JSON filter states onto [filters].
     */
    fun restoreFilters(filters: FilterList, serializedJson: String): FilterList =
        FilterSerializer.restore(filters, serializedJson)

    /**
     * Returns headers required to load/stream images from this source (e.g. anti-leech Referer / User-Agent).
     */
    fun getSourceHeaders(sourceId: Long): okhttp3.Headers? {
        val source = getSource(sourceId) ?: return null
        return (source as? eu.kanade.tachiyomi.source.online.HttpSource)?.headers
    }

    /**
     * Executes the source's custom [HttpSource.getImage] method.
     * This ensures any custom cookies, headers, or progress trackers from the source are respected.
     */
    suspend fun getImageResponse(sourceId: Long, page: Page, existingSize: Long = 0L): okhttp3.Response =
        runSourceCall(sourceId, "getImageResponse") { source ->
            if (source is eu.kanade.tachiyomi.source.online.HttpSource) {
                source.getImage(page, existingSize)
            } else {
                val req = okhttp3.Request.Builder().url(page.imageUrl ?: page.url).build()
                getOkHttpClient().newCall(req).execute()
            }
        }

    /**
     * Downloads an entire chapter in-process to the designated output folder, returning a Flow of download progress.
     * Optionally packages the chapter into a `.cbz` archive with `ComicInfo.xml` when [saveAsCbz] is true.
     */
    fun downloadChapter(
        sourceId: Long,
        chapter: SChapter,
        outputDir: java.io.File,
        pages: List<Page>? = null,
        saveAsCbz: Boolean = false,
        manga: eu.kanade.tachiyomi.source.model.SManga? = null,
    ): kotlinx.coroutines.flow.Flow<mihon.kit.download.DownloadStatus> {
        return mihon.kit.download.ChapterDownloader.downloadChapter(sourceId, chapter, outputDir, pages, saveAsCbz, manga)
    }

    /**
     * Packages a directory of chapter page images into a standard `.cbz` archive with ComicInfo.xml metadata.
     */
    suspend fun packageChapterToCbz(
        chapterDir: java.io.File,
        targetCbzFile: java.io.File,
        manga: eu.kanade.tachiyomi.source.model.SManga? = null,
        chapter: SChapter? = null,
        deleteSourceAfter: Boolean = true,
    ): java.io.File {
        return mihon.kit.download.CbzPacker.packageToCbz(chapterDir, targetCbzFile, manga, chapter, deleteSourceAfter)
    }

    // =========================================================================
    // Online Extension Repositories & Catalog Fetcher (Mihon Extension Repos)
    // =========================================================================

    private var repoService: mihon.kit.repo.ExtensionRepoService? = null

    /**
     * Returns the [mihon.kit.repo.ExtensionRepoService] instance to fetch online extension catalogs,
     * add/remove repos, and download extension APKs.
     */
    fun getExtensionRepoService(context: Context): mihon.kit.repo.ExtensionRepoService {
        return repoService ?: synchronized(this) {
            repoService ?: mihon.kit.repo.ExtensionRepoService(
                context = context.applicationContext,
                client = getOkHttpClient(),
            ).also { repoService = it }
        }
    }

    private var updateManager: mihon.kit.repo.ExtensionUpdateManager? = null

    /**
     * Returns the [mihon.kit.repo.ExtensionUpdateManager] for safe per-package locked updates,
     * automatic/manual rollback, and batch updates.
     */
    fun getExtensionUpdateManager(context: Context): mihon.kit.repo.ExtensionUpdateManager {
        return updateManager ?: synchronized(this) {
            updateManager ?: mihon.kit.repo.ExtensionUpdateManager(context.applicationContext).also {
                updateManager = it
            }
        }
    }

    // =========================================================================
    // Physical Package Installers (Mihon PackageInstaller, Legacy & Shizuku)
    // =========================================================================

    private var packageInstaller: mihon.kit.installer.ExtensionPackageInstaller? = null

    /**
     * Returns the [mihon.kit.installer.ExtensionPackageInstaller] to physically install extension APKs
     * onto Android using PackageInstaller.Session, Legacy Intent, or Shizuku silent installation.
     */
    fun getPackageInstaller(context: Context): mihon.kit.installer.ExtensionPackageInstaller {
        return packageInstaller ?: synchronized(this) {
            packageInstaller ?: mihon.kit.installer.ExtensionPackageInstaller(context.applicationContext).also {
                packageInstaller = it
            }
        }
    }
}



