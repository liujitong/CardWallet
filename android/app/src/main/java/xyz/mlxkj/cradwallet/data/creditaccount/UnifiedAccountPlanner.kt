package xyz.mlxkj.cradwallet.data.creditaccount

import xyz.mlxkj.cradwallet.data.entity.AccountPosition
import xyz.mlxkj.cradwallet.data.entity.BankCreditLimit
import xyz.mlxkj.cradwallet.data.entity.Card
import xyz.mlxkj.cradwallet.data.entity.CardFace
import xyz.mlxkj.cradwallet.data.entity.CardType
import xyz.mlxkj.cradwallet.data.entity.CreditCardStatement
import xyz.mlxkj.cradwallet.data.entity.StatementPayment
import java.math.BigDecimal

/**
 * 银行级信用卡统一账户的**迁移核算内核**。
 *
 * 这里只有纯函数：输入一批快照，输出一份「该怎么迁」的计划，**不碰数据库**。
 * 之所以单独成文件：
 *
 * 1. 迁移是最容易悄悄丢钱的一步，必须能脱离 Room / UI 单测；
 * 2. 预览界面、真正执行迁移、以及日后审计要看到的是**同一份计算**——
 *    若各写一份，就会出现「预览显示 6,200、落库变成 5,000」这种事；
 * 3. 计划是纯数据，可以在事务外先算好、给用户过目，再整包执行。
 *
 * ## 三条不可违背的不变量
 *
 * * 旧套卡的「共享余额取最高」**已随旧模型删除**：套卡从 DB 26 起就是一张
 *   逻辑卡、一个账户，不存在「多张卡争同一个金额」的输入；
 *   除此之外，**一切确定金额都求和**——历史账单、已还金额、最低还款额、积分。
 * * **未知不是零**：来源未确认（金额待配置）时，绝不当作 0 参与计算。
 *   某币种全部来源都未确认 → 结果保持待配置；只要有一个确定值，就只对确定值求和，
 *   并留下一条冲突说明「有几个来源未知、未计入」，让用户自己补。
 * * **共享额度原值搬运，绝不按卡数累加**：`bank_credit_limits` 本身就是
 *   「银行 × 币种」粒度，统一账户只是换了个显示归属。
 */
object UnifiedAccountPlanner {

    // ------------------------------------------------------------ 1. 当前欠款

    /** 一个来源（套卡组或独立卡）在某个币种上的贡献。 */
    data class DebtSource(
        /** 展示用来源名：共用账户写「共用账户：A / B」，独占账户写卡片名。 */
        val label: String,
        val cardIds: List<Long>,
        /** 该来源采用的金额；null 表示这个来源的金额未知。 */
        /** 最小货币单位；null = 未知。 */
        val amount: Long?,
        val confirmed: Boolean,
        /** `SHARED_ACCOUNT`（多张卡共用一个账户）或 `STANDALONE`（该卡独占账户）。 */
        val rule: String,
        /** 参与本次取最高/取值的原始账户，供审计追溯「钱从哪张卡来」。 */
        val rawAccounts: List<AccountPosition>,
    )

    /** 某币种迁移后的当前欠款。 */
    data class CurrencyDebt(
        val currency: String,
        /** null = 待配置（不是 0）。 */
        val amount: Long?,
        val confirmed: Boolean,
        val sources: List<DebtSource>,
    )

    data class CurrentDebtPlan(
        val debts: List<CurrencyDebt>,
        val conflicts: List<MigrationConflict>,
    )

