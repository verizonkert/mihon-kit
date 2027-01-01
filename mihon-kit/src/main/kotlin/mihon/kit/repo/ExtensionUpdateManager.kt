package mihon.kit.repo

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mihon.kit.MihonKit
import mihon.kit.model.ExtensionBatchItemResult
import mihon.kit.model.ExtensionDownloadConfig
import mihon.kit.model.ExtensionUpdateInfo
import mihon.kit.model.LoadedExtension
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Manages safe extension APK replacement, per-package locking, automatic & manual reversible
 * rollback, uninstall cleanup, and single/batch extension updates.
 */
class ExtensionUpdateManager internal constructor(
    private val context: Context?,
    private val managedRootDir: File,
    private val downloadCacheDir: File,
) {
    constructor(context: Context) : this(
        context = context.applicationContext,
        managedRootDir = File(context.filesDir, "managed_extensions"),
        downloadCacheDir = File(context.cacheDir, "extension_apks"),
    )

    internal constructor(managedRootDir: File, downloadCacheDir: File) : this(
        context = null,
        managedRootDir = managedRootDir,
        downloadCacheDir = downloadCacheDir,
    )

    private val packageLocks = ConcurrentHashMap<String, Mutex>()

    private fun lockFor(packageName: String): Mutex =
        packageLocks.getOrPut(packageName) { Mutex() }

    private fun pkgDir(packageName: String): File = File(managedRootDir, packageName)
    private fun currentApkFile(packageName: String): File = File(pkgDir(packageName), "current.apk")
    private fun activeVersionFile(packageName: String): File = File(pkgDir(packageName), "active_version.txt")
    private fun historyDir(packageName: String): File = File(pkgDir(packageName), "history")

    private fun readActiveVersion(packageName: String): Long? {
        val f = activeVersionFile(packageName)
        return if (f.exists()) f.readText().trim().toLongOrNull() else null
    }

    private fun writeActiveVersion(packageName: String, versionCode: Long) {
        pkgDir(packageName).mkdirs()
        activeVersionFile(packageName).writeText(versionCode.toString())
    }

    /**
     * Returns `true` if a previous version backup exists on disk for [packageName].
     */
    fun hasPreviousVersion(packageName: String): Boolean = getRollbackVersions(packageName).isNotEmpty()

    /**
     * Alias for [hasPreviousVersion].
     */
    fun canRollback(packageName: String): Boolean = hasPreviousVersion(packageName)

    /**
     * Returns all available rollback `versionCode`s for [packageName] sorted newest-first.
     */
    fun getRollbackVersions(packageName: String): List<Long> {
        val hDir = historyDir(packageName)
        if (!hDir.exists() || !hDir.isDirectory) return emptyList()
        return hDir.listFiles()
            ?.mapNotNull { file ->
                if (file.isFile && file.extension == "apk") {
                    file.nameWithoutExtension.toLongOrNull()
                } else {
                    null
                }
            }
            ?.sortedDescending()
            ?: emptyList()
    }

    /**
     * Safely installs or replaces an extension APK under a per-package [Mutex].
     * Evicts any active runtime instance before swapping, keeps up to [keepPreviousVersions]
     * previous versions on disk, and automatically rolls back if [loader] fails.
     */
    suspend fun installOrUpdateFromApk(
        packageName: String,
        newApkFile: File,
        versionCode: Long,
        expectedSigningFingerprint: String? = null,
        keepPreviousVersions: Int = 2,
        loader: suspend (apkFile: File, expectedFingerprint: String?) -> LoadedExtension = { apk, fp ->
            val ctx = context ?: throw IllegalStateException("Context is required for default APK loading.")
            MihonKit.loadExtensionApk(ctx, apk, fp)
        },
    ): LoadedExtension = lockFor(packageName).withLock {
        withContext(Dispatchers.IO) {
            require(newApkFile.exists() && newApkFile.isFile) { "APK does not exist: ${newApkFile.absolutePath}" }
            pkgDir(packageName).mkdirs()
            historyDir(packageName).mkdirs()

            val currentFile = currentApkFile(packageName)
            val prevVersion = readActiveVersion(packageName)
            var backupFile: File? = null

            // 1. Snapshot existing active APK into history before eviction/swap
            if (currentFile.exists() && currentFile.length() > 0L) {
                val backupCode = prevVersion ?: (versionCode - 1L).coerceAtLeast(0L)
                backupFile = File(historyDir(packageName), "$backupCode.apk")
                currentFile.copyTo(backupFile, overwrite = true)
            }

            // 2. Evict active runtime instance before swapping files
            MihonKit.unloadExtension(packageName)

            try {
                // 3. Stage & swap new APK
                newApkFile.copyTo(currentFile, overwrite = true)
                val loaded = loader(currentFile, expectedSigningFingerprint)
                writeActiveVersion(packageName, loaded.versionCode)
                pruneHistory(packageName, keepPreviousVersions.coerceAtLeast(1))
                loaded
            } catch (e: CancellationException) {
                restoreBackup(packageName, backupFile, prevVersion, expectedSigningFingerprint, loader)
                throw e
            } catch (t: Throwable) {
                // Automatic rollback on broken/corrupt bundle
                restoreBackup(packageName, backupFile, prevVersion, expectedSigningFingerprint, loader)
                throw t
            }
        }
    }

    private suspend fun restoreBackup(
        packageName: String,
        backupFile: File?,
        prevVersion: Long?,
        expectedFingerprint: String?,
        loader: suspend (File, String?) -> LoadedExtension,
    ) {
        val currentFile = currentApkFile(packageName)
        if (backupFile != null && backupFile.exists()) {
            runCatching {
                backupFile.copyTo(currentFile, overwrite = true)
                backupFile.delete()
                if (prevVersion != null) writeActiveVersion(packageName, prevVersion)
                loader(currentFile, expectedFingerprint)
            }
        } else {
            currentFile.delete()
            activeVersionFile(packageName).delete()
        }
    }

    private fun pruneHistory(packageName: String, keepCount: Int) {
        val versions = getRollbackVersions(packageName)
        if (versions.size <= keepCount) return
        versions.drop(keepCount).forEach { oldCode ->
            File(historyDir(packageName), "$oldCode.apk").delete()
        }
    }

    /**
     * Rolls back [packageName] to [targetVersion] (or the most recent previous version if null).
     * Reversible: the current version is saved into history before swapping, so calling
     * [rollback] again swaps forward.
     */
    suspend fun rollback(
        packageName: String,
        targetVersion: Long? = null,
        expectedSigningFingerprint: String? = null,
        loader: suspend (apkFile: File, expectedFingerprint: String?) -> LoadedExtension = { apk, fp ->
            val ctx = context ?: throw IllegalStateException("Context is required for default APK loading.")
            MihonKit.loadExtensionApk(ctx, apk, fp)
        },
    ): LoadedExtension = lockFor(packageName).withLock {
        withContext(Dispatchers.IO) {
            val versions = getRollbackVersions(packageName)
            val chosenVersion = targetVersion ?: versions.firstOrNull()
                ?: throw IllegalStateException("No previous version available to rollback for $packageName")

            val targetBackup = File(historyDir(packageName), "$chosenVersion.apk")
            require(targetBackup.exists() && targetBackup.isFile) {
                "Rollback APK for version $chosenVersion not found for $packageName"
            }

            val currentFile = currentApkFile(packageName)
            val currentVersion = readActiveVersion(packageName)

            // Save current APK into history for reversible rollback
            val tempSwap = File(pkgDir(packageName), "rollback_swap.apk")
            targetBackup.copyTo(tempSwap, overwrite = true)

            if (currentFile.exists() && currentVersion != null && currentVersion != chosenVersion) {
                val forwardBackup = File(historyDir(packageName), "$currentVersion.apk")
                currentFile.copyTo(forwardBackup, overwrite = true)
            }

            targetBackup.delete()
            MihonKit.unloadExtension(packageName)

            tempSwap.copyTo(currentFile, overwrite = true)
            tempSwap.delete()

            val loaded = loader(currentFile, expectedSigningFingerprint)
            writeActiveVersion(packageName, loaded.versionCode)
            loaded
        }
    }

    /**
     * Unloads [packageName] and deletes its active APK and all rollback backups.
     */
    suspend fun uninstallManagedExtension(packageName: String): Boolean = lockFor(packageName).withLock {
        withContext(Dispatchers.IO) {
            val unloaded = MihonKit.unloadExtension(packageName)
            val dir = pkgDir(packageName)
            val deleted = if (dir.exists()) dir.deleteRecursively() else false
            unloaded || deleted
        }
    }

    /**
     * Single-extension update helper: downloads the APK with progress reporting and safely
     * replaces/loads it with automatic rollback on failure.
     */
    suspend fun update(
        update: ExtensionUpdateInfo,
        repoService: ExtensionRepoService,
        downloadConfig: ExtensionDownloadConfig = ExtensionDownloadConfig(),
        keepPreviousVersions: Int = 2,
        onProgress: ((bytesRead: Long, totalBytes: Long) -> Unit)? = null,
        loader: suspend (apkFile: File, expectedFingerprint: String?) -> LoadedExtension = { apk, fp ->
            val ctx = context ?: throw IllegalStateException("Context is required for default APK loading.")
            MihonKit.loadExtensionApk(ctx, apk, fp)
        },
    ): LoadedExtension {
        val mergedConfig = if (onProgress != null) {
            downloadConfig.copy(onProgress = onProgress)
        } else {
            downloadConfig
        }
        val apkFile = repoService.downloadExtensionApk(
            extension = update.available,
            destinationDir = downloadCacheDir,
            config = mergedConfig,
        )
        return installOrUpdateFromApk(
            packageName = update.available.pkg,
            newApkFile = apkFile,
            versionCode = update.available.code,
            expectedSigningFingerprint = update.available.repoSigningKeyFingerprint,
            keepPreviousVersions = keepPreviousVersions,
            loader = loader,
        )
    }

    /**
     * Batch update helper across saved repos or explicit [repoUrls], respecting [includeBreaking]
     * and returning partial-failure-safe [ExtensionBatchItemResult]s.
     */
    suspend fun updateAll(
        repoService: ExtensionRepoService,
        installedExtensions: List<LoadedExtension> = MihonKit.getAllExtensions(),
        includeBreaking: Boolean = true,
        repoUrls: List<String>? = null,
        downloadConfig: ExtensionDownloadConfig = ExtensionDownloadConfig(),
        keepPreviousVersions: Int = 2,
        onProgress: ((pkg: String, bytesRead: Long, totalBytes: Long) -> Unit)? = null,
        loader: suspend (apkFile: File, expectedFingerprint: String?) -> LoadedExtension = { apk, fp ->
            val ctx = context ?: throw IllegalStateException("Context is required for default APK loading.")
            MihonKit.loadExtensionApk(ctx, apk, fp)
        },
    ): List<ExtensionBatchItemResult<LoadedExtension>> {
        val catalog = if (repoUrls != null) {
            repoService.fetchRepositories(repoUrls).extensions
        } else {
            repoService.fetchAllAvailableExtensions()
        }

        val updates = repoService.findAvailableUpdates(
            installedExtensions = installedExtensions,
            availableExtensions = catalog,
        ).filter { includeBreaking || !it.isBreakingChange }

        return updates.map { upd ->
            try {
                val loaded = update(
                    update = upd,
                    repoService = repoService,
                    downloadConfig = downloadConfig,
                    keepPreviousVersions = keepPreviousVersions,
                    onProgress = onProgress?.let { cb -> { r, t -> cb(upd.available.pkg, r, t) } },
                    loader = loader,
                )
                ExtensionBatchItemResult.Success(upd.available.pkg, loaded)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                ExtensionBatchItemResult.Failure(upd.available.pkg, t)
            }
        }
    }
}
