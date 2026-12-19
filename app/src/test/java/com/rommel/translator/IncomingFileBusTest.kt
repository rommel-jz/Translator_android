package com.rommel.translator

import org.junit.Assert.*
import org.junit.Test

class IncomingFileBusTest {
    @Test fun `相同内容再次分享仍是新批次 旧的保存或关闭回调不会清掉它`() {
        // 使用同一个列表，使测试只依赖批次身份，无需 Android Uri。
        val files = emptyList<IncomingFile>()
        val first = IncomingBatch(files)
        val second = IncomingBatch(files)
        IncomingFileBus.post(first)
        IncomingFileBus.post(second)
        try {
            assertSame(second, IncomingFileBus.incoming.value)
            IncomingFileBus.finish(first)
            assertSame(second, IncomingFileBus.incoming.value)
        } finally {
            IncomingFileBus.finish(second)
        }
        assertNull(IncomingFileBus.incoming.value)
    }

    @Test fun `优先显示名 缺失时只保留解码后文档路径的文件名`() {
        assertEquals("原名.zip", incomingFileName("原名.zip", "primary:Download/另一份.zip"))
        assertEquals("资料.7z.001", incomingFileName(null, "primary:Download/资料.7z.001"))
        assertEquals("a.txt", incomingFileName(" ", "primary:a.txt"))
        assertEquals("b.zip", incomingFileName(null, "folder\\b.zip"))
        for (invalid in listOf(null, "", "primary:Download/", "folder/..", ".", "bad\u0000name")) {
            assertEquals("共享文件", incomingFileName(null, invalid))
        }
    }
}
