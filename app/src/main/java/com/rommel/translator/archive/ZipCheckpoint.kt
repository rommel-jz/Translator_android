package com.rommel.translator.archive

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.zip.CRC32

/** 每个任务一份私有日志。每次追加一条完整记录，重启时只认已校验的完成项。 */
internal class ZipCheckpoint(private val file: File) {
    data class Header(val identity: String, val rootUri: String, val title: String)
    data class Record(val path: String, val uri: String, val directory: Boolean, val size: Long, val modified: Long)
    data class Pending(val path: String, val uri: String)
    data class State(val header: Header, val records: List<Record>, val pending: Pending?)

    fun start(header: Header) {
        file.parentFile?.mkdirs()
        if (!file.createNewFile()) throw IOException("已有 ZIP 续解记录，请先核对上次任务")
        append {
            writeInt(MAGIC)
            writeUTF(header.identity)
            writeUTF(header.rootUri)
            writeUTF(header.title)
        }
    }

    fun pending(value: Pending) = append {
        writeByte(PENDING)
        writeUTF(value.path)
        writeUTF(value.uri)
    }

    fun complete(value: Record) = append {
        writeByte(if (value.directory) DIRECTORY else FILE)
        writeUTF(value.path)
        writeUTF(value.uri)
        writeLong(value.size)
        writeLong(value.modified)
    }

    fun clear() {
        if (file.exists() && !file.delete()) throw IOException("无法清除 ZIP 续解记录")
    }

    private fun append(write: DataOutputStream.() -> Unit) {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use(write)
        val body = bytes.toByteArray()
        if (!file.isFile || file.length() + body.size + 8 > MAX_BYTES) {
            throw IOException("ZIP 续解记录缺失或超出大小限制")
        }
        FileOutputStream(file, true).use { stream ->
            // 长度、校验值和内容一次追加，避免独立写入帧头后进程被终止。
            val out = DataOutputStream(stream.buffered(body.size + 8))
            out.writeInt(body.size)
            out.writeInt(checksum(body))
            out.write(body)
            out.flush()
            stream.fd.sync()
        }
    }

    fun read(): State? {
        if (!file.exists()) return null
        try {
            var remaining = file.length()
            if (!file.isFile || remaining !in 1..MAX_BYTES) invalid()
            return DataInputStream(file.inputStream().buffered()).use { input ->
                fun frame(): DataInputStream {
                    val length = input.readInt()
                    val crc = input.readInt()
                    remaining -= 8L + length
                    if (remaining < 0 || length !in 1..MAX_FRAME) invalid()
                    val body = ByteArray(length)
                    input.readFully(body)
                    if (checksum(body) != crc) invalid()
                    return DataInputStream(body.inputStream())
                }

                val start = frame()
                if (start.readInt() != MAGIC) invalid()
                val header = Header(start.readUTF(), start.readUTF(), start.readUTF())
                if (start.available() != 0 || header.identity.isEmpty() || header.rootUri.isEmpty()) invalid()
                val records = mutableListOf<Record>()
                val completed = hashSetOf<String>()
                var pending: Pending? = null
                while (remaining > 0) {
                    val entry = frame()
                    val type = entry.readUnsignedByte()
                    val path = entry.readUTF()
                    val uri = entry.readUTF()
                    if (path.isEmpty() || uri.isEmpty() || path in completed) invalid()
                    if (pending != null && pending.path != path && type != DIRECTORY) invalid()
                    when (type) {
                        PENDING -> pending = Pending(path, uri)
                        FILE, DIRECTORY -> {
                            val record = Record(path, uri, type == DIRECTORY, entry.readLong(), entry.readLong())
                            if (record.size < 0 || records.size >= MAX_RECORDS) invalid()
                            records.add(record)
                            completed.add(path)
                            if (type == FILE) pending = null
                        }
                        else -> invalid()
                    }
                    if (entry.available() != 0) invalid()
                }
                State(header, records, pending)
            }
        } catch (e: IOException) {
            throw IOException("无法读取 ZIP 续解记录，请保留原包并重新解压", e)
        }
    }

    private companion object {
        const val MAGIC = 0x5a435001 // ZCP + 版本 1
        const val PENDING = 1
        const val FILE = 2
        const val DIRECTORY = 3
        const val MAX_FRAME = 200 * 1024 // 最多三个 writeUTF 字段
        const val MAX_BYTES = 64L * 1024 * 1024
        const val MAX_RECORDS = 100_000

        fun checksum(bytes: ByteArray) = CRC32().apply { update(bytes) }.value.toInt()
        fun invalid(): Nothing = throw IOException("ZIP 续解记录损坏")
    }
}
