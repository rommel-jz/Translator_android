package com.rommel.translator.ui

import android.content.Context
import android.content.pm.PackageInfo
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.net.Uri
import android.os.Build
import android.util.DisplayMetrics
import android.util.LruCache
import android.util.TypedValue
import com.rommel.translator.archive.TrackedFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.file.Files
import java.util.UUID

private const val ICON_PX = 96

internal data class ApkDetails(
    val label: String, val version: String, val icon: Bitmap?,
    val packageName: String, val versionCode: Long
) {
    val description = listOf(label, version).filter { it.isNotBlank() }.joinToString(" · ")
}

internal fun apkText(raw: CharSequence?): String = raw?.take(96)?.toString().orEmpty()
    .replace(Regex("[\u061c\u200e\u200f\u202a-\u202e\u2066-\u2069]"), "")
    .replace(Regex("[\\p{Cntrl}\\p{Z}]+"), " ").trim()

internal fun apkVersion(raw: String?, code: Long): String {
    val version = apkText(raw)
    return when {
        version.isEmpty() -> if (code > 0) "版本号 $code" else ""
        version.first().isDigit() -> "v$version"
        else -> version
    }
}

@Suppress("DEPRECATION")
private fun PackageInfo.code(): Long =
    if (Build.VERSION.SDK_INT >= 28) longVersionCode else versionCode.toLong()

internal fun apkComparison(archiveCode: Long, installedCode: Long?, installedName: String?): String {
    if (installedCode == null) return "无法确认已安装版本"
    val comparison = when {
        archiveCode > installedCode -> "安装包较新"
        archiveCode < installedCode -> "安装包较旧"
        else -> "版本号相同"
    }
    val current = if (apkText(installedName).isEmpty()) "当前版本号 $installedCode"
        else "已安装 ${apkVersion(installedName, installedCode)}"
    return "$comparison · $current"
}

/** 系统可能限制应用可见性。只查询这个包名，未查到不等同于未安装。 */
@Suppress("DEPRECATION")
internal suspend fun installedComparison(context: Context, apk: ApkDetails): String = withContext(Dispatchers.IO) {
    val installed = previewOrNull { context.packageManager.getPackageInfo(apk.packageName, 0) }
    apkComparison(apk.versionCode, installed?.code(), installed?.versionName)
}

internal fun apkIconSample(width: Int, height: Int): Int? {
    if (width !in 1..8192 || height !in 1..8192) return null
    var sample = 1
    while (maxOf(width, height) > ICON_PX * 2 * sample) sample *= 2
    return sample
}

/** 给系统解析器独立的 .apk 路径，避免文件描述符编号复用时命中上个安装包的资源缓存。 */
internal fun <T> withApkPath(cacheDir: File, source: File, read: (String) -> T): T {
    val alias = File(cacheDir, "preview-${UUID.randomUUID()}.apk").toPath()
    try {
        Files.createSymbolicLink(alias, source.toPath())
    } catch (error: IOException) {
        // 设备空间不足导致链接创建失败时，暂存文件本身已有 APK 路径。
        if (source.extension.equals("apk", ignoreCase = true)) return read(source.absolutePath)
        // Windows 普通用户可能没有符号链接权限。同卷硬链接也能验证不复制大文件。
        if (File.separatorChar != '\\') throw error
        Files.createLink(alias, source.toPath())
    }
    return try {
        read(alias.toString())
    } finally {
        Files.deleteIfExists(alias)
    }
}

/** 解析失败只影响展示，保留原来的安装和清理流程。 */
private inline fun <T> previewOrNull(block: () -> T): T? = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
} catch (_: OutOfMemoryError) {
    // 部分 APK 在自适应图标里引用了尺寸异常的位图。
    null
}

internal object ApkDetailsCache {
    // 最多保留 24 张 96 × 96 的 ARGB 缩略图，不持有安装包、Drawable 或 Resources。
    private val cache = LruCache<TrackedFile, ApkDetails>(24)
    private val reads = Semaphore(1)
    private val parseLock = Any()