    /**
     * 规划「开启统一账户后账户上有多少钱」。
     *
     * 只有**一阶段**：按账户归集，同币种求和。
     *
     * 以前这里有两阶段（套卡组内取最高，组间求和）——套卡在 DB 26 就已合并成一张
     * 逻辑卡，DB 28 之后每张卡各有自己的账户，「组内多张卡争夺同一个金额」的输入
     * 不存在了，那一阶段连同 `adoptHighest` / 套卡 links 一起删掉。
     *
     * 未确认的金额不按 0 计入，走 [conflicts] 说明。
     */
    fun planCurrentDebts(
        cards: List<Card>,
        /** 这些卡各自账户上的头寸；调用方一次查齐后传入。 */
        accounts: List<AccountPosition>,
        /** 每张逻辑卡的主卡面（调用方用 `facesOfMany` 一次查齐后传入），用于债务来源展示名。 */
        facesByCard: Map<Long, List<CardFace>> = emptyMap(),
    ): CurrentDebtPlan {
        val creditCards = cards.filter { it.cardType == CardType.CREDIT }
        // 展示名优先用卡面；没有卡面（或未传入）时退回银行名，绝不空白。
        val nameOf = creditCards.associate { card ->
            val faceName = facesByCard[card.id]?.firstOrNull()?.cardName?.takeIf { it.isNotBlank() }
            card.id to (faceName?.let { "${card.institution} · $it" } ?: card.institution)
        }
        val closedOf = creditCards.associate { it.id to (it.lifecycleStatus == Card.LIFECYCLE_CLOSED) }

        // 金额挂在**账户**上，所以按账户归集而不是按卡：
        // 已经共用同一账户的几张卡（重复开启、残留成员）天然只算一次。
        val cardsByAccount = creditCards.mapNotNull { card ->
            card.accountId?.let { it to card }
        }.groupBy({ it.first }, { it.second })
        val debtByAccount = accounts
            .filter { it.positionType == AccountPosition.TYPE_DEBT }
            .groupBy { it.accountId }

        val perGroupCurrency = linkedMapOf<Long, Map<String, DebtSource>>()
        for ((accountId, members) in cardsByAccount) {
            val groupAccounts = debtByAccount[accountId] ?: continue
            if (groupAccounts.isEmpty()) continue
            val cardIds = members.map { it.id }
            val isShared = cardIds.size > 1
            val byCurrency = groupAccounts.groupBy { it.currency }
            perGroupCurrency[accountId] = byCurrency.mapValues { (_, list) ->
                // 主键已经是 (账户, 类型, 币种)，一个币种最多一条；
                // 万一有历史重复行，优先取确认过的那条。
                val winner = list.firstOrNull { it.confirmed } ?: list.firstOrNull()
                DebtSource(
                    label = if (isShared) {
                        "共用账户：" + cardIds.joinToString(" / ") { nameOf[it] ?: "#$it" }
                    } else {
                        (nameOf[cardIds.firstOrNull()] ?: "#$accountId") +
                            (if (closedOf[cardIds.firstOrNull()] == true) "（已注销）" else "")
                    },
                    cardIds = cardIds,
                    amount = winner?.amountMinor,
                    confirmed = winner?.confirmed ?: false,
                    rule = if (isShared) RULE_SHARED_ACCOUNT else RULE_STANDALONE,
                    rawAccounts = list,
                )
            }
        }

        // 账户与账户之间，同币种求和
        val currencies = perGroupCurrency.values.flatMap { it.keys }.distinct().sorted()
        val conflicts = mutableListOf<MigrationConflict>()
        val debts = currencies.map { currency ->
            val sources = perGroupCurrency.values.mapNotNull { it[currency] }
            val known = sources.filter { it.confirmed && it.amount != null }
            val unknown = sources.size - known.size
            when {
                known.isEmpty() -> {
                    conflicts += MigrationConflict(
                        CONFLICT_ALL_UNKNOWN,
                        "币种 $currency 的全部 ${sources.size} 个来源都未确认，欠款保持待配置，未当作 0。",
                    )
                    CurrencyDebt(currency, null, false, sources)
                }
                unknown > 0 -> {
                    conflicts += MigrationConflict(
                        CONFLICT_PARTIAL_UNKNOWN,
                        "币种 $currency 有 $unknown 个来源未确认，未计入；已确认的 ${known.size} 个来源按规则求和。",
                    )
                    CurrencyDebt(currency, sumOf(known.mapNotNull { it.amount }), true, sources)
                }
                else -> CurrencyDebt(currency, sumOf(known.mapNotNull { it.amount }), true, sources)
            }
        }
        return CurrentDebtPlan(debts, conflicts)
    }

