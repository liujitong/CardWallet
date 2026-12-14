package xyz.mlxkj.cradwallet.data.repository

import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow
import xyz.mlxkj.cradwallet.data.dao.LoanDao
import xyz.mlxkj.cradwallet.data.database.AppDatabase
import xyz.mlxkj.cradwallet.data.database.EntityWriter
import xyz.mlxkj.cradwallet.data.entity.AccountPosition
import xyz.mlxkj.cradwallet.data.entity.FinancialAccount
import xyz.mlxkj.cradwallet.data.entity.Loan

/**
 * 贷款（大负债）仓库。
 *
 * 不做汇总、不做折算——这些都放在资产页与 ViewModel 层。
 * 删除走墓碑而不是物理删除，见 [EntityWriter]。
 */
class LoanRepository(
    private val loanDao: LoanDao,
    private val database: AppDatabase,
    private val writer: EntityWriter,
) {

    // DAO 一律从 database 取（与 CreditAccountRepository / AssetRepository 一致）：
    // 这两个 DAO 没有 @Provides，注入进来 Dagger 会直接报 MissingBinding。
    private val accountDao get() = database.creditAccountDao()
    private val assetDao get() = database.assetDao()

    fun observeAll(): Flow<List<Loan>> = loanDao.observeAll()

    fun observeActive(): Flow<List<Loan>> = loanDao.observeActive()

    suspend fun getById(id: Long): Loan? = loanDao.getById(id)

    /**
     * 新增 / 编辑一笔贷款。
     *
     * ⚠️ **金额只有 `account_positions` 一个来源**。`loans` 表从 DB 28 起只留业务条款
     * （期限、用途、备注），本金是账户上的 `LOAN_PRINCIPAL` 头寸。这里必须把账户与头寸
     * 一起写出来——只写本表的话，这笔贷款在资产页与负债里**根本不出现**
     * （6.0.0-8 用户实测：「新增个贷款，你会发现贷款不计算在负债之内」）。
     *
     * 口径与 27→28 迁移保持一致（那是历史上唯一一处建这两类账户的地方）：
     * 账户类型 LOAN、名称「银行 · 用途」、头寸 `confirmed = true`。
     *
     * ## 编辑时必须保住原来的账户（2026-09-26 修）
     *
     * 与 [InvestmentRepository.upsert] 同一个坑：编辑页表单里没有 `accountId`，
     * 传进来恒为空；照空值交给 [syncAccount] 会**每保存一次就新建一个账户**，
     * 旧账户与它的本金头寸留在原地没人认领，负债就按账户数**翻倍**。
     * 调用方没给就沿用库里那一条的 —— 「编辑不改变归属」。
     */
    suspend fun upsert(loan: Loan): Long = database.withTransaction {
        val now = System.currentTimeMillis()
        val anchored = loan.copy(
            accountId = loan.accountId ?: ownedAccountId(loan.id),
            updatedAt = now,
        )
        val rowId = loanDao.upsert(anchored)
        val savedId = if (loan.id == 0L) rowId else loan.id
        syncAccount(anchored.copy(id = savedId), now)
        savedId
    }

    /** 库里这一条挂在哪个账户上；新增（id = 0）或查不到时返回 null。 */
    private suspend fun ownedAccountId(id: Long): Long? =
        id.takeIf { it != 0L }?.let { loanDao.getById(it)?.accountId }

    /** 保证这笔贷款有账户、且账户上有本金头寸。 */
    private suspend fun syncAccount(loan: Loan, now: Long) {
        val accountId = loan.accountId
            ?.takeIf { accountDao.accountById(it) != null }
            ?: accountDao.insertAccount(
                FinancialAccount(
                    institutionCode = loan.bankCode,
                    institutionName = loan.bankName,
                    name = listOf(loan.bankName, loan.purpose)
                        .filter { it.isNotBlank() }
                        .joinToString(" · "),
                    accountType = FinancialAccount.TYPE_LOAN,
                    baseCurrency = loan.currency,
                    createdAt = now,
                    updatedAt = now,
                )
            ).also { newId ->
                // 外键是唯一真相，建完账户立刻回写到贷款上。
                loanDao.upsert(loan.copy(accountId = newId, updatedAt = now))
            }

        assetDao.save(
            AccountPosition(
                accountId = accountId,
                positionType = AccountPosition.TYPE_LOAN_PRINCIPAL,
                currency = loan.currency,
                amountMinor = loan.originalPrincipalMinor,
                confirmed = true,
                updatedAt = now,
            )
        )
    }

    /**
     * 删除一笔贷款。
     *
     * 贷款行、它的账户与本金头寸**一起墓碑**。只墓碑贷款行的话，账户上那份本金还在
     * 负债里露着——用户删了贷款却发现负债没少，比不显示还糟。
     */
    suspend fun deleteById(id: Long) = database.withTransaction {
        val now = System.currentTimeMillis()
        val loan = loanDao.getById(id)
        writer.tombstone("loans", mapOf("id" to id))
        loan?.accountId?.let { accountId ->
            for (position in assetDao.getPositionsOfAccount(accountId)) {
                assetDao.save(position.copy(deletedAt = now, updatedAt = now))
            }
            writer.tombstone("financial_accounts", mapOf("id" to accountId))
        }
        Unit
    }
}