    fun cached(file: TrackedFile): ApkDetails? = if (file.modified > 0) cache.get(file) else null

    /** 在移除暂存前解析，整批输出核对通过后再将结果放入缓存。 */
    fun preview(context: Context, staged: File, entry: TrackedFile): ApkDetails? = synchronized(parseLock) {
        cache.remove(entry)
        if (entry.modified > 0 && entry.size > 0 && staged.length() == entry.size) read(context, staged) else null
    }

    fun publish(previews: Map<TrackedFile, ApkDetails>) = synchronized(parseLock) {
        for ((entry, details) in previews) cache.put(entry, details)
    }

    /** 仅查看当前可见的 APK。管道、未知长度和不支持随机访问的文档回退到文件名。 */
    suspend fun load(context: Context, file: TrackedFile): ApkDetails? = reads.withPermit {
        withContext(Dispatchers.IO) {
            val coroutine = currentCoroutineContext()
            synchronized(parseLock) {
                coroutine.ensureActive()
                cached(file)?.let { return@synchronized it }
                if (file.size <= 0) return@synchronized null
                previewOrNull {
                    context.contentResolver.openFileDescriptor(Uri.parse(file.uri), "r")?.use { fd ->
                        if (fd.statSize != file.size) return@use null
                        val info = read(context, File("/proc/self/fd/${fd.fd}")) ?: run {
                            coroutine.ensureActive()
                            context.contentResolver.openInputStream(Uri.parse(file.uri))?.use { input ->
                                if (input !is FileInputStream) return@use null
                                withApkMetadata(context.cacheDir, input.channel) { stub ->
                                    @Suppress("DEPRECATION")
                                    val pkg = context.packageManager.getPackageArchiveInfo(stub.path, 0)
                                        ?: return@withApkMetadata null
                                    val code = pkg.code()
                                    ApkDetails(apkText(pkg.packageName), apkVersion(pkg.versionName, code),
                                        null, pkg.packageName, code)
                                }
                            }
                        }
                        if (info != null && file.modified > 0) cache.put(file, info)
                        info
                    }
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun read(context: Context, source: File): ApkDetails? = previewOrNull {
        withApkPath(context.cacheDir, source) { path ->
            val pm = context.packageManager
            val info = pm.getPackageArchiveInfo(path, 0) ?: return@withApkPath null
            val app = info.applicationInfo ?: return@withApkPath null
            app.sourceDir = path
            app.publicSourceDir = path
            val resources = previewOrNull { pm.getResourcesForApplication(app) }
            val name = app.nonLocalizedLabel ?: previewOrNull { resources?.getText(app.labelRes) }
            val label = apkText(name).ifBlank { apkText(info.packageName) }
            val code = info.code()
            val icon = if (resources == null || app.icon == 0) null else previewOrNull { resources.icon(app.icon) }
            ApkDetails(label, apkVersion(info.versionName, code), icon, info.packageName, code)
        }
    }

    private fun Resources.icon(id: Int): Bitmap? {
        val value = TypedValue().also { getValue(id, it, true) }
        // 普通位图先读尺寸再降采样，矢量与自适应图标由系统以低密度载入并绘制到小画布。
        if (value.string?.endsWith(".xml") != true) {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            openRawResource(id).use { BitmapFactory.decodeStream(it, null, options) }
            options.inSampleSize = apkIconSample(options.outWidth, options.outHeight) ?: return null
            options.inJustDecodeBounds = false
            val image = openRawResource(id).use { BitmapFactory.decodeStream(it, null, options) } ?: return null
            return Bitmap.createScaledBitmap(image, ICON_PX, ICON_PX, true)
        }
        val drawable = getDrawableForDensity(id, DisplayMetrics.DENSITY_LOW, null) ?: return null
        if (drawable.intrinsicWidth > 4096 || drawable.intrinsicHeight > 4096) return null
        return Bitmap.createBitmap(ICON_PX, ICON_PX, Bitmap.Config.ARGB_8888).also {
            drawable.setBounds(0, 0, ICON_PX, ICON_PX)
            drawable.draw(Canvas(it))
        }
    }
}
