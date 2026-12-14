package xyz.mlxkj.cradwallet.data.repository

import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow
import xyz.mlxkj.cradwallet.data.database.AppDatabase
import xyz.mlxkj.cradwallet.data.database.EntityWriter
import xyz.mlxkj.cradwallet.data.entity.*
import xyz.mlxkj.cradwallet.data.fxrepayment.BocOfficial
import xyz.mlxkj.cradwallet.data.fxrepayment.BocQuoteRow
import xyz.mlxkj.cradwallet.data.fxrepayment.decimal
import xyz.mlxkj.cradwallet.data.fxrepayment.normalizedRate
import java.math.RoundingMode
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 购汇 / 还款档案。
 *
 * 删除一律走墓碑，见 [EntityWriter]：读路径过滤 `deletedAt IS NULL`，所以墓碑与
 * 物理删除在界面上等价，但墓碑保留了痕迹，也不会让主键上的旧行与新行相撞。
 *
 * `bank_fx_quotes` 是行情缓存，是可重建的派生数据，两端各自抓取即可。
 */
@Singleton
class FxRepaymentRepository @Inject constructor(
    private val database: AppDatabase,
    private val writer: EntityWriter
) {
    private val dao get() = database.fxRepaymentDao()

    fun observeProfiles(): Flow<List<RepaymentFxProfile>> = dao.observeProfiles()
    fun observeQuotes(): Flow<List<BankFxQuote>> = dao.observeQuotes()
    fun observePurchases(): Flow<List<FxPurchaseRecord>> = dao.observePurchases()
    fun observeAlertRules(): Flow<List<FxAlertRule>> = dao.observeAlertRules()

    // ─────────────────────────── 还款档案（每卡一份）

    suspend fun saveProfile(value: RepaymentFxProfile) = database.withTransaction {
        dao.saveProfile(value.copy(updatedAt = System.currentTimeMillis()))
    }

    // ─────────────────────────── 汇率提醒

    /**
     * 保存一条提醒规则。
     *
     * 同一「账单 + 规则类型」只能有一条（表上有同样含义的唯一索引）。用户删掉
     * 再重新加一条时，要**复活原来那一行**而不是插新行——插新行会撞上墓碑行占用的
     * 主键。
     */
    suspend fun saveAlertRule(rule: FxAlertRule) = database.withTransaction {
        val existing = dao.alertRule(rule.statementId, rule.ruleType)
        val id = existing?.id ?: rule.id
        if (id > 0) dao.reviveAlertRule(id)
        dao.upsertAlertRule(rule.copy(id = id, updatedAt = System.currentTimeMillis()))
    }

    suspend fun deleteAlertRule(id: Long) = database.withTransaction {
        writer.tombstone("fx_alert_rules", mapOf("id" to id))
    }

    // ─────────────────────────── 行情缓存（可重建）

    suspend fun addManualQuote(
        bank: String, currency: String, raw: String, unit: Int, quotedAt: Long
    ): Result<Long> = runCatching {
        val rate = normalizedRate(raw, unit)
        require(rate.signum() > 0) { "现汇卖出价必须大于0" }
        dao.insertQuote(
            BankFxQuote(
                bankCode = bank, foreignCurrency = currency,
                rawRate = decimal(raw).toPlainString(), quoteUnit = unit,
                normalizedRate = rate.stripTrailingZeros().toPlainString(),
                source = "用户手动录入 · 银行现汇卖出价",
                quotedAt = quotedAt, fetchedAt = System.currentTimeMillis()
            )
        )
    }

    suspend fun quoteRange(bank: String, currency: String, from: Long, to: Long) =
        dao.quoteRange(bank, "CNY", currency, from, to)

    // ───────────────── 中国银行官方牌价

    /** 官方牌价最近一次更新时间（null 表示一次都没抓到过）。 */
    fun observeOfficialUpdatedAt(): Flow<Long?> = dao.observeLatestOfficialAt()

    suspend fun officialUpdatedAt(): Long? = dao.latestOfficialAtOnce()

    suspend fun latestOfficialSell(currency: String): BankFxQuote? = dao.latestOfficialSell(currency)

    suspend fun latestSell(bank: String, currency: String): BankFxQuote? = dao.latestSell(bank, currency)

    /**
     * 落地一次官方牌价抓取结果。
     *
     * 用 IGNORE 而不是覆盖：同一牌价时间点重复抓取不会改写已存记录，
     * 抓取失败时**什么都不删**，界面继续用最近一次有效缓存（见 [BocSpotSellSource]）。
     *
     * @return 实际新增的条数（重复抓取为 0）。
     */
    suspend fun saveOfficialQuotes(rows: List<BocQuoteRow>, fetchedAt: Long): Int {
        var inserted = 0
        database.withTransaction {
            rows.forEach { row ->
                val id = dao.insertQuoteIgnore(
                    BankFxQuote(
                        bankCode = BocOfficial.BANK_CODE,
                        baseCurrency = BocOfficial.BASE_CURRENCY,
                        foreignCurrency = row.currency,
                        rawRate = row.rawPer100,
                        quoteUnit = BocOfficial.QUOTE_UNIT,
                        normalizedRate = row.normalizedRate,
                        quoteType = FxQuoteType.BANK_SPOT_SELL,
                        source = "${BocOfficial.BANK_NAME}官方外汇牌价 · 现汇卖出价",
                        quotedAt = row.quotedAt,
                        fetchedAt = fetchedAt,
                        manual = false,
                    )
                )
                if (id > 0) inserted++
            }
        }
        return inserted
    }

    // ─────────────────────────── 购汇记录

    suspend fun recordPurchase(
        statement: CreditCardStatement, bank: String, foreign: String, cny: String,
        fee: String, discount: String, at: Long, notes: String
    ): Result<Long> = runCatching {
        val fa = decimal(foreign); val paid = decimal(cny)
        val feeValue = decimal(fee); val discountValue = decimal(discount)
        require(fa.signum() > 0 && paid.signum() >= 0 &&
            feeValue.signum() >= 0 && discountValue.signum() >= 0) { "金额格式不正确" }
        val rate = paid.add(discountValue).subtract(feeValue).divide(fa, 12, RoundingMode.HALF_UP)
        require(rate.signum() > 0) { "实际成交成本必须大于0" }
        database.withTransaction {
            val id = dao.insertPurchase(
                FxPurchaseRecord(
                    statementId = statement.id, bankCode = bank,
                    foreignCurrency = statement.currency,
                    foreignAmount = fa.toPlainString(), cnyPaid = paid.toPlainString(),
                    executedRate = rate.stripTrailingZeros().toPlainString(),
                    feeCny = feeValue.toPlainString(),
                    discountCny = discountValue.toPlainString(),
                    purchasedAt = at, notes = notes.trim()
                )
            )
            // 购汇记录是用户录入的成交价，丢了就真丢了
            dao.insertQuote(
                BankFxQuote(
                    bankCode = bank, foreignCurrency = statement.currency,
                    rawRate = rate.stripTrailingZeros().toPlainString(),
                    normalizedRate = rate.stripTrailingZeros().toPlainString(),
                    quoteType = FxQuoteType.ACTUAL_EXECUTED,
                    source = "用户实际成交", quotedAt = at,
                    fetchedAt = System.currentTimeMillis(), manual = true
                )
            )
            id
        }
    }

    /**
     * 标记购汇记录「已用于还款」。
     *
     * 同时会新增或冲销它名下的核销记录。
     */
    suspend fun markUsed(id: Long, used: Boolean): Result<Unit> = runCatching {
        database.withTransaction {
            val row = dao.purchase(id) ?: error("购汇记录不存在")
            require(row.reversalOfId == null) { "冲正记录不能核销" }
            if (used) {
                if (dao.activeAllocations(id).isEmpty()) {
                    dao.insertAllocation(
                        FxPurchaseAllocation(
                            purchaseId = id, statementId = row.statementId,
                            foreignAmount = row.foreignAmount,
                            appliedAt = System.currentTimeMillis()
                        )
                    )
                }
            } else {
                dao.reverseAllocations(id, System.currentTimeMillis())
            }
            dao.setUsed(id, used)
        }
    }

    /**
     * 冲正一条购汇记录：原记录**原样保留**，另写一条金额取负的冲正记录。
     *
     * 审计上远优于直接删除：钱的口径要能一路追回去。
     */
    suspend fun reversePurchase(id: Long, reason: String): Result<Long> = runCatching {
        database.withTransaction {
            val old = dao.purchase(id) ?: error("购汇记录不存在")
            require(old.reversalOfId == null) { "冲正记录不能再次冲正" }
            require(dao.purchases(old.statementId).none { it.reversalOfId == old.id }) {
                "该记录已经冲正"
            }
            val now = System.currentTimeMillis()
            dao.reverseAllocations(old.id, now)
            val newId = dao.insertPurchase(
                old.copy(
                    id = 0,
                    foreignAmount = decimal(old.foreignAmount).negate().toPlainString(),
                    cnyPaid = decimal(old.cnyPaid).negate().toPlainString(),
                    feeCny = decimal(old.feeCny).negate().toPlainString(),
                    discountCny = decimal(old.discountCny).negate().toPlainString(),
                    notes = "冲正 #${old.id}${reason.trim().takeIf { it.isNotEmpty() }
                        ?.let { "：$it" } ?: ""}",
                    usedForRepayment = false, reversalOfId = old.id,
                    purchasedAt = now, createdAt = now
                )
            )
            newId
        }
    }

    /**
     * 删除一条购汇记录（连同它名下尚未冲销的核销）。
     *
     * 走墓碑而不是物理删除——见 [FxRepaymentDao] 的说明。界面上仍然保留
     * 「冲正」，因为冲正能留住审计线索，删除不能。
     */
    suspend fun deletePurchase(id: Long): Result<Unit> = runCatching {
        database.withTransaction {
            dao.allocations(id).forEach { allocation ->
                writer.tombstone("fx_purchase_allocations", mapOf("id" to allocation.id))
            }
            writer.tombstone("fx_purchase_records", mapOf("id" to id))
            Unit
        }
    }
}
