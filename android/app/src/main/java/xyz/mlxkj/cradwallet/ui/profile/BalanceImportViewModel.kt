package xyz.mlxkj.cradwallet.ui.profile

import xyz.mlxkj.cradwallet.data.amount.Amount
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import xyz.mlxkj.cradwallet.data.repository.AssetRepository
import xyz.mlxkj.cradwallet.data.repository.BalanceChange
import xyz.mlxkj.cradwallet.data.repository.BankRepository
import xyz.mlxkj.cradwallet.data.repository.CardRepository
import xyz.mlxkj.cradwallet.data.repository.InvestmentRepository
import xyz.mlxkj.cradwallet.data.statement.FinancialImportRow
import xyz.mlxkj.cradwallet.data.statement.FinancialImportStatus
import xyz.mlxkj.cradwallet.data.statement.FinancialScreenshotParser
import xyz.mlxkj.cradwallet.data.statement.ScreenshotEntryKind
import xyz.mlxkj.cradwallet.data.statement.ScreenshotTextReader
import xyz.mlxkj.cradwallet.data.statement.matchFinancialEntries
import javax.inject.Inject

/**
 * 「从截图更新余额」的 ViewModel。
 *
 * 流程刻意分成**读图 → 逐条预览并勾选 → 确认更新**三步，中间不碰任何数据：
 * 截图识别一定会出错（认错银行、漏掉小数、串行），所以**绝不允许直接写库**，
 * 必须让用户看到「哪张卡、从多少改到多少」之后自己确认。
 *
 * 真正写库走的是既有的 `AssetRepository.changeBalance(..., SET)`——
 * 它自带乐观并发校验与事务，这里不另开一条写数据的路径。
 *
 * ⚠️ **卡号存在卡面上**（`card_faces`），`Card` 实体上没有卡号字段。所以这里除了
 * 取卡片，还必须把它们的卡面一起取出来交给匹配器——漏传的结果不是报错，而是
 * 「识别到 N 条、0 条可以更新」这种看起来像识别失败、实际是数据没喂全的假故障
 * （2026-10-05 用户截图实测）。
 */
@HiltViewModel
class BalanceImportViewModel @Inject constructor(
    private val reader: ScreenshotTextReader,
    private val cardRepository: CardRepository,
    private val assetRepository: AssetRepository,
    private val investmentRepository: InvestmentRepository,
    private val bankRepository: BankRepository
) : ViewModel() {

    enum class Phase { IDLE, READING, REVIEW, APPLYING }

    val phase = MutableStateFlow(Phase.IDLE)
    val rows = MutableStateFlow<List<FinancialImportRow>>(emptyList())

    /** 一次性提示（成功/失败），界面消费后调用 [clearMessage]。 */
    val message = MutableStateFlow<String?>(null)

    /** 读图阶段的失败原因，与 [message] 分开是因为它要一直显示在空态上，直到重选。 */
    val readError = MutableStateFlow<String?>(null)

    fun clearMessage() {
        message.value = null
    }

    /** 读图 → 识别 → 解析 → 匹配。整个过程不写任何数据。 */
    fun read(uri: Uri) {
        if (phase.value == Phase.READING || phase.value == Phase.APPLYING) return
        phase.value = Phase.READING
        readError.value = null
        message.value = null
        viewModelScope.launch {
            try {
                val entries = reader.readCandidates(uri)
                    .flatMap(FinancialScreenshotParser::parse)
                    .distinctBy { "${it.kind}:${it.prefix}:${it.suffix}:${it.productName}" }
                if (entries.isEmpty()) {
                    readError.value = "没有识别到可更新的余额、欠款或理财。请保留卡号、金额和项目名称后重试。"
                    phase.value = Phase.IDLE
                    return@launch
                }
                val cards = cardRepository.getAllCards().first()
                val accounts = assetRepository.observeAll().first()
                val investments = investmentRepository.observeAll().first()
                val banks = bankRepository.getAllBanks().first()
                // 卡面是匹配卡号的**唯一**依据，必须与卡片同一批取出来传进去。
                val faces = cardRepository.facesOfMany(cards.map { it.id }).values.flatten()
                rows.value = matchFinancialEntries(entries, cards, accounts, investments, banks, faces)
                phase.value = Phase.REVIEW
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                readError.value = "识别失败：${e.message ?: "未知错误"}。请换一张清晰截图重试。"
                phase.value = Phase.IDLE
            }
        }
    }

    fun toggle(index: Int) {
        if (phase.value != Phase.REVIEW) return
        rows.value = rows.value.mapIndexed { i, row ->
            if (i != index || row.status != FinancialImportStatus.READY) row else row.copy(selected = !row.selected)
        }
    }

    fun setAll(selected: Boolean) {
        if (phase.value != Phase.REVIEW) return
        rows.value = rows.value.map { if (it.status == FinancialImportStatus.READY) it.copy(selected = selected) else it }
    }

    /** 写入所有勾选项。逐条独立提交，一条失败不影响其它条。 */
    fun apply() {
        if (phase.value != Phase.REVIEW) return
        val targets = rows.value.filter { it.willUpdate }
        if (targets.isEmpty()) return
        phase.value = Phase.APPLYING
        viewModelScope.launch {
            var saved = 0
            val failed = mutableListOf<String>()
            val applied = mutableSetOf<xyz.mlxkj.cradwallet.data.statement.FinancialScreenshotEntry>()
            targets.forEach { row ->
                try {
                    if (row.entry.kind == ScreenshotEntryKind.INVESTMENT) {
                        val investment = checkNotNull(row.investment)
                        investmentRepository.upsert(investment.copy(costMinor = Amount.fromMajor(row.entry.amount, investment.currency)))
                    } else {
                        assetRepository.changeBalance(
                            expected = checkNotNull(row.account),
                            input = row.entry.amount.toPlainString(),
                            mode = BalanceChange.SET
                        )
                    }
                    saved++
                    applied += row.entry
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failed += listOf(row.entry.bankLabel, row.entry.masked.ifBlank { row.entry.productName }).joinToString(" ")
                }
            }
            // 已写入的条目就地转成「无变化」：它们的 account 快照已经过期，
            // 再点一次「更新」会被乐观并发校验拦下并报一句听不懂的错，不如直接禁掉。
            rows.value = rows.value.map { row ->
                if (row.entry in applied) {
                    row.copy(status = FinancialImportStatus.UNCHANGED, selected = false)
                } else {
                    row
                }
            }
            message.value = when {
                failed.isEmpty() -> "已更新 $saved 条数据。"
                saved == 0 -> "更新失败：${failed.joinToString("、")}。"
                else -> "已更新 $saved 条；${failed.joinToString("、")} 未更新。"
            }
            phase.value = Phase.REVIEW
        }
    }

    /** 重新选一张图。 */
    fun reset() {
        if (phase.value == Phase.APPLYING) return
        rows.value = emptyList()
        readError.value = null
        message.value = null
        phase.value = Phase.IDLE
    }
}
