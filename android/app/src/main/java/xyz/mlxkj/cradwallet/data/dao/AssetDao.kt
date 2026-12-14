package xyz.mlxkj.cradwallet.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow
import xyz.mlxkj.cradwallet.data.entity.AccountPosition
import xyz.mlxkj.cradwallet.data.entity.ActiveCurrencyPair

/**
 * **账户头寸**的读写（DB 28 起）。
 *
 * 6.0.0 之前金额存在 `asset_accounts` 上，而那张表**以卡为键**——同一笔钱要按
 * 卡号去找，于是资产页必须「先按卡汇总、再把统一账户欠款 merge 回来」。
 * 现在一张 `account_positions` 以 `(accountId, positionType, currency)` 为键，
 * 谁的钱、什么类型的钱、哪个币种，一次说清。
 */
@Dao
interface AssetDao {

    // 主键是 `(accountId, positionType, currency)`，排序要把三者都带上，
    // 否则同一账户下多种头寸的展开顺序不稳定。
    @Query(
        "SELECT * FROM account_positions WHERE deletedAt IS NULL " +
            "ORDER BY accountId, positionType, currency"
    )
    fun observeAll(): Flow<List<AccountPosition>>

    @Query(
        "SELECT * FROM account_positions WHERE deletedAt IS NULL " +
            "ORDER BY accountId, positionType, currency"
    )
    suspend fun getAllOnce(): List<AccountPosition>

    @Query(
        "SELECT * FROM account_positions WHERE accountId = :accountId " +
            "AND positionType = :positionType AND currency = :currency AND deletedAt IS NULL LIMIT 1"
    )
    suspend fun getOnce(accountId: Long, positionType: String, currency: String): AccountPosition?

    /** 某个账户的全部头寸（欠款、存款、贷款本金都在这里）。 */
    @Query(
        "SELECT * FROM account_positions WHERE accountId = :accountId " +
            "AND deletedAt IS NULL ORDER BY positionType, currency"
    )
    suspend fun getPositionsOfAccount(accountId: Long): List<AccountPosition>

    @Upsert
    suspend fun save(account: AccountPosition): Unit

    /**
     * **物理删除**一条头寸。
     *
     * 只给「已确认的零外币欠款」用（规则见 `AssetRepository.writePosition`）：
     * 用户 2026-10-05 明确裁定「还清了的外币欠款不该在库里留一条 0」，
     * 交付库也是这么生成的。除此之外的删除一律走墓碑。
     */
    @Query(
        "DELETE FROM account_positions WHERE accountId = :accountId " +
            "AND positionType = :positionType AND currency = :currency"
    )
    suspend fun deletePosition(accountId: Long, positionType: String, currency: String): Int

    /**
     * 把墓碑行复活（`@Upsert` 不会把 `deletedAt` 置回 NULL）。
     *
     * 用户删掉某个币种的头寸之后又加回来，语义是「复活它」而不是「插一条新的」——
     * 主键上不允许两行，硬插会报 UNIQUE constraint failed。
     */
    @Query(
        "UPDATE account_positions SET deletedAt = NULL, updatedAt = :now " +
            "WHERE accountId = :accountId AND positionType = :positionType AND currency = :currency"
    )
    suspend fun revivePosition(accountId: Long, positionType: String, currency: String, now: Long)

    // ─── 需要实时汇率的币种对（1.3 起从 FxRateDao 迁到这里） ───

    /**
     * 需要折算的币种对：**已确认且金额不为 0** 的外币头寸 → 其**账户**的本位币。
     *
     * 本位币从账户取而不是从卡片取（DB 28 起）：头寸挂在账户上，没有卡的账户
     * （贷款、投资）也有需要折算的外币头寸。
     *
     * 三个条件缺一不可：
     * - `confirmed = 1`：待配置账户没有真实欠款，拉汇率没有意义；
     * - `amountMinor != 0`：余额归零的账户会被自动移除，即使残留也不再浪费额度；
     * - 账户必须存在：账户已删的孤儿头寸没有本位币可用，无从折算。
     *
     * 这两条查询原在 `FxRateDao`。1.3 起汇率不再落库，`FxRateDao` 连同两张缓存表
     * 一起删除，而「哪些币种需要汇率」这件事与头寸同源，就搬到了本接口——
     * 它本来就是一条 join 头寸与账户的 SQL，跟汇率缓存没有关系。
     *
     * `account_positions` 或 `financial_accounts` 任一变化都会让 Flow 重新发射。
     */
    @Query(
        """SELECT p.currency AS currency, a.baseCurrency AS baseCurrency
        FROM account_positions p INNER JOIN financial_accounts a ON a.id = p.accountId
        WHERE p.deletedAt IS NULL AND a.deletedAt IS NULL
          AND p.confirmed = 1 AND p.amountMinor IS NOT NULL AND p.amountMinor != 0
        GROUP BY p.currency, a.baseCurrency"""
    )
    fun observeActivePairs(): Flow<List<ActiveCurrencyPair>>

    @Query(
        """SELECT p.currency AS currency, a.baseCurrency AS baseCurrency
        FROM account_positions p INNER JOIN financial_accounts a ON a.id = p.accountId
        WHERE p.deletedAt IS NULL AND a.deletedAt IS NULL
          AND p.confirmed = 1 AND p.amountMinor IS NOT NULL AND p.amountMinor != 0
        GROUP BY p.currency, a.baseCurrency"""
    )
    suspend fun activePairs(): List<ActiveCurrencyPair>
}
