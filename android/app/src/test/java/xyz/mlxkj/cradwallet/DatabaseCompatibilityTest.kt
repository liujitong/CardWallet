package xyz.mlxkj.cradwallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import xyz.mlxkj.cradwallet.data.backup.DatabaseCompatibility
import xyz.mlxkj.cradwallet.data.backup.EXACT_IMPORTABLE_VERSION
import xyz.mlxkj.cradwallet.data.backup.EXPECTED_IDENTITY_HASH
import xyz.mlxkj.cradwallet.data.backup.SqliteFileHeader

/**
 * 启动兼容性预检的判定规则。
 *
 * 这套规则是「版本不符会不会变成崩溃循环」的唯一闸门：
 * CardWallet 没有迁移链，任何放宽（比如「版本差不多就让它开」）都会
 * 在第一次查询时炸掉。所以这里把每一种组合都钉住，尤其是
 * **版本对、哈希不对**——那正是历史上「导入成功、重启即崩」的形状。
 */
class DatabaseCompatibilityTest {

    private val HASH = EXPECTED_IDENTITY_HASH
    private val V = EXACT_IMPORTABLE_VERSION

    @Test fun missingOrEmptyFileIsTreatedAsFreshInstall() {
        assertTrue(DatabaseCompatibility.classify(null, null, exists = false, 0L)
            is DatabaseCompatibility.State.Fresh)
        assertTrue(DatabaseCompatibility.classify(V, HASH, exists = true, 0L)
            is DatabaseCompatibility.State.Fresh)
    }

    @Test fun exactVersionAndMatchingHashAreTheOnlyWayIn() {
        assertTrue(DatabaseCompatibility.classify(V, HASH, true, 1024L)
            is DatabaseCompatibility.State.Compatible)
    }

    @Test fun matchingVersionWithDifferentHashIsRefused() {
        val state = DatabaseCompatibility.classify(V, "deadbeef", true, 1024L)
        assertTrue(
            "版本对得上但结构变了必须拦住——放行就是「下一次启动崩溃」",
            state is DatabaseCompatibility.State.Mismatch
        )
        assertEquals(V, (state as DatabaseCompatibility.State.Mismatch).info.version)
    }

    @Test fun higherVersionIsReportedAsNewer() {
        val state = DatabaseCompatibility.classify(V + 29, null, true, 2048L)
        assertTrue(state is DatabaseCompatibility.State.Mismatch)
        val info = (state as DatabaseCompatibility.State.Mismatch).info
        assertTrue("1 代库（v30）属于更高版本，要提示先转换而不是降级打开", info.fromNewerVersion)
        assertEquals(2048L, info.bytes)
    }

    @Test fun lowerVersionIsNotTreatedAsNewer() {
        val state = DatabaseCompatibility.classify(1, "whatever", true, 512L)
        val info = (state as DatabaseCompatibility.State.Mismatch).info
        assertFalse(info.fromNewerVersion)
    }

    /**
     * 同代旧版本 + 该版本的正确哈希 = **可迁移**，不能挡在恢复页上。
     *
     * 1.3 → 1.4 的每一位老用户都走这条路：他们的库还是 v2，
     * 挡住它等于让所有人以为数据丢了。
     */
    @Test fun olderKnownVersionWithItsOwnHashIsUpgradable() {
        val older = V - 1
        val hash = DatabaseCompatibility.IDENTITY_HASHES[older]
        assertTrue("v$older 必须在 IDENTITY_HASHES 里", hash != null)
        val state = DatabaseCompatibility.classify(older, hash, true, 512L)
        assertTrue(
            "旧版本 + 对应哈希应当放行给 Room 迁移，实际：$state",
            state is DatabaseCompatibility.State.Upgradable
        )
        assertEquals(older, (state as DatabaseCompatibility.State.Upgradable).version)
    }

    /** 旧版本的**哈希不对**仍然拒绝：版本旧不代表结构没被动过。 */
    @Test fun olderVersionWithWrongHashIsRefused() {
        val state = DatabaseCompatibility.classify(V - 1, "deadbeef", true, 512L)
        assertTrue(state is DatabaseCompatibility.State.Mismatch)
    }

    @Test fun unreadableHeaderIsReportedInsteadOfGuessed() {
        val state = DatabaseCompatibility.classify(null, null, true, 512L)
        assertTrue(state is DatabaseCompatibility.State.Unreadable)
        val detail = (state as DatabaseCompatibility.State.Unreadable).detail
        assertTrue("要说明它不是 SQLite 文件，而不是让用户以为数据丢了",
            detail.contains("SQLite"))
    }

    @Test fun missingRoomMasterTableIsReportedAsForeigner() {
        val info = (DatabaseCompatibility.classify(V, null, true, 4096L)
                as DatabaseCompatibility.State.Mismatch).info
        assertEquals(null, info.identityHash)
    }

    /**
     * [DatabaseCompatibility.openable] 是广播那条路上的闸门：那里没有界面、没有
     * [DatabaseAccessGate]，碰一次 Room 就是一次看不见的崩溃。
     */
    @Test fun backgroundCallersMayOpenOnlyFreshOrCompatibleFiles() {
        val missing = File(System.getProperty("java.io.tmpdir"), "cw-openable-absent.db")
        missing.delete()
        assertTrue("没有库＝全新安装，后台任务可以照常跑", DatabaseCompatibility.openable(missing))

        val junk = File.createTempFile("cw-junk", ".db")
        junk.writeBytes(ByteArray(200))
        assertFalse("读不出 user_version 的文件不许碰", DatabaseCompatibility.openable(junk))

        val foreign = File.createTempFile("cw-v30", ".db")
        val header = ByteArray(SqliteFileHeader.MIN_HEADER_BYTES)
        "SQLite format 3".forEachIndexed { i, c -> header[i] = c.code.toByte() }
        header[SqliteFileHeader.USER_VERSION_OFFSET + 3] = (V + 29).toByte()
        foreign.writeBytes(header)
        assertFalse("版本不符的库不许后台任务打开", DatabaseCompatibility.openable(foreign))
    }
}
