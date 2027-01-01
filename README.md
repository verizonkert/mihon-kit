# MihonKit ⛩️

[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](https://www.gnu.org/licenses/gpl-3.0)
[![Platform](https://img.shields.io/badge/Platform-Android-green.svg)]()
[![Kotlin](https://img.shields.io/badge/Language-Kotlin-purple.svg)]()

A lightweight, **headless (non-UI) Android Extension SDK** to discover, verify, install, load, and run **Mihon / Tachiyomi extension APKs** inside any Android application — with zero Compose, Coil, or Jetpack WorkManager dependencies.

---

## 📦 Installation (Zero Token / 100% Free & Open)

Clients can add `mihon-kit` directly without requiring any GitHub personal access tokens (PAT).

### Step 1: Add the Repository
In your root `settings.gradle.kts`:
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

### Step 2: Add the Dependency
In your app's `build.gradle.kts`:
```kotlin
dependencies {
    // Replace <version> with your desired release version tag
    implementation("com.github.verizonkert:mihon-kit:<version>")
}
```

### Step 3: Configure Android Permissions
In your `AndroidManifest.xml`, declare network permissions and `<queries>` so your app can discover installed Mihon extensions:
```xml
<manifest xmlns:android="http://schemas.android.com/apk/res/android">
    <uses-permission android:name="android.permission.INTERNET" />
    <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />
    <uses-permission android:name="android.permission.QUERY_ALL_PACKAGES" />

    <queries>
        <intent>
            <action android:name="tachiyomi.extension" />
        </intent>
    </queries>
</manifest>
```

---

## ✨ Features Included

### Headless Extension SDK

| Feature | Description |
| :--- | :--- |
| **Dynamic APK & Device Loading** | Load extensions directly from uninstalled APK files (`DelegateLastClassLoader` / `PathClassLoader`) or scan installed extension packages on the device. |
| **Runtime & Lifecycle** | `ExtensionCompatibility` (`1.2..1.9`), `unloadExtension`, `unloadAllExtensions`, `reload*`, `ExtensionLoadFailure` diagnostics (`loadAllInstalledExtensionsWithDiagnostics`), and `ExtensionRuntimeException` crash isolation. |
| **Repo Management & Trust** | `ExtensionRepoService` (`repo.json`, `index.min.json` / `index.json`) with URL validation, priority-ordered persistence, `ETag`/`304` conditional caching, `forceRefresh`, `fetchRepositories`, `HEAD` metadata, `checkRepoHealth`, `findAvailableUpdates` (`isRebuild`, `isBreakingChange`), and trusted SHA-256 fingerprint management. |
| **Safe APK Downloads & Updates** | Atomic `.part` APK downloads with `Range`/`206`/`If-Range`/`416` resume, SHA-256 checksum verification, retries, progress callbacks, cache management, `safeExtractZip` (Zip Slip guard), and `ExtensionUpdateManager` (per-package `Mutex` lock, auto/manual reversible rollback, `update`, `updateAll`). |
| **Cryptographic APK Verification** | `ExtensionSecurityValidator` extracts and verifies X.509 SHA-256 signing fingerprints before loading or installing APKs. |
| **Physical Package Installer** | `ExtensionPackageInstaller` supports `PackageInstaller.Session`, Legacy Intent, and silent **Shizuku** install/uninstall. |
| **Source API** | `SourceResult<T>` (`Success` / `Error`), `SourceCapabilities`, `SourceState`, `FilterSerializer`, `TypedSourcePreferences`, `getImageUrl(..., forceRefresh, maxRetries)`, anti-leech `Headers`, and `SourceDataUtils`. |
| **Headless Downloader** | Pure-Kotlin `ChapterDownloader` with `DownloadConfig`, `DownloadRetryPolicy`, `DownloadStorageChecker`, concurrent page downloads, HTTP 206 `Range` resume fallback, cancellation `.tmp` cleanup, and `CbzPacker` (`ComicInfo.xml`). |

---

## 🚀 Quick Start Example

```kotlin
class MyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // 1. Initialize once in Application
        MihonKit.initialize(this)
    }
}
```

```kotlin
// 2. Discover & load installed extensions with diagnostics
val batch = MihonKit.loadAllInstalledExtensionsWithDiagnostics(context)
val source = batch.loaded.first().sources.first()

// 3. Browse popular titles using SourceResult
when (val result = MihonKit.getPopularMangaResult(source.id, page = 1)) {
    is SourceResult.Success -> {
        result.data.mangas.forEach { println(it.title) }
    }
    is SourceResult.Error -> {
        println("Failed: ${result.message}")
    }
}

// 4. Download a chapter headlessly (with optional CBZ export)
val downloadFolder = File(context.filesDir, "downloads/${manga.title}/${chapter.name}")
MihonKit.downloadChapter(source.id, chapter, downloadFolder).collect { status ->
    when (status) {
        is DownloadStatus.Downloading -> println("Progress: ${(status.progress * 100).toInt()}%")
        is DownloadStatus.Completed -> println("Saved to ${status.outputDir.absolutePath}")
        is DownloadStatus.Error -> println("Error: ${status.cause.message}")
        is DownloadStatus.Queued -> println("Queued")
    }
}
```

---

## 📖 Documentation

Full developer documentation, API references, and ecosystem guides are available in the **[MihonKit Wiki](https://github.com/verizonkert/mihon-kit/wiki)**.

---

## 📄 License

This project is licensed under the **GNU General Public License v3.0 (GPL-3.0)**. See the [LICENSE](LICENSE) file for details.