    // ------------------------------------------------------------ 2. 历史账单

    /** 合并后的一张账户账单草稿（尚未落库）。 */
    data class MergedStatementDraft(
        val billingMonth: String,
        val currency: String,
        val amount: Long,
        val paidAmount: Long,
        val minimumPayment: Long?,
        val statementDate: Long,
        val dueDate: Long,
        val status: String,
        val paidAt: Long?,
        /** 被合并进来的原账单 id，用于迁移还款流水与审计。 */
        val sourceStatementIds: List<Long>,
        /** 原卡名/尾号留在这里做历史快照，账单归属已改为账户。 */
        val notes: String,
    )

    data class StatementMergePlan(
        val drafts: List<MergedStatementDraft>,
        val conflicts: List<MigrationConflict>,
    )

    /**
     * 历史账单迁移：**求和，绝不取最高**。
     *
     * 账单是已经发生的确定业务记录——同一家银行 9 月有两张卡的账单，
     * 合并后就是两张账单金额相加，取最大值等于凭空抹掉一笔欠款。
     *
     * 其他要点：
     * * 已还金额同样求和，但**不得超过合并后的账单金额**（超出即截断并记冲突），
     *   状态随后由「剩余待还」重新推导，不沿用旧状态；
     * * 账单日取最早、还款日取最早（宁可早提醒，不要漏提醒）；
     * * 原卡名与尾号写进 notes 作为历史快照，不再作为账单归属。
     */
    fun planStatementMerge(statements: List<CreditCardStatement>): StatementMergePlan {
        val conflicts = mutableListOf<MigrationConflict>()
        val drafts = statements
            .filter { it.deletedAt == null }
            .groupBy { "${it.billingMonth}|${it.currency}" }
            .map { (key, rows) ->
                val month = rows.first().billingMonth
                val currency = rows.first().currency
                val amount = rows.sumOf { it.amountMinor }
                val rawPaid = rows.sumOf { it.paidAmountMinor }
                val paid = rawPaid.coerceAtMost(amount)
                if (rawPaid > amount) {
                    conflicts += MigrationConflict(
                        CONFLICT_PAID_EXCEEDS,
                        "$month $currency 的已还金额合计 $rawPaid 超过账单合计 $amount，已截断为 $paid。",
                    )
                }
                val remaining = (amount - paid).coerceAtLeast(0L)
                val settled = remaining == 0L
                val minimums = rows.mapNotNull { it.minimumPaymentMinor }
                MergedStatementDraft(
                    billingMonth = month,
                    currency = currency,
                    amount = amount,
                    paidAmount = paid,
                    minimumPayment = minimums.takeIf { it.isNotEmpty() }?.let { sumOf(it) },
                    statementDate = rows.minOf { it.statementDate },
                    dueDate = rows.minOf { it.dueDate },
                    status = if (settled) CreditCardStatement.STATUS_PAID else CreditCardStatement.STATUS_UNPAID,
                    paidAt = if (settled) rows.mapNotNull { it.paidAt }.maxOrNull() else null,
                    sourceStatementIds = rows.map { it.id },
                    notes = buildString {
                        append("由 ${rows.size} 张卡片账单合并：")
                        append(rows.joinToString("、") { "${it.cardNameSnapshot} 尾号${it.cardTailSnapshot}" })
                        val merged = rows.firstOrNull()?.notes.orEmpty()
                        if (merged.isNotBlank()) append("；原备注：$merged")
                    }.take(NOTES_MAX),
                )
            }
            .sortedWith(compareBy({ it.billingMonth }, { it.currency }))
        return StatementMergePlan(drafts, conflicts)
    }

    /** 一条还款流水的新归属。 */
    data class PaymentMove(
        val payment: StatementPayment,
        val targetKey: String,
    )

