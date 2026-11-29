package com.example.system

import android.app.ActivityManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.FileProvider
import com.example.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

data class ApkBuildMetadata(
    val versionName: String,
    val versionCode: Int,
    val packageName: String,
    val apkSizeMb: String,
    val sha256Checksum: String,
    val minSdkVersion: Int,
    val isStandaloneUniversalApk: Boolean,
    val supportedAbis: List<String>,
    val isSystemLowRamDevice: Boolean,
    val isPlayIntegrityLocked: Boolean = false
)

data class SavedApkResult(
    val uri: Uri?,
    val fileName: String,
    val bytesWritten: Long,
    val hadSplitConfigs: Boolean,
    val savedToDownloads: Boolean,
    val lowRamGoEdition: Boolean
)

sealed interface UpdateCheckResult {
    data object Idle : UpdateCheckResult
    data object Checking : UpdateCheckResult
    data class UpToDate(val currentVersion: String) : UpdateCheckResult
    data class UpdateAvailable(
        val latestVersionName: String,
        val latestVersionCode: Int,
        val downloadUrl: String,
        val releaseNotes: String,
        val goDownloadUrl: String? = null
    ) : UpdateCheckResult
    data class OfflineBlocked(val message: String) : UpdateCheckResult
    data class Error(val message: String) : UpdateCheckResult
}

/**
 * Handles Creator-Program-compliant single-file APK export/backup/sharing
 * (via MediaStore Downloads, SAF & FileProvider), Android Go Low-RAM detection,
 * and Auto-Update Manifest checking.
 */
class ApkExportAndUpdater(private val context: Context) {

    companion object {
        private const val TAG = "ApkExportUpdater"
        private const val APK_MIME = "application/vnd.android.package-archive"

        fun normalizeUpdateUrl(rawUrl: String): String {
            val trimmed = rawUrl.trim()
            if (!trimmed.startsWith("https://")) return trimmed
            val parsed = runCatching { Uri.parse(trimmed) }.getOrNull() ?: return trimmed
            val host = parsed.host?.lowercase().orEmpty()
            if (host == "github.com" || host == "www.github.com") {
                val segments = parsed.pathSegments
                // Preserve direct asset download URLs such as .../releases/latest/download/release.json
                if (segments.size >= 4 && segments[2] == "releases" &&
                    (segments[3] == "latest" && segments.getOrNull(4) == "download" || segments[3] == "download")
                ) {
                    return trimmed
                }
                if (segments.size >= 2) {
                    val owner = segments[0]
                    val repo = segments[1].removeSuffix(".git")
                    if (owner.isNotBlank() && repo.isNotBlank()) {
                        return "https://api.github.com/repos/$owner/$repo/releases/latest"
                    }
                }
            }
            return trimmed
        }

        fun extractReleaseJsonAssetUrl(body: String): String? {
            return runCatching {
                val json = JSONObject(body)
                val assets = json.optJSONArray("assets") ?: return@runCatching null
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    val name = asset.optString("name", "")
                    val url = asset.optString("browser_download_url", "")
                    if (name.equals("release.json", ignoreCase = true) && url.startsWith("https://")) {
                        return@runCatching url
                    }
                }
                null
            }.getOrNull()
        }

