package xyz.mlxkj.cradwallet.data.backup

/**
 * SQLite 数据库文件头解析。
 *
 * **纯函数，不依赖任何 Android API**，所以可以直接用 JVM 单元测试覆盖
 * （见 `SqliteFileHeaderTest`）。导入备份时靠它做第一道闸门：
 * 先确认「这真的是个 SQLite 文件」，再读出它的 schema 版本决定能不能升。
 *
 * 文件格式参考 SQLite 官方 *Database File Format*：
 * - 偏移 0 起 16 字节固定为 `"SQLite format 3"` 后跟一个 NUL 字节；
 * - 偏移 60 起 4 字节是**大端**的 `user_version`——Room（以及 SQLiteOpenHelper）
 *   正是把 schema 版本写在这里。
 *
 * 魔数刻意拆成「可见的 15 个字符 + 一个 0 字节」来比对，而不是写一个含 NUL 的字符串字面量：
 * Kotlin 源码里出现裸 NUL 字节非常脆弱，编辑器与各种工具链都可能把它吃掉或改坏。
 */
object SqliteFileHeader {

    /** 魔数里可见的部分，共 15 个字符。 */
    private const val MAGIC_PREFIX = "SQLite format 3"

    /** 完整魔数的长度：15 个可见字符 + 1 个 NUL。 */
    const val HEADER_MAGIC_SIZE = MAGIC_PREFIX.length + 1

    /** `user_version` 在文件头里的字节偏移。 */
    const val USER_VERSION_OFFSET = 60

    /** 要读出 `user_version`，头部至少需要这么多字节。 */
    const val MIN_HEADER_BYTES = USER_VERSION_OFFSET + 4

    /** 前 16 字节是否为 SQLite 魔数（`"SQLite format 3"` + NUL）。 */
    fun isSqliteFile(header: ByteArray): Boolean {
        if (header.size < HEADER_MAGIC_SIZE) return false
        val visible = MAGIC_PREFIX.indices.all { header[it] == MAGIC_PREFIX[it].code.toByte() }
        return visible && header[MAGIC_PREFIX.length].toInt() == 0
    }

    /**
     * 读出 `user_version`（即 Room 的 schema 版本）。
     *
     * 不是 SQLite 文件、或字节数不足以覆盖该字段时返回 null——
     * **不做任何猜测**，让调用方按「无法识别」处理。
     */
    fun readUserVersion(header: ByteArray): Int? {
        if (!isSqliteFile(header) || header.size < MIN_HEADER_BYTES) return null
        return ((header[USER_VERSION_OFFSET].toInt() and 0xFF) shl 24) or
            ((header[USER_VERSION_OFFSET + 1].toInt() and 0xFF) shl 16) or
            ((header[USER_VERSION_OFFSET + 2].toInt() and 0xFF) shl 8) or
            (header[USER_VERSION_OFFSET + 3].toInt() and 0xFF)
    }
}
