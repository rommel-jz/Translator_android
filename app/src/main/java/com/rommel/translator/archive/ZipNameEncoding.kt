package com.rommel.translator.archive

import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * 检测老 ZIP（没有设置 UTF-8 标志位）的文件名编码，支持 GBK / Shift_JIS / Big5。
 * 检测不到明确的中日文乱码特征时返回 null（按 UTF-8 处理）。
 */
object ZipNameEncoding {

    private val candidates: List<Charset> = listOf("GBK", "Shift_JIS", "Big5")
        .mapNotNull { name -> runCatching { Charset.forName(name) }.getOrNull() }

    /** 对 ZIP 文件检测：只检查没有 UTF-8 标志位、也没有 Unicode 扩展字段的条目 */
    fun detect(file: File): Charset? = ArchiveExtractor.findZipLayout(file)?.let { detect(file, it) }

    internal fun detect(file: File, layout: ArchiveExtractor.ZipLayout): Charset? =
        file.inputStream().use { detect(it.channel, layout) }

    internal fun detect(channel: FileChannel, layout: ArchiveExtractor.ZipLayout): Charset? {
        val rawNames = ArrayList<ByteArray>()
        var sampled = 0
        try {
            ZipCentralDirectory.visit(channel, layout) { entry ->
                if (entry.needsCharset) rawNames.add(entry.rawName)
                ++sampled < 30
            }
        } catch (_: Exception) {
            return null
        }
        return detectCharset(rawNames)
    }

    /** 纯逻辑：根据原始文件名字节判断应使用的编码 */
    internal fun detectCharset(rawNames: List<ByteArray>): Charset? {
        if (rawNames.isEmpty()) return null

        // 严格 UTF-8 能全部解通且含非 ASCII 字符：说明本来就是 UTF-8，无需转码
        var allUtf8 = true
        var hasNonAscii = false
        for (bytes in rawNames) {
            if (bytes.any { it.toInt() and 0x80 != 0 }) hasNonAscii = true
            if (decodeStrict(bytes, Charsets.UTF_8) == null) {
                allUtf8 = false
                break
            }
        }
        if (allUtf8 && hasNonAscii) return null

        var best: Charset? = null
        var bestScore = 0
        for (cs in candidates) {
            var score = 0
            var ok = true
            for (bytes in rawNames) {
                val text = decodeStrict(bytes, cs)
                if (text == null) {
                    ok = false
                    break
                }
                score += scoreText(text)
            }
            if (ok && score > bestScore) {
                bestScore = score
                best = cs
            }
        }
        return if (bestScore >= 2) best else null
    }

    private fun decodeStrict(bytes: ByteArray, charset: Charset): String? {
        return try {
            charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: CharacterCodingException) {
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun scoreText(text: String): Int {
        var score = 0
        for (ch in text) {
            val c = ch.code
            when {
                c in 0x4E00..0x9FFF -> score += 1          // 中日韩统一表意文字
                c in 0x3040..0x30FF -> score += 2          // 平假名 / 片假名
                c in 0xAC00..0xD7AF -> score += 1          // 韩文
                c in 0xFF61..0xFF9F -> score -= 2          // 半角片假名（Shift_JIS 误判的常见特征）
                c < 0x20 || c == 0xFFFD -> score -= 5      // 控制字符 / 替换字符
                c in 0xE000..0xF8FF -> score -= 3          // 私用区
            }
        }
        return score
    }
}
