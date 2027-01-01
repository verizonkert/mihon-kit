# MihonKit v1.3.0 ⛩️

**MihonKit v1.3.0** completes the full extension update, caching, resumable APK download, and safe replacement/rollback lifecycle for the headless **MihonKit** Android Extension SDK.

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
    implementation("com.github.verizonkert:mihon-kit:1.3.0")
}
```

---

## 🚀 What's New in v1.3.0

### 1. 🔄 Update Detection & Conditional Caching (`ExtensionRepoService`)
- **HTTP Conditional Caching**: Supports `ETag` / `If-None-Match` / `Last-Modified` / `If-Modified-Since` / `304 Not Modified`, `forceRefresh = true` (`CacheControl.FORCE_NETWORK`), and `clearRepositoryCache()`.
- **Standalone Multi-Repo Fetch**: Added `fetchRepositories(repoUrls, forceRefresh)`.
- **Compatibility & Rebuild Detection**: Added `isExtensionCompatible(extension, appVersionCode)` (`libVersion`, `minAppVersion`, `maxAppVersion`), `sha256` on `LoadedExtension` for same-version rebuild detection (`isRebuild`), and `isBreakingChange` / `breakingChangeVersion` / major semver bump detection on `ExtensionUpdateInfo`.
- **Pre-Download `HEAD` Metadata**: Added `fetchExtensionMetadata()` (`RemoteArtifactMetadata`) with graceful `405` / `501` fallback.

### 2. 📥 Atomic, Resumable APK Downloads & Cache Management
- **Atomic `.part` Downloads**: Downloads extension APKs to `.part` before renaming to final `.apk`.
- **Resume & Recovery**: Supports HTTP `Range` / `206` with `If-Range`, plus automatic HTTP `416` recovery.
- **Verification & Guards**: Added `ExtensionDownloadConfig` (`expectedSha256`, `maxBytes`, `maxRetries`, `retryDelayMs`, `resume`, `onProgress`), `downloadExtensionApksBatch()`, `clearDownloadCache()`, `removeCachedItem(pkgOrPrefix, keepVersion)`, and `ExtensionSecurityValidator.safeExtractZip()` (Zip Slip + size + entry-count guards).

### 3. 🛡️ Safe Replacement & Rollback (`ExtensionUpdateManager`)
- **Per-Package Locking & Eviction**: `MihonKit.getExtensionUpdateManager(context)` uses per-package `Mutex` locks and evicts active runtime instances before swapping APKs.
- **Automatic & Manual Reversible Rollback**: Automatically restores the previous working APK on corrupt/failing bundles, and supports `canRollback`, `hasPreviousVersion`, `getRollbackVersions`, reversible `rollback()`, and `uninstallManagedExtension()` cleanup.
- **Single & Batch Updates**: Added `update(update, repoService, onProgress)` and `updateAll(repoService, includeBreaking, repoUrls)`.
