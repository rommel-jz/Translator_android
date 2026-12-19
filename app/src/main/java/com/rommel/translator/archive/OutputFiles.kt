package com.rommel.translator.archive

import java.io.File
import java.io.InputStream
import java.io.OutputStream

/** 复制、外部保存和解压均使用同一套副本编号。目录名中的点不作为扩展名。 */
internal fun availableName(existing: Set<String>, name: String, isDirectory: Boolean): String {
    if (name !in existing) return name
    val dot = if (isDirectory) -1 else name.lastIndexOf('.')
    val base = if (dot > 0) name.substring(0, dot) else name
    val extension = if (dot > 0) name.substring(dot) else ""
    var i = 1
    while (true) {
        val candidate = "$base ($i)$extension"
        if (candidate !in existing) return candidate
        i++
    }
}

internal fun extractionProgress(base: Int, percent: Int): Int =
    base + percent.coerceIn(0, 100) * (80 - base) / 100

/** 按父目录优先的顺序发布，单独的空目录也必须创建。只保留目录索引。 */
internal inline fun <T : Any> writeOutputTree(
    source: File,
    root: T,
    createDirectory: (T, String) -> T,
    crossinline onLeave: (T) -> Unit = {},
    writeFile: (T, File) -> Unit
): List<T> {
    val directories = linkedMapOf(source to root)
    val items = source.walkTopDown().onFail { _, error -> throw error }
        .onLeave { onLeave(directories.getValue(it)) }
    for (item in items.drop(1)) {
        val parent = directories.getValue(requireNotNull(item.parentFile))
        if (item.isDirectory) directories[item] = createDirectory(parent, item.name)
        else {
            check(item.isFile) { "无法读取解压内容：${item.name}" }
            writeFile(parent, item)
        }
    }
    return directories.values.toList()
}

/** 流式写入并校验源长度，调用方可在每块之间响应暂停和取消。 */
internal fun copyOutput(
    input: InputStream,
    output: OutputStream,
    expected: Long?,
    buffer: ByteArray = ByteArray(64 * 1024),
    onProgress: (Long) -> Unit
) {
    var copied = 0L
    while (true) {
        val n = input.read(buffer)
        if (n < 0) break
        check(n > 0 && (expected == null || n <= expected - copied)) { "读取的文件长度异常" }
        output.write(buffer, 0, n)
        copied += n
        onProgress(copied)
    }
    check(expected == null || copied == expected) { "文件写入不完整" }
}
