package xyz.mlxkj.cradwallet.util

import android.content.Context
import kotlin.system.exitProcess

/**
 * 重启回启动页。
 *
 * 用途只有一个：**导入数据库备份之后**。整库文件被替换时 Room 还持有旧库的句柄，
 * 关库换文件之后必须让进程重新走一遍启动流程（`SplashActivity` → `DatabaseStartup`
 * 重新打开并迁移新库），否则后续任何查询都会撞在已关闭的连接上。
 *
 * 走 `getLaunchIntentForPackage` 而不是直接指向 `MainActivity`：
 * 这样重启后的入口与用户手动冷启动完全一致，不会漏掉启动页上的任何逻辑。
 */
fun restartToMain(context: Context) {
    val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)
    if (intent != null) {
        intent.addFlags(
            android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK
        )
        context.startActivity(intent)
    }
    exitProcess(0)
}
