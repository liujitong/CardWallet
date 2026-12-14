package xyz.mlxkj.cradwallet.data.database

import kotlinx.coroutines.CompletableDeferred

/**
 * 「现在能不能碰 Room」的唯一开关。
 *
 * ## 为什么需要它
 *
 * 兼容性预检在 [xyz.mlxkj.cradwallet.ui.component.DatabaseStartup] 里做，那是 Compose
 * 层的事，发生在进程起来之后、界面画出来之前。而 `Application.onCreate` 里那几个后台
 * 任务（账单到期日兜底、汇率补齐）比它**更早**——它们一上来就是
 * `database.withTransaction`，版本不符的库当场抛 `IllegalStateException`：
 *
 * ```
 * A migration from 30 to 1 was required but not found.
 *   at BaseRoomConnectionManager.onMigrate(...)
 *   at RoomDatabaseKt.withTransaction(...)   // DefaultDispatcher-worker-2
 * ```
 *
 * 界面还没来得及渲染就崩了，预检等于没写——用户看到的就是「打开即闪退、重启再闪退」，
 * 连导出的机会都没有。
 *
 * 于是凡**不经过界面**就会碰到 Room 的入口，都必须先过这道门：
 * [xyz.mlxkj.cradwallet.ui.component.DatabaseStartup] 确认库可用后调用 [allow]，
 * 等待方才继续；版本不符时 [allow] 永远不会被调用，等待方就一直挂在那里，
 * 一次 Room 都不碰。
 *
 * ## 不替代预检
 *
 * 这里**不做**任何文件判断，判定仍然只有 [xyz.mlxkj.cradwallet.data.backup.DatabaseCompatibility]
 * 一份——多写一份规则迟早会有一条漏掉 identity_hash。
 */
object DatabaseAccessGate {

    private val opened = CompletableDeferred<Unit>()

    /**
     * 放行：库已经确认可用（版本相符且身份哈希一致，或全新安装）。幂等。
     */
    fun allow() {
        opened.complete(Unit)
    }

    /** 不经挂起的判断——给不能等待的调用点（广播接收器）用。 */
    val allowed: Boolean get() = opened.isCompleted

    /**
     * 等到可以安全访问 Room 为止。
     *
     * 库不符时不会返回：调用方挂在协程里，既不碰 Room 也不影响界面。
     */
    suspend fun await() {
        opened.await()
    }
}
