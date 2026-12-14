package xyz.mlxkj.cradwallet.data.statement

/**
 * 还款流水的「记账规则」（2.7 部分还款 / 撤销）。
 *
 * 这里刻意做成**纯函数 + 纯数据**：没有 Room、没有 Android 依赖，
 * 因此「部分还款 → 多次还款 → 全部还清 → 撤销 → 负债恢复」这条链路上
 * 每一个金额推演都能用固定数字钉在 JVM 单元测试里（见 `PaymentLedgerTest`）。
 *
 * ## 为什么撤销不新增字段，而是写一条「冲正」流水
 *
 * 撤销要同时满足两件事：**账要平**（累计已还与负债都必须退回去）和**留痕**
 * （不能把原始记录删掉，否则过几天没人说得清金额为什么变过）。
 * 本项目的做法是按会计上的冲正处理：原始流水**原样保留**，另写一条金额为负的记录，
 * 备注里带上它冲的是哪一条（[reversalNotes]），两条相加正好抵消。
 *
 * 这样做还有两个额外好处：
 * - 累计已还与流水始终自洽（`已还 = 所有流水金额之和`），不会出现「账单说还了 300，
 *   但流水加起来只有 800 中的一部分」这种解释不通的差额；
 * - 不需要改数据库结构——2.7 的 Room 版本与 18→19 迁移保持原样，
 *   已经升级到 19 的用户不会因为这次修复被要求清数据重装。
 */
object PaymentLedger {

    /** 冲正流水的备注前缀。格式：`REVERSAL_OF=<原流水 id> 原因…` */
    const val REVERSAL_PREFIX = "REVERSAL_OF="

    // CardWallet 起金额一律是「最小货币单位」的整数，比较不需要容差：
    // 整数上 `paid >= bill` 就是结清，不存在 0.1+0.2 那类浮点尾差。

    /** 构造一条冲正流水的备注。 */
    fun reversalNotes(originalId: Long, reason: String = ""): String {
        val trimmed = reason.trim()
        return if (trimmed.isEmpty()) "$REVERSAL_PREFIX$originalId"
        else "$REVERSAL_PREFIX$originalId $trimmed"
    }

    /** 解析冲正流水指向的原流水 id；不是冲正流水则返回 null。 */
    fun reversalOf(notes: String): Long? {
        if (!notes.startsWith(REVERSAL_PREFIX)) return null
        val rest = notes.removePrefix(REVERSAL_PREFIX)
        val token = rest.substringBefore(' ')
        return token.toLongOrNull()
    }

    /** 冲正原因（备注里除前缀外的部分）；没有则返回空串。 */
    fun reversalReason(notes: String): String {
        if (reversalOf(notes) == null) return ""
        return notes.removePrefix(REVERSAL_PREFIX).substringAfter(' ', "").trim()
    }

    /** 已经被冲正掉的原流水 id 集合。 */
    fun reversedIds(notesById: List<Pair<Long, String>>): Set<Long> =
        notesById.mapNotNull { (_, notes) -> reversalOf(notes) }.toSet()

    /** 本次还款后账单的累计已还金额（不会超过账单金额）。 */
    fun paidAfterPayment(billAmount: Long, paidAmount: Long, payment: Long): Long =
        minOf(billAmount, paidAmount + payment).coerceAtLeast(0L)

    /**
     * 撤销 [payment] 后账单的累计已还金额。
     *
     * 用 `coerceAtLeast(0.0)` 而不是减到负数：账单金额被手动改小过时可能出现
     * 「累计已还 > 账单金额」，撤销只把多出来的部分清掉，不会算出负的已还金额。
     */
    fun paidAfterReversal(paidAmount: Long, payment: Long): Long =
        (paidAmount - payment).coerceAtLeast(0L)

    /** 累计已还达到账单金额即为结清。 */
    fun isSettled(billAmount: Long, paidAmount: Long): Boolean = paidAmount >= billAmount

    /**
     * 撤销一笔还款时应当加回负债的金额。
     *
     * **原样加回当初扣减的数额**（`adjustedAmount`），不按当前余额重算：余额可能已经被其它操作改过，
     * 重算会凭空产生新的差额。只有「当时确实同步减少过负债」且扣减额为正时才加回。
     */
    fun debtRestoreAmount(adjustedDebt: Boolean, adjustedAmount: Long): Long =
        if (adjustedDebt && adjustedAmount > 0L) adjustedAmount else 0L

    /** 冲正流水的金额：与原记录等额反向，两条相加正好抵消。 */
    fun reversalAmount(paymentAmount: Long): Long = -paymentAmount

    /**
     * 校验一笔还款金额是否可入账。
     *
     * 返回 null 表示通过，否则是给用户看的错误文案。
     */
    fun validatePayment(billAmount: Long, paidAmount: Long, payment: Long): String? {
        if (payment <= 0L) return "还款金额应大于 0"
        val remaining = (billAmount - paidAmount).coerceAtLeast(0L)
        if (remaining == 0L) return "该账单已经还清"
        if (payment > remaining) return "还款金额应大于 0 且不超过剩余待还金额"
        return null
    }

    /**
     * 校验某条流水能否被撤销。
     *
     * [rows] 是同一张账单下所有流水（id 与备注），用于判断「这条是冲正行吗」
     * 与「这条是不是已经被冲正过了」。
     */
    fun validateReversal(
        rows: List<Pair<Long, String>>,
        targetId: Long,
        targetAmount: Long
    ): String? {
        val target = rows.firstOrNull { it.first == targetId }
            ?: return "还款记录不存在"
        if (reversalOf(target.second) != null) return "冲正记录不能再次撤销"
        if (targetId in reversedIds(rows)) return "该还款记录已经撤销"
        if (targetAmount <= 0L) return "该还款记录金额异常，无法撤销"
        return null
    }

    /** 展示用金额：去掉多余小数尾巴（金额是最小单位，这里按币种精度还原）。 */
    fun plain(minor: Long, currency: String): String =
        xyz.mlxkj.cradwallet.data.amount.Amount.toMajor(minor, currency)
            .stripTrailingZeros().toPlainString()
}
