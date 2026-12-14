package xyz.mlxkj.cradwallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.mlxkj.cradwallet.data.backup.SqliteFileHeader

/**
 * 2.1：导入备份时的文件头校验。
 *
 * 这段逻辑决定了「用户随便挑一个文件会不会把数据库换坏」，所以逐条钉住：
 * 不是 SQLite 文件、字节不够、`user_version` 读错字节序，都必须被判为「无法识别」，
 * 让上层拒绝导入，而不是让它继续走到替换数据库那一步。
 */
class SqliteFileHeaderTest {

    /** 造一个头部：魔数 + NUL，再在偏移 60 处写 4 字节大端的 version。 */
    private fun header(version: Int, magic: String = "SQLite format 3"): ByteArray {
        val bytes = ByteArray(SqliteFileHeader.MIN_HEADER_BYTES)
        magic.forEachIndexed { index, ch -> bytes[index] = ch.code.toByte() }
        bytes[15] = 0
        bytes[60] = ((version ushr 24) and 0xFF).toByte()
        bytes[61] = ((version ushr 16) and 0xFF).toByte()
        bytes[62] = ((version ushr 8) and 0xFF).toByte()
        bytes[63] = (version and 0xFF).toByte()
        return bytes
    }

    @Test
    fun recognizesSqliteMagic() {
        assertTrue(SqliteFileHeader.isSqliteFile(header(16)))
    }

    @Test
    fun rejectsNonSqliteContent() {
        val bytes = header(16)
        bytes[0] = 'X'.code.toByte()
        assertFalse(SqliteFileHeader.isSqliteFile(bytes))
        assertNull(SqliteFileHeader.readUserVersion(bytes))
    }

    @Test
    fun rejectsInputShorterThanHeader() {
        assertFalse(SqliteFileHeader.isSqliteFile(ByteArray(10)))
        assertNull(SqliteFileHeader.readUserVersion(ByteArray(10)))
    }

    /** 用户完全可能选到一张图片或一个文本文件。 */
    @Test
    fun rejectsPlainTextFile() {
        val text = "这不是数据库，只是一段普通文本，正好超过六十四个字节".toByteArray() +
            ByteArray(64)
        assertFalse(SqliteFileHeader.isSqliteFile(text))
        assertNull(SqliteFileHeader.readUserVersion(text))
    }

    @Test
    fun rejectsEmptyFile() {
        assertFalse(SqliteFileHeader.isSqliteFile(ByteArray(0)))
        assertNull(SqliteFileHeader.readUserVersion(ByteArray(0)))
    }

    /** `user_version` 是 4 字节**大端**整数，字节序写反的话版本判断会完全错掉。 */
    @Test
    fun readsUserVersionAsBigEndian() {
        assertEquals(0, SqliteFileHeader.readUserVersion(header(0)))
        assertEquals(5, SqliteFileHeader.readUserVersion(header(5)))
        assertEquals(6, SqliteFileHeader.readUserVersion(header(6)))
        assertEquals(15, SqliteFileHeader.readUserVersion(header(15)))
        assertEquals(16, SqliteFileHeader.readUserVersion(header(16)))
        assertEquals(255, SqliteFileHeader.readUserVersion(header(255)))
    }

    /** 高字节非零的版本号，专门用来抓「把大端当小端」的实现。 */
    @Test
    fun readsMultiByteVersion() {
        assertEquals(0x00010000, SqliteFileHeader.readUserVersion(header(0x00010000)))
        assertEquals(0x01000000, SqliteFileHeader.readUserVersion(header(0x01000000)))
    }

    /** 第 16 字节必须是 NUL；被写成空格的文件已经不是合法 SQLite 头。 */
    @Test
    fun requiresNullTerminator() {
        val bytes = header(16)
        bytes[15] = ' '.code.toByte()
        assertFalse(SqliteFileHeader.isSqliteFile(bytes))
        assertNull(SqliteFileHeader.readUserVersion(bytes))
    }

    @Test
    fun rejectsWrongMagicPrefix() {
        assertFalse(SqliteFileHeader.isSqliteFile(header(16, magic = "SQLite format 2")))
    }
}