    /**
     * 还款流水迁移：一条都不能丢，也**不能按最大值去重**。
     *
     * 保持原顺序（按 `paidAt`、其次原 id）、原时间、原备注、原冲正关系；
     * 只改它指向的账单。撤销语义本来就是靠一条负额流水实现（见
     * `StatementPaymentDao` 的说明），所以这里绝不能「合并同类项」。
     */
    fun planPaymentMoves(
        statements: List<CreditCardStatement>,
        paymentsByStatement: Map<Long, List<StatementPayment>>,
    ): List<PaymentMove> {
        val keyOf = statements.filter { it.deletedAt == null }
            .associate { it.id to "${it.billingMonth}|${it.currency}" }
        return paymentsByStatement
            .filterKeys { it in keyOf }
            .flatMap { (statementId, list) -> list.map { it to statementId } }
            .sortedWith(compareBy({ it.first.paidAt }, { it.first.id }))
            .mapNotNull { (payment, statementId) ->
                keyOf[statementId]?.let { PaymentMove(payment, it) }
            }
    }

    // ------------------------------------------------------------ 4. 共享额度与日期

    /**
     * 共享信用额度：**原值搬运**。
     *
     * `bank_credit_limits` 的粒度本来就是「银行 × 币种」，与统一账户一致，
     * 所以迁移只是换个归属显示，**绝不按卡数累加**——三张卡共享 5 万，
     * 迁移后仍是 5 万，不是 15 万。这里原样返回，是为了让「不累加」有唯一的落点。
     */
    fun planCreditLimits(limits: List<BankCreditLimit>): List<BankCreditLimit> =
        limits.filter { it.deletedAt == null }

    data class BillingDatePlan(
        val billingDay: Int?,
        val repaymentDay: Int?,
        val conflicts: List<MigrationConflict>,
    )

    /**
     * 统一账单日 / 还款日：卡片日期一致时自动预填，**不一致时必须交给用户确认**。
     *
     * 不得静默挑一张卡的日期——那等于替用户决定「以后哪天还款」。
     */
    fun planBillingDates(cards: List<Card>): BillingDatePlan {
        val open = cards.filter { it.cardType == CardType.CREDIT && it.lifecycleStatus != Card.LIFECYCLE_CLOSED }
        val billingDays = open.mapNotNull { it.billingDay }.distinct()
        val repaymentDays = open.mapNotNull { it.repaymentDay }.distinct()
        val conflicts = mutableListOf<MigrationConflict>()
        if (billingDays.size > 1) {
            conflicts += MigrationConflict(
                CONFLICT_DATE_MISMATCH, "各卡账单日不一致（$billingDays），需由用户确认统一账单日。")
        }
        if (repaymentDays.size > 1) {
            conflicts += MigrationConflict(
                CONFLICT_DATE_MISMATCH, "各卡还款日不一致（$repaymentDays），需由用户确认统一还款日。")
        }
        return BillingDatePlan(
            billingDay = billingDays.singleOrNull(),
            repaymentDay = repaymentDays.singleOrNull(),
            conflicts = conflicts,
        )
    }

    // ------------------------------------------------------------ 工具

    /** 金额已经是**整数最小单位**，直接加就是精确值——不再需要 BigDecimal 兜底。 */
    private fun sumOf(values: List<Long>): Long = values.sum()

    const val RULE_SHARED_ACCOUNT = "SHARED_ACCOUNT"
    /** 这张卡独占自己的账户，金额直接取它的头寸。 */
    const val RULE_STANDALONE = "STANDALONE"

    const val CONFLICT_ALL_UNKNOWN = "ALL_UNKNOWN"
    const val CONFLICT_PARTIAL_UNKNOWN = "PARTIAL_UNKNOWN"
    const val CONFLICT_PAID_EXCEEDS = "PAID_EXCEEDS_AMOUNT"
    const val CONFLICT_DATE_MISMATCH = "DATE_MISMATCH"

    const val DEFAULT_POINTS_NAME = "通用积分"

    /** 与 `CreditCardStatement.isSettled` 同一阈值：小于它就算还清。 */
    private const val NOTES_MAX = 500
}

/** 迁移里需要用户裁决的冲突（预览页必须逐条展示，不允许静默处理）。 */
data class MigrationConflict(
    val code: String,
    val message: String,
)
