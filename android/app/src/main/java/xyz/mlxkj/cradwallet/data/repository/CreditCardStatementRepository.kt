package xyz.mlxkj.cradwallet.data.repository

import kotlinx.coroutines.flow.Flow
import xyz.mlxkj.cradwallet.data.dao.CreditCardStatementDao
import xyz.mlxkj.cradwallet.data.entity.CreditCardStatement
import androidx.room.withTransaction
import xyz.mlxkj.cradwallet.data.database.AppDatabase
import xyz.mlxkj.cradwallet.data.database.EntityWriter
import kotlin.math.max
import xyz.mlxkj.cradwallet.data.statement.StatementDates
import xyz.mlxkj.cradwallet.data.statement.PaymentLedger
import xyz.mlxkj.cradwallet.data.entity.StatementPayment

class CreditCardStatementRepository(
    private val dao: CreditCardStatementDao,
    private val database: AppDatabase,
    private val writer: EntityWriter,
    /** 当前头寸的唯一写入规则（含「已确认的零外币欠款物理移除」）见 [AssetRepository.writePosition]。 */
    private val assets: AssetRepository,
) {
    fun observeAll(): Flow<List<CreditCardStatement>> = dao.observeAll()

    /**
     * 某个信用卡统一账户名下的全部账单。
     *
     * 账单页、账户详情与「本期是否已录入」的判断都走它——统一账户的账单归属是
     * 账户而不是某张卡，拿卡片 id 去查会永远查不到。
     */
    suspend fun statementsOfAccount(accountId: Long): List<CreditCardStatement> = dao.accountLevelOf(accountId)

    suspend fun upsert(value: CreditCardStatement) = database.withTransaction {
        dao.upsert(value.copy(updatedAt = System.currentTimeMillis()))
    }

    /**
     * 删除账单并顺带清掉它的还款流水。**两步都是物理删除。**
     *
     * 流水是账单的从属数据：账单没了还留着流水，会让「本月已还」这类按流水的统计虚高。
     * 两步放在同一事务里，避免中途失败留下孤儿流水。
     *
     * ## 为什么这里破例用物理删除（2026-09-26 修）
     *
     * 账单表有一条唯一索引 `(cardId, billingMonth, currency)`，**它不认识墓碑**。
     * 走墓碑时行还留在表里，于是「删掉 9 月账单 → 想重新记一条」会撞唯一索引，
     * 报 `UNIQUE constraint failed`，界面显示「该卡本月已有相同币种账单」——
     * 用户看到的就是「删了之后再也建不回来」。
     *
     * 项目总体原则仍是「删除只写墓碑」，但账单不是**实体**而是**可重建的台账记录**：
     * 它的价值在于当下这笔数字对不对，而不在于「这里曾经有过一笔被删的账」。
     * 所以账单（连同它的从属流水）改为真删除，理由与边界见 docs/DECISIONS.md。
     *
     * 顺带：2 代没有增量同步，[EntityWriter] KDoc 里「物理删除同步不到第二台设备」
     * 那条理由在这里已不成立（同步那一整套随增量同步一起删掉了）。
     *
     * 见 [purgeTombstoned]，它负责清掉本次改动之前遗留的墓碑行。
     */
    suspend fun deleteById(id: Long) = database.withTransaction {
        // 含墓碑行一起取：墓碑流水也占着 (statementId) 的检索面，留着没意义。
        database.statementPaymentDao().allRowsFor(id).forEach { payment ->
            database.statementPaymentDao().deleteByIdHard(payment.id)
        }
        dao.deleteByIdHard(id)
    }

    /**
     * 清掉同一 (卡片, 月份, 币种) 上遗留的墓碑账单行，为新建让路。
     *
     * 为什么要它：`deleteById` 改成真删除**只对新发生的删除生效**，本次改动之前
     * 已经被墓碑化的行（`deletedAt IS NOT NULL`）仍然躺在表里、仍然占着唯一索引，
     * 所以老库里「删过的那条」依旧建不回来。保存前先调它，这段历史债就自然消掉。
     *
     * 只按唯一索引的三列定位，不会误伤别的月份/币种。
     *
     * [cardIds] 可以给多张卡：统一账户下账单可能挂在**任意一张成员卡**上
     * （代表卡只是「成员里 id 最小的一张」，不代表历史账单的落点），
     * 只清代表卡会漏掉真正占位的那一行。
     */
    suspend fun purgeTombstoned(cardIds: Collection<Long>, month: String, currency: String): Int =
        database.withTransaction {
            cardIds.toSet().sumOf { purgeTombstonedOfCard(it, month, currency) }
        }

    /** 单卡版本，语义同上；批量入口见 [purgeTombstoned]。 */
    suspend fun purgeTombstoned(cardId: Long, month: String, currency: String): Int =
        purgeTombstoned(listOf(cardId), month, currency)

    /**
     * 清掉账户级账单在 (账户, 月份, 币种) 上的墓碑行。
     *
     * 账户级账单的 `cardId` 可能为空，唯一索引对它不生效（SQLite 认为 NULL 互不相等），
     * 「删掉再记一条」不会撞索引，但也必须把那行墓碑清掉，否则同月会出现两条。
     */
    suspend fun purgeTombstonedInAccount(accountId: Long, month: String, currency: String): Int =
        database.withTransaction {
            val stale = dao.tombstonedInAccount(accountId, month, currency)
            stale.forEach { bill ->
                database.statementPaymentDao().allRowsFor(bill.id).forEach { payment ->
                    database.statementPaymentDao().deleteByIdHard(payment.id)
                }
                dao.deleteByIdHard(bill.id)
            }
            stale.size
        }

    private suspend fun purgeTombstonedOfCard(cardId: Long, month: String, currency: String): Int {
        val stale = dao.tombstonedFor(cardId, month, currency)
        stale.forEach { bill ->
            database.statementPaymentDao().allRowsFor(bill.id).forEach { payment ->
                database.statementPaymentDao().deleteByIdHard(payment.id)
            }
            dao.deleteByIdHard(bill.id)
        }
        return stale.size
    }

    suspend fun getById(id: Long) = dao.getById(id)
    suspend fun countForMonth(cardId: Long, month: String) = dao.countForMonth(cardId, month)
    suspend fun unpaidDueBetween(start: Long, end: Long) = dao.unpaidDueBetween(start, end)
    fun observePayments() = database.statementPaymentDao().observeAll()

    /**
     * 升级自 DB17 的账单日期幂等回填；资料不足或卡已注销时保持 0。
     *
     * 账户级账单的日期**只听账户**（成员卡各自的日期早已被账户接管）；
     * 按卡管理的账单才看卡。拿卡去判账户级账单，会在代表卡注销后永远填不上。
     */
    suspend fun backfillMissingDueDates() = database.withTransaction {
        val cards = database.cardDao().getAllCardsOnce().associateBy { it.id }
        val accounts = database.creditAccountDao().accountsOnce().associateBy { it.id }
        val now = System.currentTimeMillis()
        dao.getAllOnce().filter { it.dueDate == 0L }.forEach { bill ->
            val billingDay: Int?
            val repaymentDay: Int?
            if (bill.isAccountLevel) {
                val account = accounts[bill.accountId]
                billingDay = account?.billingDay
                repaymentDay = account?.repaymentDay
            } else {
                val card = bill.cardId?.let { cards[it] }
                billingDay = card?.billingDay
                repaymentDay = card?.repaymentDay
            }
            val due = StatementDates.dueDate(bill.statementDate, billingDay, repaymentDay)
            if (due > 0) dao.backfillDueDate(bill.id, due, now)
        }
    }

    /** 标记还清与扣减负债处于同一事务；返回实际扣减金额。 */
    suspend fun recordPayment(id: Long, amountMinor: Long, adjustDebt: Boolean, notes: String = ""): PaymentResult = database.withTransaction {
        val statement = dao.getById(id) ?: return@withTransaction PaymentResult.Error("账单不存在")
        val invalid = PaymentLedger.validatePayment(statement.amountMinor, statement.paidAmountMinor, amountMinor)
        if (invalid != null) return@withTransaction PaymentResult.Error(invalid)
        // 「仅记录还款」不碰负债，因此找不到负债账户也不能拦住这次记账；
        // 只有用户明确要求同步减少负债时，找不到账户才算失败（宁可不记也不留半完成的账）。
        val adjusted = if (adjustDebt) {
            val debtAccountId = debtAccountIdOf(statement)
                ?: return@withTransaction PaymentResult.Error("这张账单没有可用的欠款账户，无法同步减少负债")
            adjustedDebtAmountMinor(debtAccountId, statement.currency, amountMinor, increase = false)
                ?: return@withTransaction PaymentResult.Error("该账户没有对应币种的欠款金额，无法同步减少负债")
        } else 0L
        val newPaid = PaymentLedger.paidAfterPayment(
            statement.amountMinor, statement.paidAmountMinor, amountMinor
        )
        val completed = PaymentLedger.isSettled(statement.amountMinor, newPaid)
        val now = System.currentTimeMillis()
        database.statementPaymentDao().insert(
            StatementPayment(statementId = id, amountMinor = amountMinor,
                currency = statement.currency, paidAt = now,
                adjustedDebt = adjustDebt, adjustedAmountMinor = adjusted, notes = notes))
        dao.upsert(statement.copy(
            status = if (completed) CreditCardStatement.STATUS_PAID else CreditCardStatement.STATUS_UNPAID, paidAt = if (completed) now else null,
            paidAmountMinor = newPaid,
            debtAdjustmentStatus = if (adjustDebt || statement.debtAdjustmentStatus == "APPLIED") "APPLIED" else "NONE",
            debtAdjustedAmountMinor = statement.debtAdjustedAmountMinor + adjusted, updatedAt = now
        ))
        PaymentResult.Success(adjusted)
    }

    /**
     * 撤销（冲正）单笔还款。
     *
     * 三件事必须在同一个事务里一起成功或一起失败，否则会出现「钱退回去了、账没退」
     * 或者「账退了、负债没退」这类无法解释的差额：
     * 1. 原始流水**原样保留**（审计），另写一条金额为负的冲正流水，备注里记录它冲的是哪一条；
     * 2. 账单的累计已还金额退回本次还款额，结清状态按新的金额重新推导；
     * 3. 如果原记录当时同步减少过负债，把扣掉的那部分金额**原样加回**同一个币种账户。
     *
     * 返回实际恢复的负债金额。
     */
    suspend fun reversePayment(paymentId: Long, reason: String = ""): PaymentResult = database.withTransaction {
        val paymentDao = database.statementPaymentDao()
        val payment = paymentDao.getById(paymentId)
            ?: return@withTransaction PaymentResult.Error("还款记录不存在")
        val rows = paymentDao.rowsFor(payment.statementId).map { it.id to it.notes }
        val invalid = PaymentLedger.validateReversal(rows, paymentId, payment.amountMinor)
        if (invalid != null) return@withTransaction PaymentResult.Error(invalid)
        val statement = dao.getById(payment.statementId)
            ?: return@withTransaction PaymentResult.Error("账单不存在，无法撤销")

        // 原样加回当初扣减的金额（见 PaymentLedger.debtRestoreAmount）：按当前余额重算会引入新的差额。
        val toRestore = PaymentLedger.debtRestoreAmount(payment.adjustedDebt, payment.adjustedAmountMinor)
        val restored = if (toRestore > 0L) {
            val debtAccountId = debtAccountIdOf(statement)
                ?: return@withTransaction PaymentResult.Error("这张账单没有可用的欠款账户，无法恢复负债")
            adjustedDebtAmountMinor(debtAccountId, payment.currency, toRestore, increase = true)
                ?: return@withTransaction PaymentResult.Error("该账户不可用，无法恢复负债")
        } else 0L

        val now = System.currentTimeMillis()
        val newPaid = PaymentLedger.paidAfterReversal(statement.paidAmountMinor, payment.amountMinor)
        val completed = PaymentLedger.isSettled(statement.amountMinor, newPaid)
        paymentDao.insert(
            StatementPayment(
                statementId = payment.statementId,
                // 冲正行金额取负：累计已还 = 所有流水之和，账自然平。
                amountMinor = PaymentLedger.reversalAmount(payment.amountMinor),
                currency = payment.currency,
                paidAt = now,
                adjustedDebt = payment.adjustedDebt,
                adjustedAmountMinor = -restored,
                notes = PaymentLedger.reversalNotes(paymentId, reason),
            )
        )
        dao.upsert(statement.copy(
            status = if (completed) CreditCardStatement.STATUS_PAID else CreditCardStatement.STATUS_UNPAID,
            paidAt = if (completed) statement.paidAt else null,
            paidAmountMinor = newPaid,
            debtAdjustedAmountMinor = (statement.debtAdjustedAmountMinor - restored).coerceAtLeast(0L),
            updatedAt = now
        ))
        PaymentResult.Success(restored)
    }

    /**
     * 这笔账单的欠款该落在哪个账户。
     *
     * * **账户级账单**：只听 `statement.accountId`（账单主体就是账户）。
     *   出账卡后来注销 / 解绑 / 删除都不影响——这正是 1.4 修的那一类问题。
     * * **按卡管理的账单**：优先卡片当前的账户（用户把卡关联到别的账户后，
     *   负债要跟着走），卡已经不在时才退回写入时记下的账户。
     *
     * 账户本身不可用（已删除）时返回 null，调用方据此报错而不是静默写进空账户。
     */
    private suspend fun debtAccountIdOf(statement: CreditCardStatement): Long? {
        val recorded = statement.accountId.takeIf { it > 0 }
        val target = if (statement.isAccountLevel) {
            recorded
        } else {
            statement.cardId?.let { database.cardDao().getCardByIdOnce(it)?.accountId } ?: recorded
        } ?: return null
        return target.takeIf { database.creditAccountDao().accountById(it) != null }
    }

    /**
     * 增减**账户**同币种欠款金额，返回实际变动金额（同步失败时返回 null）。
     *
     * 1.4 起入参是账户而不是卡片：账户级账单没有「唯一的那张卡」，
     * 拿卡当入口会在卡注销后永远扣不动负债。
     *
     * ## 还清之后那一行可能已经不在库里了（2026-10-05）
     *
     * 已确认的零外币欠款按统一规则被**物理移除**（见 `AssetRepository.writePosition`），
     * 所以「撤销还款」不能再假设头寸一定存在：
     * * **增加**（撤销）：头寸不在了就按原还款记录里记的实际调整额**重建**它——
     *   账户有效即可，这正是「恢复该币种头寸」要的效果；
     * * **减少**（还款）：头寸不在了就没有可扣的数，宁可失败也不猜。
     * 两种方向遇到**金额未知（NULL）**的头寸都直接失败——未知不等于 0。
     */
    private suspend fun adjustedDebtAmountMinor(
        owner: Long,
        currency: String,
        amount: Long,
        increase: Boolean
    ): Long? {
        // 账户失效（删除）时不写：宁可不记，也不留一笔挂在历史账户上的钱。
        if (database.creditAccountDao().accountById(owner) == null) return null
        val current = database.assetDao().getOnce(
            owner, xyz.mlxkj.cradwallet.data.entity.AccountPosition.TYPE_DEBT, currency
        )
        if (current != null && current.amountMinor == null) return null
        val currentMinor = current?.amountMinor ?: 0L
        return if (increase) {
            assets.writePosition(
                accountId = owner,
                positionType = xyz.mlxkj.cradwallet.data.entity.AccountPosition.TYPE_DEBT,
                currency = currency,
                amountMinor = currentMinor + amount,
                confirmed = true,
                label = current?.label.orEmpty(),
            )
            amount
        } else {
            if (current == null) return null
            val delta = minOf(maxOf(0L, currentMinor), amount)
            assets.writePosition(
                accountId = owner,
                positionType = xyz.mlxkj.cradwallet.data.entity.AccountPosition.TYPE_DEBT,
                currency = currency,
                amountMinor = maxOf(0L, currentMinor - delta),
                confirmed = true,
                label = current.label,
            )
            delta
        }
    }

    suspend fun markPaid(id: Long, adjustDebt: Boolean): PaymentResult {
        val bill = dao.getById(id) ?: return PaymentResult.Error("账单不存在")
        return recordPayment(id, max(0L, bill.amountMinor - bill.paidAmountMinor), adjustDebt)
    }
}

sealed interface PaymentResult {
    data class Success(val adjustedAmountMinor: Long) : PaymentResult
    data class Error(val message: String) : PaymentResult
}
