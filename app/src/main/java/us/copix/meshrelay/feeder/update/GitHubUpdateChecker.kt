package us.copix.meshrelay.feeder.update

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import us.copix.meshrelay.feeder.BuildConfig
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class AvailableUpdate(
    val tag: String,
    val versionName: String,
    val title: String,
    val releaseUrl: String,
    val apkName: String,
    val apkUrl: String,
    val apkSize: Long,
)

sealed class UpdateCheckResult {
    data class UpToDate(val current: String, val latest: String) : UpdateCheckResult()
    data class UpdateAvailable(val update: AvailableUpdate) : UpdateCheckResult()
    data class Failed(val message: String) : UpdateCheckResult()
}

object GitHubUpdateChecker {
    private const val TAG = "GitHubUpdate"
    const val OWNER = "CopIXus"
    const val REPO = "MeshRelayAndroidFeeder"
    private const val LATEST_URL =
        "https://api.github.com/repos/$OWNER/$REPO/releases/latest"

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    suspend fun check(currentVersion: String = BuildConfig.VERSION_NAME): UpdateCheckResult =
        withContext(Dispatchers.IO) {
            try {
                val body = httpGet(LATEST_URL)
                val release = json.decodeFromString(GhRelease.serializer(), body)
                val tag = release.tagName.trim()
                val version = tag.removePrefix("v").removePrefix("V")
                val apk = release.assets.firstOrNull { asset ->
                    asset.name.endsWith(".apk", ignoreCase = true) &&
                        isTrustedDownloadUrl(asset.browserDownloadUrl)
                } ?: return@withContext UpdateCheckResult.Failed("Latest release has no APK asset")

                if (!VersionCompare.isNewer(version, currentVersion)) {
                    return@withContext UpdateCheckResult.UpToDate(currentVersion, version)
                }

                UpdateCheckResult.UpdateAvailable(
                    AvailableUpdate(
                        tag = tag,
                        versionName = version,
                        title = release.name?.ifBlank { tag } ?: tag,
                        releaseUrl = release.htmlUrl,
                        apkName = apk.name,
                        apkUrl = apk.browserDownloadUrl,
                        apkSize = apk.size,
                    )
                )
            } catch (e: Exception) {
                Log.w(TAG, "check failed", e)
                UpdateCheckResult.Failed(e.message ?: "Update check failed")
            }
        }

    suspend fun downloadApk(
        context: Context,
        update: AvailableUpdate,
        onProgress: ((downloaded: Long, total: Long) -> Unit)? = null,
    ): File = withContext(Dispatchers.IO) {
        require(isTrustedDownloadUrl(update.apkUrl)) { "Untrusted download URL" }
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val out = File(dir, update.apkName.ifBlank { "meshrelayandroidfeeder-${update.versionName}.apk" })

        val conn = (URL(update.apkUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "MeshRelayAndroidFeeder/${BuildConfig.VERSION_NAME}")
            setRequestProperty("Accept", "application/octet-stream")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("Download HTTP $code")
            }
            val total = conn.contentLengthLong.takeIf { it > 0 } ?: update.apkSize
            BufferedInputStream(conn.inputStream).use { input ->
                FileOutputStream(out).use { output ->
                    val buf = ByteArray(64 * 1024)
                    var downloaded = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        downloaded += n
                        onProgress?.invoke(downloaded, total)
                    }
                    output.flush()
                }
            }
            if (!out.exists() || out.length() < 1024) {
                throw IllegalStateException("Downloaded APK is empty")
            }
            out
        } finally {
            conn.disconnect()
        }
    }

    fun isTrustedDownloadUrl(url: String): Boolean {
        val lower = url.lowercase()
        return lower.startsWith("https://github.com/$OWNER/$REPO/".lowercase()) ||
            lower.startsWith("https://objects.githubusercontent.com/") ||
            lower.startsWith("https://release-assets.githubusercontent.com/")
    }

    private fun httpGet(url: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 12_000
            readTimeout = 12_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "MeshRelayAndroidFeeder/${BuildConfig.VERSION_NAME}")
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IllegalStateException("GitHub HTTP $code: ${text.take(200)}")
            }
            return text
        } finally {
            conn.disconnect()
        }
    }
}

@Serializable
private data class GhRelease(
    @SerialName("tag_name") val tagName: String,
    val name: String? = null,
    @SerialName("html_url") val htmlUrl: String = "",
    val assets: List<GhAsset> = emptyList(),
)

@Serializable
private data class GhAsset(
    val name: String,
    @SerialName("browser_download_url") val browserDownloadUrl: String,
    val size: Long = 0,
)
