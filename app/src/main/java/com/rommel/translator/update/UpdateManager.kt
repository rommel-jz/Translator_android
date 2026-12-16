package com.rommel.translator.update

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** 远端更新清单解析结果 */
data class UpdateInfo(
    val versionCode: Long,
    val versionName: String,
    val apkUrl: String,
    val mirrors: List<String>,
    val notes: String
)

/**
 * 检查并下载更新：
 * - 更新清单 update.json 放在 GitHub 仓库根目录，依次尝试 GitHub raw / jsDelivr / ghproxy 获取
 * - APK 下载依次尝试直连地址、清单 mirrors、自动拼接的国内 ghproxy 镜像
 * - 下载完成后调起系统安装器（Android 需要用户确认安装）
 */
object UpdateManager {

    private const val REPO = "rommel-jz/Translator_android"
    private const val BRANCH = "main"
    private const val USER_AGENT = "Translator_android-Updater"

    private val MANIFEST_URLS = listOf(
        "https://raw.githubusercontent.com/$REPO/$BRANCH/update.json",
        "https://cdn.jsdelivr.net/gh/$REPO@$BRANCH/update.json",
        "https://ghproxy.net/https://raw.githubusercontent.com/$REPO/$BRANCH/update.json",
        "https://gh-proxy.com/https://raw.githubusercontent.com/$REPO/$BRANCH/update.json"
    )

    private val GH_PROXY_PREFIXES = listOf(
        "https://ghproxy.net/",
        "https://gh-proxy.com/",
        "https://github.moeyy.xyz/"
    )

    fun currentVersionCode(context: Context): Long {
        return try {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
        } catch (_: Exception) {
            0L
        }
    }

    fun currentVersionName(context: Context): String {
        return try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "未知"
        } catch (_: Exception) {
            "未知"
        }
    }

    fun isNetworkAvailable(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            caps != null && (
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                )
        } catch (_: Exception) {
            false
        }
    }

    /** 检查更新：返回 null 表示已是最新；抛异常表示检查失败 */
    suspend fun checkForUpdate(context: Context): UpdateInfo? = withContext(Dispatchers.IO) {
        var lastErr: Throwable? = null
        for (url in MANIFEST_URLS) {
            try {
                val text = httpGetText(url)
                val info = parseManifest(text)
                return@withContext if (info.versionCode > currentVersionCode(context)) info else null
            } catch (e: Exception) {
                lastErr = e
            }
        }
        throw lastErr ?: IllegalStateException("无法获取更新信息")
    }

    private fun parseManifest(text: String): UpdateInfo {
        val json = JSONObject(text)
        val code = json.getLong("versionCode")
        val name = json.optString("versionName", code.toString())
        val apkUrl = json.optString("apkUrl", "")
        if (apkUrl.isBlank()) throw IllegalStateException("更新清单缺少 apkUrl")
        val mirrors = ArrayList<String>()
        val arr = json.optJSONArray("mirrors")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val m = arr.optString(i, "")
                if (m.isNotBlank()) mirrors.add(m)
            }
        }
        return UpdateInfo(code, name, apkUrl, mirrors, json.optString("notes", ""))
    }

    private fun httpGetText(url: String): String {
        val conn = openConnection(url)
        return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    private fun openConnection(url: String, timeoutMs: Int = 10000): HttpURLConnection {
        var currentUrl = url
        repeat(5) {
            val conn = URL(currentUrl).openConnection() as HttpURLConnection
            conn.connectTimeout = timeoutMs
            conn.readTimeout = 20000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", USER_AGENT)
            conn.setRequestProperty("Accept", "*/*")
            val code = conn.responseCode
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) throw IllegalStateException("HTTP $code 无跳转地址")
                currentUrl = if (loc.startsWith("http")) loc else URL(URL(currentUrl), loc).toString()
            } else {
                if (code !in 200..299) {
                    conn.disconnect()
                    throw IllegalStateException("HTTP $code")
                }
                return conn
            }
        }
        throw IllegalStateException("重定向次数过多")
    }

    /** 按顺序尝试直连、清单镜像、自动拼接的 ghproxy 镜像下载 APK；返回下载好的文件 */
    suspend fun downloadApk(
        context: Context,
        info: UpdateInfo,
        onProgress: (Int) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val candidates = LinkedHashSet<String>()
        candidates.add(info.apkUrl)
        candidates.addAll(info.mirrors)
        if (info.apkUrl.contains("github.com") || info.apkUrl.contains("githubusercontent.com")) {
            for (prefix in GH_PROXY_PREFIXES) candidates.add(prefix + info.apkUrl)
        }

        val dir = File(context.cacheDir, "update").apply { mkdirs() }
        val outFile = File(dir, "update.apk")
        val partFile = File(dir, "update.apk.part")
        var lastError: Throwable? = null
        for (url in candidates) {
            partFile.delete()
            try {
                val conn = openConnection(url, timeoutMs = 12000)
                val total = conn.contentLengthLong
                conn.inputStream.use { ins ->
                    partFile.outputStream().buffered(128 * 1024).use { out ->
                        val buf = ByteArray(64 * 1024)
                        var done = 0L
                        var lastPct = -1
                        while (true) {
                            val n = ins.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            val pct = if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else -1
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                }
                if (partFile.length() <= 0) throw IllegalStateException("下载内容为空")
                // 校验 APK/ZIP 文件头（PK）
                val head = ByteArray(4)
                partFile.inputStream().use { it.read(head) }
                if (!(head[0] == 0x50.toByte() && head[1] == 0x4B.toByte())) {
                    throw IllegalStateException("下载的文件不是有效的 APK")
                }
                if (outFile.exists()) outFile.delete()
                if (!partFile.renameTo(outFile)) {
                    partFile.copyTo(outFile, overwrite = true)
                    partFile.delete()
                }
                onProgress(100)
                return@withContext outFile
            } catch (e: Exception) {
                lastError = e
            }
        }
        partFile.delete()
        throw lastError ?: IllegalStateException("没有可用的下载地址")
    }

    /** 调起系统安装器安装下载好的更新包 */
    fun installApk(context: Context, apkFile: File): Boolean {
        return try {
            val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", apkFile)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }
}
