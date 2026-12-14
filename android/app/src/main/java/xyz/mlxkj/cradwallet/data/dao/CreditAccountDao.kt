package xyz.mlxkj.cradwallet.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import xyz.mlxkj.cradwallet.data.entity.AccountPosition
import xyz.mlxkj.cradwallet.data.entity.BankRewardPoint
import xyz.mlxkj.cradwallet.data.entity.FinancialAccount

/**
 * **账户**相关的读写（DB 28 起的 `financial_accounts`）。
 *
 * 名字里的 `Credit` 是历史包袱：账户从 28 起不再只表示信用卡——存款、贷款、投资
 * 都是账户（用 `accountType` 区分）。改名要动 DI 与全部调用点，所以先只改语义与注释。
 *
 * 欠款读写留在这张 DAO 上，但**表已经换成 `account_positions`**——欠款就是账户下的
 * `DEBT` 头寸，和存款、贷款本金共用一张表，只是类型不同。
 */
@Dao
interface CreditAccountDao {

    // ---------------------------------------------------------------- 账户

    @Query("SELECT * FROM financial_accounts WHERE deletedAt IS NULL ORDER BY institutionName, id")
    fun observeAccounts(): Flow<List<FinancialAccount>>

    @Query("SELECT * FROM financial_accounts WHERE deletedAt IS NULL")
    suspend fun accountsOnce(): List<FinancialAccount>

    /** 一家银行可能有一行历史（DISABLED）+ 一行在用，按 id 倒序取最新的在前。 */
    @Query(
        "SELECT * FROM financial_accounts WHERE institutionCode = :bankCode " +
            "AND deletedAt IS NULL ORDER BY id DESC"
    )
    suspend fun accountsOfBank(bankCode: String): List<FinancialAccount>

    @Query("SELECT * FROM financial_accounts WHERE id = :id AND deletedAt IS NULL")
    suspend fun accountById(id: Long): FinancialAccount?

    /**
     * 批量取账户，供 [xyz.mlxkj.cradwallet.data.repository.CardRepository.attachAccounts]
     * 一次性挂到卡片上。**列表页不要逐卡查库。**
     */
    @Query("SELECT * FROM financial_accounts WHERE id IN (:ids) AND deletedAt IS NULL")
    suspend fun accountsByIds(ids: List<Long>): List<FinancialAccount>

    /** 某账户下的卡片 id（展示「这个账户被哪几张卡共用」）。 */
    @Query("SELECT id FROM cards WHERE accountId = :accountId AND deletedAt IS NULL ORDER BY id")
    suspend fun cardIdsOfAccount(accountId: Long): List<Long>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAccount(account: FinancialAccount): Long

    @Update
    suspend fun updateAccount(account: FinancialAccount)

    // ---------------------------------------------------------------- 欠款（= DEBT 头寸）

    @Query("SELECT * FROM account_positions WHERE deletedAt IS NULL AND positionType = 'DEBT'")
    suspend fun balancesOnce(): List<AccountPosition>

    @Query(
        "SELECT * FROM account_positions WHERE accountId = :accountId " +
            "AND deletedAt IS NULL AND positionType = 'DEBT' ORDER BY currency"
    )
    suspend fun balancesOf(accountId: Long): List<AccountPosition>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertBalance(balance: AccountPosition)

    // ---------------------------------------------------------------- 银行积分

    @Query("SELECT * FROM bank_reward_points WHERE deletedAt IS NULL ORDER BY bankName, id")
    fun observePoints(): Flow<List<BankRewardPoint>>

    @Query(
        "SELECT * FROM bank_reward_points WHERE bankCode = :bankCode " +
            "AND deletedAt IS NULL ORDER BY id"
    )
    suspend fun pointsOfBank(bankCode: String): List<BankRewardPoint>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertPoint(point: BankRewardPoint): Long

    @Update
    suspend fun updatePoint(point: BankRewardPoint)

    @Query("UPDATE bank_reward_points SET deletedAt = :at WHERE id = :id")
    suspend fun tombstonePoint(id: Long, at: Long)
}
