package xyz.mlxkj.cradwallet.ui.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * 一个版本的更新日志。
 *
 * @param version 展示用版本号，不带 `v` 前缀，与 `versionName` 同号（如 `1.0.1`）
 * @param items 该版本面向用户的变化，一条一句，不写内部重构
 */
data class ReleaseNote(
    val version: String,
    val items: List<String>
)

/**
 * 全部更新日志，**最新排在最前**。
 *
 * 维护约定：
 * - 只写**用户能感知**的变化；内部重构、重命名、补测试不进这里；
 * - 涉及数据库结构变化时，要写清「数据库版本从几升到几」以及「旧数据是否保留」；
 * - 发新版时在最前面插入一条，并把 [VISIBLE_RELEASE_COUNT] 之外的旧版本交给界面折叠。
 *
 * 第一条的 `version` 必须与 `versionName` 完全一致（`ReleaseNotesTest` 钉住）：
 * 不一致时首启弹窗会因为匹配不到而**什么都不显示**，看起来像「更新日志坏了」。
 */
val RELEASE_NOTES: List<ReleaseNote> = listOf(
    ReleaseNote(
        "1.0.1",
        listOf(
            "记账：信用卡与储蓄卡分开放，卡片只保留「这张卡是什么」，账单日、还款日、额度与欠款都挂在账户上；同一张卡换了卡面、加了一张副卡，历史账单不会跟着变。",
            "账单：按月记录最终账单，人民币与外币可以分开记；一张账单一笔笔记还款，还完自动置为已还清，记错了可以撤销。",
            "统一账户：一家银行的多张卡可以共用一份账务，欠款与存款只记一次，不会因为几张卡各有一笔账而被算成好几份；单张卡注销、解绑、换卡都不影响账户的历史账单。",
            "资产与负债：按银行与币种汇总存款、欠款、贷款本金与投资本金，净资产只算一次；金额按币种精度用整数存储与累加，不会攒出 0.01 元的尾差。",
            "外币：汇率实时获取，外币欠款按当日汇率折算；外币还款助手按现汇/现钞分别估算购汇成本，缺汇率时明说「算不出来」，不会拿 1:1 或旧价顶上。",
            "提醒：账单日与还款日提醒、财务日历与待办，都按「账户」判断本月是否已经录入，不会因为换了一张代表卡而重复提醒。",
            "备份：本地导出加密备份，也可以直接传到任意 WebDAV 网盘（如坚果云）；备份用口令加密，口令丢了谁也打不开。",
            "电脑端：同一份备份在电脑上解密后只读浏览，卡片按真实卡面平铺、资产按机构与币种成图；写数据只在手机上做，两端不会互相覆盖。"
        )
    )
)

/**
 * 默认展开的版本数量，其余折叠在「查看更早版本」之后。
 *
 * 取 5 是因为首启弹窗与「关于 → 更新日志」页都要在一屏内读完最近几次变化，
 * 再往上翻的属于历史考古，交给用户主动点开。
 */
const val VISIBLE_RELEASE_COUNT = 5

/** 渲染成纯文本，供日志、测试断言等不需要排版的地方使用。 */
fun renderReleaseNotes(notes: List<ReleaseNote>): String =
    notes.joinToString("\n\n") { note ->
        buildString {
            append(note.version)
            note.items.forEach { item -> append('\n').append("• ").append(item) }
        }
    }

/**
 * 首启弹窗该展示哪些版本的日志（2.7）。
 *
 * **只展示当前安装版本**：用户从 2.5 直接升到 2.7 时，不应该先弹 2.6 再弹 2.7，
 * 连弹多个弹窗既打断升级流程，也让「这次更新了什么」变得模糊。
 * 完整历史由「我的 → 系统设置 → 关于 → 更新日志」承载，那里默认展开最近 5 个版本。
 *
 * 万一安装包的版本号没在 [RELEASE_NOTES] 里登记（例如内部测试包），
 * 退回「只显示最新一条」，而不是把全部日志一次性倒给用户——**任何情况下都不会连弹多条**。
 */ 
fun releaseNotesFor(displayVersion: String): List<ReleaseNote> =
    RELEASE_NOTES.filter { it.version == displayVersion }.ifEmpty { RELEASE_NOTES.take(1) }

/**
 * 紧凑的文本排版，供首启更新日志弹窗使用。
 *
 * 弹窗里不放卡片（`AlertDialog` 的正文区本来就窄），只做「版本号加粗 + 逐条项目符号」；
 * 「关于 → 更新日志」页用的是更宽松的卡片排版，两处共用同一份 [ReleaseNote] 数据。
 */
@Composable
fun ReleaseNotesText(notes: List<ReleaseNote>, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        notes.forEach { note ->
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(
                    note.version,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                note.items.forEach { item ->
                    Text(
                        "• $item",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}
