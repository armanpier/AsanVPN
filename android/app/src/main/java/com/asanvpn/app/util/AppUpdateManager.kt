package com.asanvpn.app.util

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.core.content.FileProvider
import com.asanvpn.app.data.CloudflareEdgeTester
import com.google.gson.Gson
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ConnectionSpec
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import android.widget.Toast
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import com.asanvpn.app.data.VpnRepository.Android7CompatTrustManager
import com.asanvpn.app.data.VpnRepository.Tls12SocketFactory

data class AppVersionInfo(
    val versionCode: Int,
    val versionName: String,
    val downloadUrl: String,
    val fallbackUrl: String? = null,
    val shareUrl: String? = null,
    val releaseNotes: String? = null,
    val totalSize: Long = 0L,
    val forceUpdate: Boolean = false,
    val abis: Map<String, AbiDownloadInfo>? = null
)

data class AbiDownloadInfo(
    val url: String,
    val fallbackUrl: String? = null,
    val size: Long = 0L
)

object AppUpdateManager {

    private val gson = Gson()

    private class ResilientDns : Dns {
        private val arvanEdgeIps by lazy {
            listOf(
                "185.143.234.134",
                "185.143.233.134",
                "185.143.234.133",
                "185.143.233.133",
                "185.143.232.133",
                "185.143.235.133",
                "37.32.3.52",
                "37.32.3.77",
                "37.32.3.137"
            ).mapNotNull { ip ->
                try { InetAddress.getByName(ip) } catch (_: Exception) { null }
            }
        }

        override fun lookup(hostname: String): List<InetAddress> {
            if (hostname.contains("arvanedge.ir") || hostname == "asancloud.top" || hostname.endsWith(".asancloud.top")) {
                return try {
                    val sys = Dns.SYSTEM.lookup(hostname).filter { addr ->
                        val h = addr.hostAddress ?: ""
                        !h.startsWith("10.10.") && h != "127.0.0.1" && h != "0.0.0.0"
                    }
                    if (sys.isNotEmpty()) sys else arvanEdgeIps
                } catch (_: Exception) {
                    arvanEdgeIps
                }
            }

            if (hostname.contains("workers.dev") || hostname.contains("hi-deploy") ||
                hostname == "spareone.icu" || hostname == "onthepoint.live") {
                val cleanIps = CloudflareEdgeTester.getWorkingCloudflareIps(hostname)
                if (cleanIps.isNotEmpty()) return cleanIps
            }
            return try {
                val sys = Dns.SYSTEM.lookup(hostname)
                val clean = sys.filter { addr ->
                    val h = addr.hostAddress ?: ""
                    !h.startsWith("10.10.") && h != "127.0.0.1" && h != "0.0.0.0"
                }
                if (clean.isNotEmpty()) clean else CloudflareEdgeTester.getWorkingCloudflareIps(hostname)
            } catch (e: Exception) {
                CloudflareEdgeTester.getWorkingCloudflareIps(hostname)
            }
        }
    }

