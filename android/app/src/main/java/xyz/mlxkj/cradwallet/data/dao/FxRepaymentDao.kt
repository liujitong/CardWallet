package xyz.mlxkj.cradwallet.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow
import xyz.mlxkj.cradwallet.data.entity.*

/**
 * 购汇 / 还款档案。
 *
 * 3.2.4 起 `repayment_fx_profiles`、`fx_purchase_records`、
 * `fx_purchase_allocations`、`fx_alert_rules` 四张表纳入增量同步（21→22 迁移
 * 加列）。因此：
 *
 * * **读查询一律过滤 `deletedAt IS NULL`**——不过滤的话，用户「删掉」的购汇
 *   记录还会出现在界面上；
 * * **不再物理删除**。删除由 [xyz.mlxkj.cradwallet.data.repository.FxRepaymentRepository]
 *   用墓碑实现，否则「这条被删了」同步不到第二台设备。
 *
 * `bank_fx_quotes`（行情缓存）不在同步协议内：它是可重建的派生数据，按
 * 「银行 + 币种 + 报价时间」收敛，两端各自抓取即可。
 */
@Dao
interface FxRepaymentDao {
    @Query("SELECT * FROM repayment_fx_profiles WHERE deletedAt IS NULL")
    fun observeProfiles(): Flow<List<RepaymentFxProfile>>

    @Query("SELECT * FROM repayment_fx_profiles WHERE cardId=:cardId LIMIT 1")
    suspend fun profile(cardId: Long): RepaymentFxProfile?

    @Upsert suspend fun saveProfile(profile: RepaymentFxProfile)

    @Query("SELECT * FROM bank_fx_quotes ORDER BY quotedAt DESC")
    fun observeQuotes(): Flow<List<BankFxQuote>>

    @Query("SELECT * FROM bank_fx_quotes WHERE bankCode=:bank AND baseCurrency=:base AND foreignCurrency=:foreign AND quotedAt BETWEEN :from AND :to ORDER BY quotedAt")
    suspend fun quoteRange(bank: String, base: String, foreign: String, from: Long, to: Long): List<BankFxQuote>

    @Insert suspend fun insertQuote(quote: BankFxQuote): Long

    /** 官方牌价按「银行 + 币种 + 报价时间」唯一，重复抓取直接忽略，不覆盖已有历史。 */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertQuoteIgnore(quote: BankFxQuote): Long

    /** 某家银行某币种最新一条现汇卖出价。 */
    @Query(
        """SELECT * FROM bank_fx_quotes WHERE bankCode=:bank AND baseCurrency='CNY' AND foreignCurrency=:foreign
           AND quoteType='BANK_SPOT_SELL' ORDER BY quotedAt DESC LIMIT 1"""
    )
    suspend fun latestSell(bank: String, foreign: String): BankFxQuote?

    /** 最新一条**官方抓取**的现汇卖出价（manual=0），不区分银行。 */
    @Query(
        """SELECT * FROM bank_fx_quotes WHERE baseCurrency='CNY' AND foreignCurrency=:foreign
           AND quoteType='BANK_SPOT_SELL' AND manual=0 ORDER BY quotedAt DESC LIMIT 1"""
    )
    suspend fun latestOfficialSell(foreign: String): BankFxQuote?

    /** 官方牌价最近一次更新时间，用于界面显示「数据时间」与待办推导。 */
    @Query("SELECT MAX(quotedAt) FROM bank_fx_quotes WHERE quoteType='BANK_SPOT_SELL' AND manual=0")
    fun observeLatestOfficialAt(): Flow<Long?>

    @Query("SELECT MAX(quotedAt) FROM bank_fx_quotes WHERE quoteType='BANK_SPOT_SELL' AND manual=0")
    suspend fun latestOfficialAtOnce(): Long?

    @Query("SELECT * FROM fx_purchase_records WHERE deletedAt IS NULL ORDER BY purchasedAt DESC, id DESC")
    fun observePurchases(): Flow<List<FxPurchaseRecord>>

