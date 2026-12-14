package xyz.mlxkj.cradwallet

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 启动流程的守卫：**不许把版本不符的库交给 Room 打开**。
 *
 * Room 在没有迁移路径时会抛 `IllegalStateException`，而那一刻界面还没起来——
 * 表现为打开即崩、重启再崩。下面两条断言把「先预检、后放行」这个顺序钉死，
 * 并确认为什么不打开也仍然能把数据导出来（用户唯一的退路）。
 */
class DatabaseStartupGuardTest {

    private val root = File("src/main/java/xyz/mlxkj/cradwallet")

    private fun source(relative: String): String = File(root, relative).readText()

    private val startup get() = SourceScan.code(source("ui/component/DatabaseStartup.kt"))
    private val recovery get() = SourceScan.code(source("ui/startup/DatabaseRecoveryScreen.kt"))
    private val compatibility get() = SourceScan.code(source("data/backup/DatabaseCompatibility.kt"))

    @Test fun startupInspectsTheFileBeforeRoomEverOpensIt() {
        val code = startup
        val probeAt = code.indexOf("DatabaseCompatibility.inspect")
        val openAt = code.indexOf("openHelper.writableDatabase")
        assertTrue("启动必须先预检", probeAt >= 0)
        assertTrue("预检之后才会真正打开库", openAt > probeAt)
    }

    @Test fun mismatchedDatabaseGoesToTheRecoveryScreenNotToRoom() {
        assertTrue(
            "不符的库必须渲染恢复页",
            startup.contains("DatabaseRecoveryScreen(mismatchInfo)")
        )
        assertTrue(
            "恢复页要能导出当前库",
            recovery.contains("DatabaseCompatibility.export(file, context.contentResolver, uri)")
        )
        assertTrue(
            "恢复页要能清除重建",
            recovery.contains("DatabaseCompatibility.discard(file)")
        )
        assertFalse(
            "导出不能经过 Room（这里 Room 压根开不了）",
            recovery.contains("DatabaseBackup")
        )
    }

    @Test fun exportCheckpointsBeforeCopying() {
        // WAL 里可能还留着最近的写入：少做 checkpoint 就导出，会丢最新数据。
        val checkpointAt = compatibility.indexOf("checkpoint(file)")
        val copyAt = compatibility.indexOf("it.copyTo(out)")
        assertTrue("导出前必须先 checkpoint", checkpointAt >= 0 && checkpointAt < copyAt)
    }

    /**
     * 「预检先于 Room」只在**界面那条路**上还不够。
     *
     * `Application.onCreate` 的后台任务比 Compose 更早跑：它们一上来就是
     * `withTransaction`，崩在 `DefaultDispatcher-worker-2` 上，界面还没画出来。
     * 曾经就因为漏了这道门，白天推一个 `user_version=30` 的库进去，App 直接
     * 崩回桌面，恢复页一次都没露过面。
     */
    @Test fun theProcessDoesNotTouchRoomBeforeTheStartupSaysItIsSafe() {
        val gateAt = startup.indexOf("DatabaseAccessGate.allow()")
        assertTrue("库确认可用后必须放行闸门", gateAt >= 0)
        assertTrue("放行必须发生在 Room 打开成功之后", gateAt > startup.indexOf("openHelper.writableDatabase"))

        val app = SourceScan.code(source("CardWalletApp.kt"))
        val at = app.indexOf("DatabaseAccessGate.await()")
        assertTrue("进程自发的后台任务必须等闸门", at >= 0)
        assertTrue("等闸门要排在第一个数据库动作之前", at < app.indexOf("backfillMissingDueDates()"))
        // 1.3 起汇率不落库，启动时不再有后台汇率维护：这条断言反过来钉住
        // 「谁都不许在 onCreate 里自发碰汇率缓存」——加回来就是回归。
        assertFalse("启动流程不该再出现汇率缓存维护", app.contains("fxRateCache"))
    }

    /** 广播拉起的进程里没有闸门可用（永远不会被放行），只能自己看文件。 */
    @Test fun theReminderReceiverLooksAtTheFileBecauseThereIsNoGateThere() {
        val receiver = SourceScan.code(source("notification/StatementReminderReceiver.kt"))
        val checkAt = receiver.indexOf("DatabaseCompatibility.openable(")
        assertTrue("广播里必须先判定库是否可开", checkAt >= 0)
        assertTrue("判定要排在取数之前", checkAt < receiver.indexOf("sendToday(context)"))
    }
}