    private val httpClient: OkHttpClient by lazy {
        val trustManager = Android7CompatTrustManager()
        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(null, arrayOf(trustManager), null)

        OkHttpClient.Builder()
            .sslSocketFactory(Tls12SocketFactory(sslContext.socketFactory), trustManager)
            .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS, ConnectionSpec.COMPATIBLE_TLS, ConnectionSpec.CLEARTEXT))
            .dns(ResilientDns())
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    fun getCurrentVersion(context: Context): Pair<Int, String> {
        return try {
            val packageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                packageInfo.longVersionCode.toInt()
            } else {
                @Suppress("DEPRECATION")
                packageInfo.versionCode
            }
            val name = packageInfo.versionName ?: "1.0.0"
            Pair(code, name)
        } catch (e: Exception) {
            Pair(5, "1.2.0")
        }
    }

    /**
     * Checks whether a remote version is newer than current app version.
     */
    fun isNewerVersion(remoteVersion: String, currentVersion: String): Boolean {
        try {
            val remoteParts = remoteVersion.trim().removePrefix("v").split(".").map { it.filter { ch -> ch.isDigit() }.toIntOrNull() ?: 0 }
            val currentParts = currentVersion.trim().removePrefix("v").split(".").map { it.filter { ch -> ch.isDigit() }.toIntOrNull() ?: 0 }
            val maxLen = maxOf(remoteParts.size, currentParts.size)
            for (i in 0 until maxLen) {
                val r = remoteParts.getOrElse(i) { 0 }
                val c = currentParts.getOrElse(i) { 0 }
                if (r > c) return true
                if (r < c) return false
            }
            return false
        } catch (e: Exception) {
            return false
        }
    }

    private fun sec(encoded: String): String {
        return try {
            val bytes = android.util.Base64.decode(encoded, android.util.Base64.DEFAULT)
            val decoded = ByteArray(bytes.size)
            val k = 0x5A
            for (i in bytes.indices) {
                decoded[i] = (bytes[i].toInt() xor k).toByte()
            }
            String(decoded, Charsets.UTF_8)
        } catch (e: Exception) {
            encoded
        }
    }

    fun getDevicePrimaryAbi(): String {
        val supported = Build.SUPPORTED_ABIS
        for (abi in supported) {
            if (abi.equals("arm64-v8a", ignoreCase = true)) return "arm64-v8a"
            if (abi.equals("armeabi-v7a", ignoreCase = true) || abi.equals("armeabi", ignoreCase = true)) return "armeabi-v7a"
        }
        return supported.firstOrNull() ?: "universal"
    }

    internal fun buildUpdateApkFilename(versionName: String?, isTv: Boolean): String {
        val raw = versionName?.trim().orEmpty()
            .removePrefix("v")
            .removePrefix("V")
            .replace(Regex("(?i)-tv$"), "")
        val cleanVer = raw.replace(Regex("[^0-9A-Za-z._-]"), "").trim('.')
        return if (isTv) {
            if (cleanVer.isNotEmpty()) "AsanVPN-TV-v$cleanVer.apk" else "AsanVPN-TV.apk"
        } else {
            if (cleanVer.isNotEmpty()) "AsanVPN-v$cleanVer.apk" else "AsanVPN.apk"
        }
    }

    internal fun isCompatibleContentDisposition(contentDisposition: String?, isTv: Boolean): Boolean {
        if (contentDisposition.isNullOrBlank()) return true
        val lower = contentDisposition.lowercase()
        if (!lower.contains(".apk")) return true
        val hasTvMarker = lower.contains("asanvpn-tv") || lower.contains("-tv-") || lower.contains("app-tv-")
        val hasMobileMarker = lower.contains("app-mobile-") || (lower.contains("asanvpn-v") && !hasTvMarker)
        return if (isTv) {
            hasTvMarker && !hasMobileMarker
        } else {
            !hasTvMarker
        }
    }

    internal fun isCompatibleEditionResponse(remoteEdition: String?, isTv: Boolean): Boolean {
        val norm = remoteEdition?.trim()?.lowercase()
        if (norm.isNullOrEmpty()) return !isTv // Legacy responses without edition field are mobile-only
        return if (isTv) norm == "tv" else norm == "mobile"
    }

    internal fun isCompatibleUpdateUrl(url: String, isTv: Boolean): Boolean {
        if (url.isBlank()) return false
        val lower = url.lowercase()
        val hasTvMarker = lower.contains("edition=tv") ||
            lower.contains("/download/tv") ||
            lower.contains("/downloads/tv") ||
            lower.contains("-tv-") ||
            lower.contains("asanvpn-tv")
        val hasMobileMarker = lower.contains("edition=mobile") ||
            lower.contains("app-mobile-") ||
            (lower.contains("asanvpn-v") && !hasTvMarker)
        return if (isTv) {
            hasTvMarker && !hasMobileMarker
        } else {
            !hasTvMarker
        }
    }

    /**
     * Check for update by querying fast Iranian domestic edge, direct VPS, and Cloudflare.
     */
    suspend fun checkForUpdate(context: Context): Result<AppVersionInfo?> = withContext(Dispatchers.IO) {
        val (currentCode, currentName) = getCurrentVersion(context)
        val deviceAbi = getDevicePrimaryAbi()
        val isTv = com.asanvpn.app.BuildConfig.IS_TV_EDITION
        val edition = if (isTv) "tv" else "mobile"
        val versionPath = if (isTv) "/api/v1/tv/version" else "/api/v1/app/version"
        val dlPath = if (isTv) "/download/tv" else "/download"
        val uaPrefix = if (isTv) "AsanVPN-TV" else "AsanVPN-Android"

        // 1. Try domestic endpoints first, passing device ABI (v7/v8) and edition (mobile/tv)
        val timestamp = System.currentTimeMillis()
        val workerUrls = listOf(
            "https://asancloud.top$versionPath?abi=$deviceAbi&edition=$edition&_t=$timestamp",
            "https://asanvpn-dashboard.armanpier-oxvrx.arvanedge.ir$versionPath?abi=$deviceAbi&edition=$edition&_t=$timestamp",
            "http://85.202.207.115$versionPath?abi=$deviceAbi&edition=$edition&_t=$timestamp",
            "https://asanvpn-worker.hi-deploy.workers.dev$versionPath?abi=$deviceAbi&edition=$edition&_t=$timestamp",
            "https://spareone.icu$versionPath?abi=$deviceAbi&edition=$edition&_t=$timestamp"
        )

        var gotAuthoritativeCompatibleResponse = false

        for (endpoint in workerUrls) {
            try {
                val request = Request.Builder()
                    .url(endpoint)
                    .header("User-Agent", "$uaPrefix/${currentName} ($deviceAbi)")
                    .header("X-Asan-Edition", edition)
                    .header("Cache-Control", "no-cache, no-store, must-revalidate")
                    .header("Pragma", "no-cache")
                    .get()
                    .build()

                httpClient.newCall(request).execute().use { response ->
                    SecuritySigner.updateClockOffsetFromHttpDate(response.header("Date"))
                    if (response.isSuccessful) {
                        val body = response.body?.string()
                        if (!body.isNullOrBlank()) {
                            val json = gson.fromJson(body, JsonObject::class.java)
                            SecuritySigner.updateClockOffsetFromServerEpoch(json.get("server_time")?.asLong)
                            val remoteEdition = json.get("edition")?.asString
                            if (!isCompatibleEditionResponse(remoteEdition, isTv)) {
                                AppLogger.logAdmin("Rejected mismatched edition update from $endpoint (expected=$edition, got=$remoteEdition)")
                                return@use
                            }
                            gotAuthoritativeCompatibleResponse = true
                            val blockedLegacyTv = json.get("blockedLegacyTv")?.asBoolean ?: false
                            if (blockedLegacyTv) {
                                AppLogger.logAdmin("Server flagged blockedLegacyTv at $endpoint; skipping fallback to GitHub")
                                return@withContext Result.success(null)
                            }
                            val remoteName = json.get("versionName")?.asString ?: ""
                            val remoteCode = json.get("versionCode")?.asInt ?: 0
                            var workerDownloadUrl = json.get("downloadUrl")?.asString ?: "https://asancloud.top$dlPath?abi=$deviceAbi&edition=$edition"
                            var fallbackDownloadUrl = json.get("fallbackUrl")?.asString ?: "https://asanvpn-dashboard.armanpier-oxvrx.arvanedge.ir$dlPath?abi=$deviceAbi&edition=$edition"
                            val defaultGhApk = if (isTv) "AsanVPN-TV-v$remoteName-universal.apk" else "AsanVPN-v$remoteName-universal.apk"
                            val githubAssetUrl = json.get("githubUrl")?.asString
                                ?: "https://github.com/armanpier/AsanVPN/releases/download/v$remoteName/$defaultGhApk"
                            val remoteShareUrl = json.get("shareUrl")?.asString?.trim()?.takeIf { it.isNotBlank() }
                            if (remoteShareUrl != null) {
                                val resolvedShare = AppShareHelper.resolvePublicShareUrl(remoteShareUrl)
                                com.asanvpn.app.data.PreferencesManager(context).cachedShareUrl = resolvedShare
                            }
                            val releaseNotes = json.get("releaseNotes")?.asString
                            var totalSize = json.get("totalSize")?.asLong ?: 0L
                            val force = json.get("forceUpdate")?.asBoolean ?: false

                            // Parse ABI-specific URLs if provided in "abis" JSON map
                            val abisMap = mutableMapOf<String, AbiDownloadInfo>()
                            if (json.has("abis") && json.get("abis").isJsonObject) {
                                val abisObj = json.getAsJsonObject("abis")
                                for (key in abisObj.keySet()) {
                                    val item = abisObj.getAsJsonObject(key)
                                    if (item != null) {
                                        val u = item.get("url")?.asString ?: ""
                                        val fb = item.get("fallbackUrl")?.asString
                                        val sz = item.get("size")?.asLong ?: 0L
                                        abisMap[key] = AbiDownloadInfo(url = u, fallbackUrl = fb, size = sz)
                                    }
                                }
                            }

                            if (abisMap.containsKey(deviceAbi)) {
                                val abiInfo = abisMap[deviceAbi]!!
                                if (abiInfo.url.isNotBlank()) workerDownloadUrl = abiInfo.url
                                if (!abiInfo.fallbackUrl.isNullOrBlank()) fallbackDownloadUrl = abiInfo.fallbackUrl
                                if (abiInfo.size > 0) totalSize = abiInfo.size
                            }

                            if (!isCompatibleUpdateUrl(workerDownloadUrl, isTv)) {
                                workerDownloadUrl = "https://asancloud.top$dlPath?abi=$deviceAbi&edition=$edition"
                            }
                            if (!isCompatibleUpdateUrl(fallbackDownloadUrl, isTv)) {
                                fallbackDownloadUrl = "https://asanvpn-dashboard.armanpier-oxvrx.arvanedge.ir$dlPath?abi=$deviceAbi&edition=$edition"
                            }

                            val isNewer = remoteCode > currentCode || isNewerVersion(remoteName, currentName)
                            if (isNewer && remoteName.isNotBlank()) {
                                return@withContext Result.success(
                                    AppVersionInfo(
                                        versionCode = remoteCode,
                                        versionName = remoteName,
                                        downloadUrl = workerDownloadUrl,
                                        fallbackUrl = fallbackDownloadUrl,
                                        shareUrl = remoteShareUrl?.let { AppShareHelper.resolvePublicShareUrl(it) },
                                        releaseNotes = releaseNotes,
                                        totalSize = totalSize,
                                        forceUpdate = force,
                                        abis = if (abisMap.isNotEmpty()) abisMap else null
                                    )
                                )
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                // Fallback to next endpoint or GitHub
            }
        }

        if (gotAuthoritativeCompatibleResponse) {
            return@withContext Result.success(null)
        }

        // 2. Fallback to GitHub Releases API (AsanVPN repo)
        try {
            val ghUrl = "https://api.github.com/repos/armanpier/AsanVPN/releases/latest"
            val ghRequest = Request.Builder()
                .url(ghUrl)
                .header("User-Agent", "AsanVPN-Android")
                .header("Accept", "application/vnd.github.v3+json")
                .header("Cache-Control", "no-cache")
                .get()
                .build()

            httpClient.newCall(ghRequest).execute().use { response ->
                if (response.isSuccessful) {
                    val body = response.body?.string()
                    if (!body.isNullOrBlank()) {
                        val json = gson.fromJson(body, JsonObject::class.java)
                        val tagName = json.get("tag_name")?.asString ?: ""
                        val remoteName = tagName.removePrefix("v").trim()
                        val releaseNotes = json.get("body")?.asString

                        var apkUrl: String? = null
                        var apkSize = 0L
                        val assets = json.getAsJsonArray("assets")
                        if (assets != null) {
                            val isTv = com.asanvpn.app.BuildConfig.IS_TV_EDITION
                            // Filter assets strictly by edition first (TV vs Mobile), falling back only if legacy release has no mobile/tv split
                            val editionMatches = mutableListOf<JsonObject>()
                            val allApkAssets = mutableListOf<JsonObject>()
                            for (assetElem in assets) {
                                val assetObj = assetElem.asJsonObject
                                val name = assetObj.get("name")?.asString ?: ""
                                if (name.endsWith(".apk", ignoreCase = true)) {
                                    allApkAssets.add(assetObj)
                                    val isTvAsset = name.contains("-tv-", ignoreCase = true) || name.contains("tv-", ignoreCase = true)
                                    if (isTv == isTvAsset) {
                                        editionMatches.add(assetObj)
                                    }
                                }
                            }
                            val pool = editionMatches
                            for (assetObj in pool) {
                                val name = assetObj.get("name")?.asString ?: ""
                                val dlUrl = assetObj.get("browser_download_url")?.asString
                                val sz = assetObj.get("size")?.asLong ?: 0L
                                if (name.contains(deviceAbi, ignoreCase = true)) {
                                    apkUrl = dlUrl
                                    apkSize = sz
                                    break
                                } else if (name.contains("universal", ignoreCase = true)) {
                                    apkUrl = dlUrl
                                    apkSize = sz
                                } else if (apkUrl == null) {
                                    apkUrl = dlUrl
                                    apkSize = sz
                                }
                            }
                        }

                        if (apkUrl == null) {
                            val fallbackApk = if (com.asanvpn.app.BuildConfig.IS_TV_EDITION) {
                                "AsanVPN-TV-v$remoteName-universal.apk"
                            } else {
                                "AsanVPN-v$remoteName-universal.apk"
                            }
                            apkUrl = "https://github.com/armanpier/AsanVPN/releases/download/$tagName/$fallbackApk"
                        }

                        if (isNewerVersion(remoteName, currentName)) {
                            return@withContext Result.success(
                                AppVersionInfo(
                                    versionCode = currentCode + 1,
                                    versionName = remoteName,
                                    downloadUrl = apkUrl,
                                    releaseNotes = releaseNotes,
                                    totalSize = apkSize
                                )
                            )
                        }
                    }
                }
            }
        } catch (e: Exception) {
            // Both failed
        }

        Result.success(null)
    }

    /**
     * Downloads APK file internally and provides download progress callbacks.
     * Tries primary URL first, cascading through high-speed Iranian CDN, direct VPS, and GitHub.
     */
    suspend fun downloadApk(
        context: Context,
        downloadUrl: String,
        fallbackUrl: String? = null,
        expectedTotalBytes: Long = 0L,
        versionName: String? = null,
        onProgress: (progress: Float, downloadedMb: Float, totalMb: Float) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        val candidates = linkedSetOf<String>()
        val deviceAbi = getDevicePrimaryAbi()
        val isTv = com.asanvpn.app.BuildConfig.IS_TV_EDITION
        val dlPath = if (isTv) "/download/tv" else "/download"
        val edParam = if (isTv) "&edition=tv" else "&edition=mobile"

        // 1. Prefer verified edition-matched URLs returned by checkForUpdate first
        if (isCompatibleUpdateUrl(downloadUrl, isTv) && !downloadUrl.contains("github.com", ignoreCase = true)) {
            candidates.add(downloadUrl.trim())
        }
        if (!fallbackUrl.isNullOrBlank() && isCompatibleUpdateUrl(fallbackUrl, isTv) && !fallbackUrl.contains("github.com", ignoreCase = true)) {
            candidates.add(fallbackUrl.trim())
        }

        // 2. High-priority: Official custom domain + backup original ArvanCloud edge
        candidates.add("https://asancloud.top$dlPath?abi=$deviceAbi$edParam")
        candidates.add("https://asancloud.top$dlPath?abi=universal$edParam")
        candidates.add("https://asanvpn-dashboard.armanpier-oxvrx.arvanedge.ir$dlPath?abi=$deviceAbi$edParam")
        candidates.add("https://asanvpn-dashboard.armanpier-oxvrx.arvanedge.ir$dlPath?abi=universal$edParam")

        // 3. Direct VPS IP with strict edition path/query
        candidates.add("http://85.202.207.115$dlPath?abi=$deviceAbi$edParam")
        candidates.add("http://85.202.207.115$dlPath?abi=universal$edParam")

        // 4. Cloudflare Worker CDN fallback with strict edition path/query
        candidates.add("https://asanvpn-worker.hi-deploy.workers.dev$dlPath?abi=$deviceAbi$edParam")
        candidates.add("https://asanvpn-worker.hi-deploy.workers.dev$dlPath?abi=universal$edParam")

        // 5. GitHub Releases (only if edition-compatible)
        if (isCompatibleUpdateUrl(downloadUrl, isTv) && downloadUrl.contains("github.com", ignoreCase = true)) {
            candidates.add(downloadUrl.trim())
        }
        if (!fallbackUrl.isNullOrBlank() && isCompatibleUpdateUrl(fallbackUrl, isTv) && fallbackUrl.contains("github.com", ignoreCase = true)) {
            candidates.add(fallbackUrl.trim())
        }

        var lastError: Throwable? = null
        for ((index, candidate) in candidates.withIndex()) {
            AppLogger.logAdmin("Attempting APK download [${index + 1}/${candidates.size}]: $candidate")
            val res = downloadFromSingleUrl(context, candidate, expectedTotalBytes, versionName, onProgress)
            if (res.isSuccess) {
                AppLogger.logAdmin("APK download succeeded from: $candidate")
                return@withContext res
            } else {
                lastError = res.exceptionOrNull()
                AppLogger.logAdmin("Download candidate failed: $candidate -> ${lastError?.message}")
            }
        }

        Result.failure(lastError ?: Exception("خطا در برقراری ارتباط با سرور دانلود"))
    }

    private fun getArchivePackageName(context: Context, apkPath: String): String? {
        return try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageArchiveInfo(apkPath, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageArchiveInfo(apkPath, 0)
            }
            info?.packageName
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun downloadFromSingleUrl(
        context: Context,
        url: String,
        expectedTotalBytes: Long,
        versionName: String?,
        onProgress: (progress: Float, downloadedMb: Float, totalMb: Float) -> Unit
    ): Result<File> {
        var targetFile: File? = null
        return try {
            val isTv = com.asanvpn.app.BuildConfig.IS_TV_EDITION
            val updateDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                ?: context.externalCacheDir
                ?: File(context.cacheDir, "updates")

            if (!updateDir.exists()) updateDir.mkdirs()

            // Remove all previously downloaded APKs (including legacy AsanVPN-update.apk / asanvpn-update.apk)
            updateDir.listFiles()?.forEach { file ->
                if (file.isFile && file.name.endsWith(".apk", ignoreCase = true)) {
                    file.delete()
                }
            }

            val apkFilename = buildUpdateApkFilename(versionName, isTv)
            targetFile = File(updateDir, apkFilename)
            if (targetFile.exists()) targetFile.delete()

            // Initial visual ping to user that download has initiated
            withContext(Dispatchers.Main) {
                onProgress(0.01f, 0f, if (expectedTotalBytes > 0) expectedTotalBytes / (1024f * 1024f) else 0f)
            }

            val ua = if (isTv) "AsanVPN-TV-Updater" else "AsanVPN-Updater"
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", ua)
                .header("X-Asan-Edition", if (isTv) "tv" else "mobile")
                .header("Accept-Encoding", "identity")
                .get()
                .build()

            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return Result.failure(Exception("خطا در برقراری ارتباط با سرور دانلود (کد ${response.code})"))
                }

                // Re-verify final post-redirect URL and Content-Disposition to block cross-edition 302 redirects
                val finalUrl = response.request.url.toString()
                if (!isCompatibleUpdateUrl(finalUrl, isTv)) {
                    return Result.failure(Exception("نشانی نهایی دانلود ($finalUrl) با نسخه فعلی همخوانی ندارد"))
                }
                val contentDisposition = response.header("Content-Disposition")
                if (!isCompatibleContentDisposition(contentDisposition, isTv)) {
                    return Result.failure(Exception("فایل معرفی‌شده سرور ($contentDisposition) با نسخه فعلی همخوانی ندارد"))
                }

                val body = response.body ?: return Result.failure(Exception("پاسخ دریافتی خالی بود."))

                var contentLength = body.contentLength()
                if (contentLength <= 0) {
                    val headerLength = response.header("X-Total-Length")?.toLongOrNull()
                        ?: response.header("X-File-Size")?.toLongOrNull()
                        ?: response.header("Content-Length")?.toLongOrNull()
                    if (headerLength != null && headerLength > 0) {
                        contentLength = headerLength
                    }
                }
                if (contentLength <= 0 && expectedTotalBytes > 0) {
                    contentLength = expectedTotalBytes
                }

                val totalMb = if (contentLength > 0) contentLength / (1024f * 1024f) else 0f

                body.byteStream().use { rawInput ->
                    BufferedInputStream(rawInput, 131072).use { input ->
                        FileOutputStream(targetFile).use { rawOutput ->
                            BufferedOutputStream(rawOutput, 131072).use { output ->
                                val buffer = ByteArray(131072) // 128 KB buffer for maximum throughput
                                var bytesRead: Int
                                var totalRead = 0L
                                var lastReportTime = 0L

                                while (input.read(buffer).also { bytesRead = it } != -1) {
                                    output.write(buffer, 0, bytesRead)
                                    totalRead += bytesRead

                                    val now = System.currentTimeMillis()
                                    if (now - lastReportTime >= 200 || totalRead == contentLength) {
                                        lastReportTime = now
                                        val progress = if (contentLength > 0) {
                                            (totalRead.toFloat() / contentLength.toFloat()).coerceIn(0f, 1f)
                                        } else {
                                            0.05f
                                        }
                                        val downloadedMb = totalRead / (1024f * 1024f)
                                        withContext(Dispatchers.Main) {
                                            onProgress(progress, downloadedMb, totalMb)
                                        }
                                    }
                                }
                                output.flush()
                            }
                        }
                    }
                }

                if (targetFile.length() < 1024 * 1024) {
                    targetFile.delete()
                    return Result.failure(Exception("فایل دانلود شده ناقص است. لطفاً مجدداً امتحان کنید."))
                }

                // Verify completeness against Content-Length if known
                if (contentLength > 0 && targetFile.length() < contentLength - 1024) {
                    val actualLen = targetFile.length()
                    targetFile.delete()
                    return Result.failure(Exception("فایل دانلود شده ناقص است ($actualLen از $contentLength بایت دریافت شد)."))
                }

                // Fail-closed edition & APK validity guard: never allow null/unreadable or cross-edition packages
                val archivePkg = getArchivePackageName(context, targetFile.absolutePath)
                if (!isMatchingPackageName(archivePkg, context.packageName)) {
                    targetFile.delete()
                    return Result.failure(
                        Exception("نسخه دانلود شده (${archivePkg ?: "نامعتبر"}) با این دستگاه (${context.packageName}) همخوانی ندارد")
                    )
                }

                Result.success(targetFile)
            }
        } catch (e: Exception) {
            targetFile?.delete()
            Result.failure(e)
        }
    }

    internal fun isMatchingPackageName(archivePackageName: String?, expectedPackageName: String): Boolean {
        val cleanArchive = archivePackageName?.trim()
        if (cleanArchive.isNullOrEmpty()) return false
        return cleanArchive == expectedPackageName.trim()
    }

    /**
     * Prompts the Android OS package installer to install the downloaded APK.
     */
    fun installApk(context: Context, apkFile: File): Boolean {
        return try {
            if (!apkFile.exists()) return false

            val archivePkg = getArchivePackageName(context, apkFile.absolutePath)
            if (!isMatchingPackageName(archivePkg, context.packageName)) {
                AppLogger.logAdmin("Blocked installApk: archive package '$archivePkg' != '${context.packageName}'")
                apkFile.delete()
                Toast.makeText(
                    context,
                    "فایل نصبی ($archivePkg) با نسخه فعلی (${context.packageName}) مطابقت ندارد",
                    Toast.LENGTH_LONG
                ).show()
                return false
            }

            // Ensure the file is readable by all UIDs (PackageInstaller)
            apkFile.setReadable(true, false)

            // Check if app has permission to install unknown apps (API 26+)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (!context.packageManager.canRequestPackageInstalls()) {
                    Toast.makeText(
                        context,
                        "لطفاً اجازه نصب برنامه از این منبع را فعال کنید",
                        Toast.LENGTH_LONG
                    ).show()

                    val settingsIntent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                        data = Uri.parse("package:${context.packageName}")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(settingsIntent)
                    return false
                }
            }

            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )

            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }

            // Explicitly grant read URI permissions to all matching package installers (critical for MIUI/HyperOS)
            val resInfoList = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.queryIntentActivities(
                    installIntent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.queryIntentActivities(installIntent, PackageManager.MATCH_DEFAULT_ONLY)
            }

            for (resolveInfo in resInfoList) {
                val targetPkg = resolveInfo.activityInfo.packageName
                context.grantUriPermission(targetPkg, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }

            context.startActivity(installIntent)
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }
}