    @Query("SELECT * FROM fx_purchase_records WHERE statementId=:statementId AND deletedAt IS NULL ORDER BY purchasedAt, id")
    suspend fun purchases(statementId: Long): List<FxPurchaseRecord>

    /** 含墓碑行：写路径要用它判断该更新还是该插入。 */
    @Query("SELECT * FROM fx_purchase_records WHERE id=:id LIMIT 1")
    suspend fun purchase(id: Long): FxPurchaseRecord?

    @Insert suspend fun insertPurchase(record: FxPurchaseRecord): Long

    @Upsert suspend fun upsertPurchase(record: FxPurchaseRecord)

    /** 把一条已墓碑化的购汇记录复活（`@Upsert` 不会清 `deletedAt`）。 */
    @Query("UPDATE fx_purchase_records SET deletedAt=NULL WHERE id=:id")
    suspend fun revivePurchase(id: Long)

    @Query("UPDATE fx_purchase_records SET usedForRepayment=:used WHERE id=:id AND reversalOfId IS NULL")
    suspend fun setUsed(id: Long, used: Boolean)

    @Query("SELECT * FROM fx_purchase_allocations WHERE purchaseId=:purchaseId AND reversedAt IS NULL AND deletedAt IS NULL")
    suspend fun activeAllocations(purchaseId: Long): List<FxPurchaseAllocation>

    @Insert suspend fun insertAllocation(allocation: FxPurchaseAllocation): Long

    @Query("SELECT * FROM fx_purchase_allocations WHERE purchaseId=:purchaseId AND deletedAt IS NULL")
    suspend fun allocations(purchaseId: Long): List<FxPurchaseAllocation>

    @Query("SELECT * FROM fx_purchase_allocations WHERE statementId=:statementId AND deletedAt IS NULL")
    suspend fun allocationsForStatement(statementId: Long): List<FxPurchaseAllocation>

    @Query("UPDATE fx_purchase_allocations SET reversedAt=:at WHERE purchaseId=:purchaseId AND reversedAt IS NULL")
    suspend fun reverseAllocations(purchaseId: Long, at: Long)

    @Query("SELECT * FROM fx_alert_rules WHERE deletedAt IS NULL")
    fun observeAlertRules(): Flow<List<FxAlertRule>>

    /** 含墓碑行：写路径用它判断该更新还是该插入。 */
    @Query("SELECT * FROM fx_alert_rules WHERE statementId=:statementId AND ruleType=:ruleType LIMIT 1")
    suspend fun alertRule(statementId: Long, ruleType: String): FxAlertRule?

    @Upsert suspend fun upsertAlertRule(rule: FxAlertRule)

    @Query("UPDATE fx_alert_rules SET deletedAt=NULL WHERE id=:id")
    suspend fun reviveAlertRule(id: Long)

    @Query("SELECT * FROM fx_alert_rules WHERE deletedAt IS NULL")
    suspend fun alertRulesOnce(): List<FxAlertRule>

    @Query("SELECT * FROM fx_alert_rules WHERE statementId=:statementId AND deletedAt IS NULL")
    suspend fun alertRulesForStatement(statementId: Long): List<FxAlertRule>

    @Query("UPDATE fx_alert_rules SET lastNotifiedDate=:date, updatedAt=:at WHERE id=:id")
    suspend fun markNotified(id: Long, date: String, at: Long)

    @Query("SELECT * FROM repayment_fx_profiles WHERE deletedAt IS NULL")
    suspend fun profilesOnce(): List<RepaymentFxProfile>

    @Query("SELECT * FROM bank_fx_quotes")
    suspend fun quotesOnce(): List<BankFxQuote>

    @Query("SELECT * FROM fx_purchase_records WHERE deletedAt IS NULL")
    suspend fun purchasesOnce(): List<FxPurchaseRecord>
}
