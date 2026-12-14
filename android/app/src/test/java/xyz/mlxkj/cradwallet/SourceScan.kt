package xyz.mlxkj.cradwallet

/**
 * 读源码做守卫断言时的公共工具。
 *
 * ## 为什么需要 [code]
 *
 * 正向断言（「必须有 X」）看原文没问题；但负向断言（「不许出现 X」）**必须只看
 * 可执行代码**。迁移文件的 KDoc 会正大光明地写「本步**不**合并套卡，
 * `shared_asset_links` 原样保留」或「审计表 `shared_asset_merges` 一字不动」——
 * 那是对边界的说明，不是真的动了它。
 *
 * 按原文匹配会把「解释」判成「违规」，于是唯一能让守卫变绿的写法就只剩
 * 「删掉注释」，等于用测试逼着人少写文档。2026-09-22 在
 * `FxRepaymentGuardTest` 上真实踩过一次，这里收成唯一实现。
 *
 * 注意：不能用于含 `http://` 这类字面量的文件——`//` 会被当成行注释截断。
 */
object SourceScan {

    /** 只留可执行代码：剥掉 KDoc / 块注释与行注释。 */
    fun code(text: String): String = text
        .replace(Regex("/\\*[\\s\\S]*?\\*/"), " ")
        .replace(Regex("//[^\\n]*"), " ")

    /** 某段可执行代码出现的次数（用于「恰好 N 条」这类计数断言）。 */
    fun count(haystack: String, needle: String): Int {
        if (needle.isEmpty()) return 0
        var index = haystack.indexOf(needle)
        var found = 0
        while (index >= 0) {
            found++
            index = haystack.indexOf(needle, index + needle.length)
        }
        return found
    }
}
