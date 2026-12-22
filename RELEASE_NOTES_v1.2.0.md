# MihonKit v1.2.0 ⛩️

**MihonKit v1.2.0** refocuses the library into a clean, **headless (non-UI) Android Extension SDK** with zero Jetpack Compose, Coil, or Jetpack WorkManager dependencies.

---

### 📦 Quick Start (Tokenless Maven)

Add repository to your root `settings.gradle.kts`:
```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven {
            url = uri("https://raw.githubusercontent.com/verizonkert/mihon-kit/mvn-repo")
        }
    }
}
```

Add dependency to `app/build.gradle.kts`:
```kotlin
dependencies {
    implementation("com.github.verizonkert:mihon-kit:1.2.0")
}
```

---

## 🚀 What's New in v1.2.0

### 1. ⚙️ Extension Runtime, Lifecycle & Diagnostics
- **API Compatibility Checks (`ExtensionCompatibility`)**: Validates `tachiyomix.extensionLib` (`1.2..1.9`) before instantiation.
- **Lifecycle Management**: Added `unloadExtension(packageName)`, `unloadAllExtensions()`, `reloadExtensionApk(...)`, and `reloadInstalledExtension(...)` with `AutoCloseable` source cleanup and `ClassLoader` release.
- **Structured Diagnostics**: Added `loadAllInstalledExtensionsWithDiagnostics(context)` returning `ExtensionBatchLoadResult` (`loaded` + `failures: List<ExtensionLoadFailure>`), plus `getLoadFailures()` / `clearLoadFailures()`.
- **Crash Isolation**: Wrapped source calls in `runSourceCall()`, isolating `LinkageError`s into `ExtensionRuntimeException`.

### 2. 🌐 Extension Repository Management & Trust
- **URL Validation & Ordered Persistence**: Added `validateRepoUrl()`, strict `requireReachable` option on `addRepo()`, and priority-ordered persistence across restarts.
- **Prioritization & Health**: Added `setRepoPriority()`, `setRepoEnabled()`, `checkRepoHealth()`, and `refreshAllRepos()` returning `RepoRefreshResult` (`HEALTHY`, `UNREACHABLE`, `INVALID_RESPONSE`, `PARSE_ERROR`).
- **Deterministic Deduplication & Updates**: Resolves duplicate packages by highest `code`, breaking ties by repository `priority`; added `findAvailableUpdates()` (`ExtensionUpdateInfo`).
- **Fingerprint Trust Store**: Added `trustFingerprint()`, `revokeFingerprint()`, `isFingerprintTrusted()`, `updateRepoSigningFingerprint()`, and propagated `repoSigningKeyFingerprint` onto `AvailableExtension`.

### 3. 🔌 Unified Source API
- **`SourceResult<out T>`**: Added `SourceResult.Success` / `SourceResult.Error` and `*Result` variants (`getPopularMangaResult`, `getLatestUpdatesResult`, `searchMangaResult`, `getMangaUpdateResult`, `getPageListResult`, `getImageUrlResult`) with `CancellationException` safety.
- **Capabilities & State**: Added `getSourceCapabilities(sourceId)` and `getSourceState(sourceId)` (`UNKNOWN`, `AVAILABLE`, `DEGRADED`, `UNAVAILABLE`).
- **Image URL Refresh & Retries**: Added `forceRefresh` and `maxRetries` on `getImageUrl(...)`.
- **Filter Serialization & Typed Preferences**: Added `FilterSerializer` (`serializeFilters` / `restoreFilters`), `TypedSourcePreferences` (`getTypedSourcePreferences`), and `SourceDataUtils`.

### 4. 📥 Headless Chapter Downloader
- **Pure-Kotlin Downloader**: Added `DownloadConfig`, `DownloadRetryPolicy`, `DownloadStorageChecker` (`InsufficientStorageException`), configurable page `concurrency`, exponential-backoff retries, `Range` header resume fallback, and cancellation `.tmp` cleanup.

### 5. 🧹 Headless SDK Refactor (Breaking Changes)
- Removed UI and app-layer modules/dependencies from `:mihon-kit`:
  - Removed Compose Reader (`MihonReader`, `BorderCropProcessor`, `ReaderColorFilter`, `SpreadTransformer`), `ExtensionFilterBottomSheet`, and `ExtensionPreferencesScreen`.
  - Removed `LocalSource`, `BackupManager`, `FetchInterval`, `LibraryUpdateFilterParser`, `DownloadAutomationManager`, `ChapterDownloadWorker`, and `DownloadQueueManager`.
  - Removed `androidx.compose.*`, `androidx.preference`, `coil-compose`, `coil-network-okhttp`, and `androidx.work` dependencies from `:mihon-kit`.
