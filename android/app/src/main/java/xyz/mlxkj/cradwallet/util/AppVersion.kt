package xyz.mlxkj.cradwallet.util

import android.content.Context

/**
 * 当前安装包的展示版本号（`versionName`）。
 *
 * 「关于」页的版本芯片、更新日志页的标题与「当前版本」标记都从这里取，避免再出现界面里
 * 写死版本号、发版后忘记同步的情况（历史上「关于」页曾长期停留在 v1.0FM，
 * 更新日志弹窗标题停留在 v2.0BA）。
 *
 * 注意：**升级判定不使用这里的字符串**。判断「全新安装 / 普通启动 / 版本升级」走的是
 * `PackageInfo.longVersionCode`（见 `DatabaseStartup`），展示用版本号只负责给人看。
 */
object AppVersion {

    /** 不带 `v` 前缀的版本号，如 `2.0BC`；读取失败或为空时返回 null。 */
    fun name(context: Context): String? = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    }.getOrNull()?.takeIf { it.isNotBlank() }

    /** 形如 `v2.0BC`。读取失败时显示 `v—`，不回退到写死的版本号，避免展示过期信息。 */
    fun displayName(context: Context): String = name(context)?.let { "v$it" } ?: "v—"
}