        fun parseUpdateJson(
            body: String,
            fallbackUrl: String,
            currentVersionCode: Int,
            currentVersionName: String
        ): UpdateCheckResult {
            val json = runCatching { JSONObject(body) }.getOrNull()
                ?: return UpdateCheckResult.Error(
                    "Remote release feed unavailable — you can still save the current v$currentVersionName APK."
                )

            // 1. Standard release.json manifest format
            if (json.has("versionCode")) {
                val remoteCode = json.optInt("versionCode", currentVersionCode)
                val remoteName = json.optString("versionName", currentVersionName).ifBlank { currentVersionName }
                val downloadUrl = json.optString("downloadUrl", fallbackUrl).ifBlank { fallbackUrl }
                val goDownloadUrl = json.optString("goDownloadUrl", "")
                    .ifBlank { json.optString("lowRamDownloadUrl", "") }
                    .takeIf { it.startsWith("https://") }
                val notes = json.optString("releaseNotes", "Security and keyboard performance improvements.")
                return if (remoteCode > currentVersionCode) {
                    UpdateCheckResult.UpdateAvailable(
                        latestVersionName = remoteName,
                        latestVersionCode = remoteCode,
                        downloadUrl = downloadUrl,
                        releaseNotes = notes,
                        goDownloadUrl = goDownloadUrl
                    )
                } else {
                    UpdateCheckResult.UpToDate(currentVersionName)
                }
            }

            // 2. GitHub Releases API response format
            if (json.has("tag_name") || json.has("assets")) {
                val tagName = json.optString("tag_name", "")
                val releaseName = json.optString("name", "")
                val releaseBody = json.optString("body", "")
                val htmlUrl = json.optString("html_url", fallbackUrl)

                var standardApkUrl: String? = null
                var goApkUrl: String? = null
                val assets = json.optJSONArray("assets")
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val asset = assets.optJSONObject(i) ?: continue
                        val name = asset.optString("name", "").lowercase()
                        val url = asset.optString("browser_download_url", "")
                        if (name.endsWith(".apk") && url.startsWith("https://")) {
                            if (name.contains("go") || name.contains("lowram")) {
                                if (goApkUrl == null) goApkUrl = url
                            } else {
                                if (standardApkUrl == null) standardApkUrl = url
                            }
                        }
                    }
                }

                val codeRegex = Regex("(?i)(?:versionCode|code)\\s*[:=#_-]?\\s*(\\d+)")
                val digitsRegex = Regex("(\\d+)")
                val remoteCode = codeRegex.find(releaseBody)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: codeRegex.find(releaseName)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: digitsRegex.find(tagName)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: digitsRegex.find(releaseName)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: currentVersionCode

                val verRegex = Regex("v?(\\d+(?:\\.\\d+)*)")
                val remoteName = verRegex.find(tagName)?.groupValues?.getOrNull(1)
                    ?: verRegex.find(releaseName)?.groupValues?.getOrNull(1)
                    ?: remoteCode.toString()

                val downloadUrl = standardApkUrl ?: goApkUrl ?: htmlUrl
                val notes = releaseBody.trim().take(280).ifBlank {
                    releaseName.ifBlank { "Latest GitHub APK release." }
                }

                return if (remoteCode > currentVersionCode) {
                    UpdateCheckResult.UpdateAvailable(
                        latestVersionName = remoteName,
                        latestVersionCode = remoteCode,
                        downloadUrl = downloadUrl,
                        releaseNotes = notes,
                        goDownloadUrl = goApkUrl
                    )
                } else {
                    UpdateCheckResult.UpToDate(currentVersionName)
                }
            }

            return UpdateCheckResult.Error(
                "Unrecognized update manifest format — paste your GitHub repo URL or release.json link."
            )
        }
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    fun hasSplitApks(): Boolean = !context.applicationInfo.splitSourceDirs.isNullOrEmpty()

    fun recommendedExportFileName(lowRamGoEdition: Boolean): String {
        return if (lowRamGoEdition) {
            "Cboard-AndroidGo-LowRam-v${BuildConfig.VERSION_NAME}.apk"
        } else {
            "Cboard-v${BuildConfig.VERSION_NAME}.apk"
        }
    }

    suspend fun getInstalledApkMetadata(): ApkBuildMetadata = withContext(Dispatchers.IO) {
        val appInfo = context.applicationInfo
        val sourceApk = File(appInfo.sourceDir)
        val sizeMb = if (sourceApk.exists()) {
            String.format("%.2f MB", sourceApk.length() / (1024.0 * 1024.0))
        } else "N/A"
        val checksum = if (sourceApk.exists()) {
            computeSha256(sourceApk)
        } else "Unavailable"

        val isStandalone = appInfo.splitSourceDirs.isNullOrEmpty()
        val abis = if (sourceApk.exists()) inspectApkAbis(sourceApk) else emptyList()
        val playIntegrityLocked = if (sourceApk.exists()) detectPlayIntegrityProtection(sourceApk) else false

        val minSdk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            appInfo.minSdkVersion
        } else 24
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val isLowRam = am?.isLowRamDevice == true

        ApkBuildMetadata(
            versionName = BuildConfig.VERSION_NAME,
            versionCode = BuildConfig.VERSION_CODE,
            packageName = context.packageName,
            apkSizeMb = sizeMb,
            sha256Checksum = checksum,
            minSdkVersion = minSdk,
            isStandaloneUniversalApk = isStandalone,
            supportedAbis = abis,
            isSystemLowRamDevice = isLowRam,
            isPlayIntegrityLocked = playIntegrityLocked
        )
    }

    /**
     * Saves a single standalone .apk installation file directly to the system Downloads
     * folder on Android 10+ (API 29+) using MediaStore.Downloads with zero storage
     * permissions and atomic IS_PENDING commit.
     */
    suspend fun saveApkToDownloads(lowRamGoEdition: Boolean): Result<SavedApkResult> = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return@withContext Result.failure(
                UnsupportedOperationException("Direct MediaStore Downloads requires Android 10+; use folder picker.")
            )
        }
        val appInfo = context.applicationInfo
        val sourceApk = File(appInfo.sourceDir)
        if (!sourceApk.exists() || !sourceApk.canRead()) {
            return@withContext Result.failure(IllegalStateException("Installed APK file is not accessible."))
        }
        val hadSplitConfigs = !appInfo.splitSourceDirs.isNullOrEmpty()
        val fileName = recommendedExportFileName(lowRamGoEdition)

        var insertedUri: Uri? = null
        try {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, APK_MIME)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return@withContext Result.failure(IllegalStateException("Could not create APK in Downloads."))
            insertedUri = itemUri

            val out = runCatching { resolver.openOutputStream(itemUri, "wt") }.getOrNull()
                ?: resolver.openOutputStream(itemUri)
                ?: throw IllegalStateException("Could not open Downloads output stream.")

            val bytesWritten = out.use { stream ->
                writeStandaloneApk(sourceApk, stream)
            }

            if (bytesWritten <= 0L) {
                throw IllegalStateException("Exported APK was empty (0 bytes).")
            }

            val finishValues = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
            resolver.update(itemUri, finishValues, null, null)
            insertedUri = null

            Result.success(
                SavedApkResult(
                    uri = itemUri,
                    fileName = fileName,
                    bytesWritten = bytesWritten,
                    hadSplitConfigs = hadSplitConfigs,
                    savedToDownloads = true,
                    lowRamGoEdition = lowRamGoEdition
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save APK to MediaStore Downloads", e)
            insertedUri?.let { orphan ->
                runCatching { context.contentResolver.delete(orphan, null, null) }
            }
            Result.failure(e)
        }
    }

    /**
     * Writes the single .apk installation file to a SAF Document URI.
     * Truncates ("wt" with "w" fallback), flushes, verifies PK header and byte count,
     * and deletes any empty/partial document if writing fails.
     */
    suspend fun writeApkToUri(
        destinationUri: Uri,
        lowRamGoEdition: Boolean = false
    ): Result<SavedApkResult> = withContext(Dispatchers.IO) {
        try {
            val appInfo = context.applicationInfo
            val sourceApk = File(appInfo.sourceDir)
            if (!sourceApk.exists() || !sourceApk.canRead()) {
                cleanupFailedSafDocument(destinationUri)
                return@withContext Result.failure(IllegalStateException("Installed APK file is not accessible."))
            }

            val hadSplitConfigs = !appInfo.splitSourceDirs.isNullOrEmpty()
            val resolver = context.contentResolver
            val out = runCatching { resolver.openOutputStream(destinationUri, "wt") }.getOrNull()
                ?: resolver.openOutputStream(destinationUri)
                ?: run {
                    cleanupFailedSafDocument(destinationUri)
                    return@withContext Result.failure(IllegalStateException("Could not open destination file."))
                }

            val bytesWritten = out.use { stream ->
                writeStandaloneApk(sourceApk, stream)
            }
            if (bytesWritten <= 0L) {
                cleanupFailedSafDocument(destinationUri)
                return@withContext Result.failure(IllegalStateException("Saved APK file was empty (0 bytes)."))
            }

            Result.success(
                SavedApkResult(
                    uri = destinationUri,
                    fileName = recommendedExportFileName(lowRamGoEdition),
                    bytesWritten = bytesWritten,
                    hadSplitConfigs = hadSplitConfigs,
                    savedToDownloads = false,
                    lowRamGoEdition = lowRamGoEdition
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save APK to URI", e)
            cleanupFailedSafDocument(destinationUri)
            Result.failure(e)
        }
    }

    suspend fun createShareApkIntent(lowRamGoEdition: Boolean = false): Result<Intent> = withContext(Dispatchers.IO) {
        try {
            val appInfo = context.applicationInfo
            val sourceApk = File(appInfo.sourceDir)
            if (!sourceApk.exists() || !sourceApk.canRead()) {
                return@withContext Result.failure(IllegalStateException("Installed APK file is not accessible."))
            }

            val exportsDir = File(context.cacheDir, "exports").apply { mkdirs() }
            val fileName = recommendedExportFileName(lowRamGoEdition)
            val outFile = File(exportsDir, fileName)
            outFile.outputStream().use { stream ->
                writeStandaloneApk(sourceApk, stream)
            }
            if (!outFile.exists() || outFile.length() <= 0L) {
                return@withContext Result.failure(IllegalStateException("Failed to stage APK file for sharing."))
            }

            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                outFile
            )
            val subject = if (lowRamGoEdition) {
                "Cboard Android Go (Low-RAM) v${BuildConfig.VERSION_NAME} APK"
            } else {
                "Cboard Encrypted Keyboard v${BuildConfig.VERSION_NAME} APK"
            }
            val bodyText = if (lowRamGoEdition) {
                "Install Cboard v${BuildConfig.VERSION_NAME} (Android 7.0+ / Android Go Low-RAM ready). Open the .apk file in Files on your Android Go device to install."
            } else {
                "Install Cboard Encrypted Keyboard v${BuildConfig.VERSION_NAME} for zero-knowledge AES-256 messaging."
            }
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = APK_MIME
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, subject)
                putExtra(Intent.EXTRA_TEXT, bodyText)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooserTitle = if (lowRamGoEdition) "Share Cboard Android Go APK" else "Share Cboard APK for Sideloading"
            Result.success(Intent.createChooser(shareIntent, chooserTitle))
        } catch (e: Exception) {
            Log.e(TAG, "Failed to share APK", e)
            Result.failure(e)
        }
    }

    suspend fun checkForUpdates(
        manifestUrl: String,
        offlinePrivacyMode: Boolean
    ): UpdateCheckResult = withContext(Dispatchers.IO) {
        if (offlinePrivacyMode) {
            return@withContext UpdateCheckResult.OfflineBlocked(
                "Privacy Offline Mode is enabled — network update checks are blocked."
            )
        }
        val cleanUrl = manifestUrl.trim()
        if (!cleanUrl.startsWith("https://")) {
            return@withContext UpdateCheckResult.Error("Update URL must start with https:// (e.g. https://github.com/user/repo).")
        }

        val resolvedUrl = normalizeUpdateUrl(cleanUrl)

        try {
            val request = Request.Builder()
                .url(resolvedUrl)
                .header("Accept", "application/json")
                .header("User-Agent", "Cboard-Android/${BuildConfig.VERSION_NAME}")
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext UpdateCheckResult.Error(
                        "No published GitHub release found yet — push to main to build an unlocked APK, or save v${BuildConfig.VERSION_NAME} below."
                    )
                }
                val body = response.body?.string()?.trim().orEmpty()
                if (!body.startsWith("{")) {
                    return@withContext UpdateCheckResult.Error(
                        "Remote release feed unavailable — you can still save the current v${BuildConfig.VERSION_NAME} APK."
                    )
                }

                // If GitHub Release JSON attaches a structured release.json asset, prefer it
                val assetManifestUrl = extractReleaseJsonAssetUrl(body)
                if (assetManifestUrl != null && !resolvedUrl.endsWith("release.json", ignoreCase = true)) {
                    runCatching {
                        val assetReq = Request.Builder()
                            .url(assetManifestUrl)
                            .header("Accept", "application/json")
                            .header("User-Agent", "Cboard-Android/${BuildConfig.VERSION_NAME}")
                            .build()
                        client.newCall(assetReq).execute().use { assetResp ->
                            if (assetResp.isSuccessful) {
                                val assetBody = assetResp.body?.string()?.trim().orEmpty()
                                if (assetBody.startsWith("{")) {
                                    return@withContext parseUpdateJson(
                                        body = assetBody,
                                        fallbackUrl = assetManifestUrl,
                                        currentVersionCode = BuildConfig.VERSION_CODE,
                                        currentVersionName = BuildConfig.VERSION_NAME
                                    )
                                }
                            }
                        }
                    }
                }

                parseUpdateJson(
                    body = body,
                    fallbackUrl = resolvedUrl,
                    currentVersionCode = BuildConfig.VERSION_CODE,
                    currentVersionName = BuildConfig.VERSION_NAME
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Update check failed", e)
            UpdateCheckResult.Error(
                "Could not reach update server — you can still save the current v${BuildConfig.VERSION_NAME} APK."
            )
        }
    }

    private fun writeStandaloneApk(sourceApk: File, output: OutputStream): Long {
        val buffered = BufferedOutputStream(output, 65536)
        var copied = 0L
        FileInputStream(sourceApk).use { input ->
            val buffer = ByteArray(65536)
            var read: Int
            var checkedMagic = false
            while (input.read(buffer).also { read = it } != -1) {
                if (!checkedMagic && read >= 2) {
                    require(buffer[0] == 'P'.code.toByte() && buffer[1] == 'K'.code.toByte()) {
                        "Source APK header is invalid."
                    }
                    checkedMagic = true
                }
                buffered.write(buffer, 0, read)
                copied += read
            }
        }
        buffered.flush()
        val expected = sourceApk.length()
        require(expected <= 0L || copied == expected) {
            "Incomplete APK copy ($copied of $expected bytes)."
        }
        return copied
    }

    private fun cleanupFailedSafDocument(uri: Uri) {
        runCatching {
            DocumentsContract.deleteDocument(context.contentResolver, uri)
        }
    }

    private fun detectPlayIntegrityProtection(apkFile: File): Boolean {
        return runCatching {
            ZipFile(apkFile).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val name = entries.nextElement().name.lowercase()
                    if (name.contains("pairip")) {
                        return@runCatching true
                    }
                }
            }
            false
        }.getOrDefault(false)
    }

    private fun inspectApkAbis(apkFile: File): List<String> {
        return runCatching {
            val found = linkedSetOf<String>()
            ZipFile(apkFile).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val name = entries.nextElement().name
                    if (name.startsWith("lib/") && name.count { it == '/' } >= 2) {
                        val abi = name.substringAfter("lib/").substringBefore('/')
                        if (abi.isNotBlank()) found.add(abi)
                    }
                }
            }
            found.toList()
        }.getOrDefault(emptyList())
    }

    private fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(8192)
            var read: Int
            while (input.read(buf).also { read = it } != -1) {
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
