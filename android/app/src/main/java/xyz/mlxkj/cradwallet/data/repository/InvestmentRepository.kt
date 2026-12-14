package xyz.mlxkj.cradwallet.data.repository

import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow
import xyz.mlxkj.cradwallet.data.dao.InvestmentDao
import xyz.mlxkj.cradwallet.data.database.AppDatabase
import xyz.mlxkj.cradwallet.data.database.EntityWriter
import xyz.mlxkj.cradwallet.data.entity.AccountPosition
import xyz.mlxkj.cradwallet.data.entity.FinancialAccount
import xyz.mlxkj.cradwallet.data.entity.Investment

/**
 * 投资/外部资产仓库。
 *
 * 与 [LoanRepository] 同构：刷新 `updatedAt`，删除走墓碑（见 [EntityWriter]），
 * 并且**同样要保证账户与头寸存在**——金额只有 `account_positions` 一个来源。
 */
class InvestmentRepository(
    private val investmentDao: InvestmentDao,
    private val database: AppDatabase,
    private val writer: EntityWriter,
) {

    private val accountDao get() = database.creditAccountDao()
    private val assetDao get() = database.assetDao()

    fun observeAll(): Flow<List<Investment>> = investmentDao.observeAll()

    fun observeActive(): Flow<List<Investment>> = investmentDao.observeActive()

    suspend fun getById(id: Long): Investment? = investmentDao.getById(id)

    /**
     * 新增 / 编辑一笔投资。
     *
     * 与 [LoanRepository.upsert] 同一个坑：只写本表的话，这笔投资在资产页里
     * **根本不出现**。本金要写成账户上的 `INVESTMENT_PRINCIPAL` 头寸。
     * 口径与 27→28 迁移一致（账户类型 INVESTMENT、名称「银行 · 备注」）。
     *
     * ## 编辑时必须保住原来的账户（2026-09-26 修）
     *
     * 编辑页的表单里**没有** `accountId`（它是数据层的东西，不该让用户填），
     * 所以保存时传进来的 `accountId` 恒为空。照空值交给 [syncAccount]，它会当成
     * 「这笔投资还没有账户」而**新建一个** —— **每保存一次就多一个账户**，
     * 旧账户连同它上面的本金头寸留在原地没人认领，资产页就把同一笔理财算两遍。
     *
     * 实测（用户真实库）：招商银行一笔 7705.74 的理财被保存过一次，招行就从
     * 存款 1233.88 + 理财 7705.74 = **8939.62** 涨成
     * 1233.88 + 7705.74 + 7706.46 = **16646.08**（用户报的「16646」）。
     *
     * 所以这里显式回填：**调用方没给就沿用库里那一条的**。与
     * [xyz.mlxkj.cradwallet.data.repository.CardRepository.update] 保住
     * `cards.accountId` 是同一条规则 —— 「编辑不改变归属」。
     */
    suspend fun upsert(investment: Investment): Long = database.withTransaction {
        val now = System.currentTimeMillis()
        val anchored = investment.copy(
            accountId = investment.accountId ?: ownedAccountId(investment.id),
            updatedAt = now,
        )
        val rowId = investmentDao.upsert(anchored)
        val savedId = if (investment.id == 0L) rowId else investment.id
        syncAccount(anchored.copy(id = savedId), now)
        savedId
    }

    /** 库里这一条挂在哪个账户上；新增（id = 0）或查不到时返回 null。 */
    private suspend fun ownedAccountId(id: Long): Long? =
        id.takeIf { it != 0L }?.let { investmentDao.getById(it)?.accountId }

    private suspend fun syncAccount(investment: Investment, now: Long) {
        val accountId = investment.accountId
            ?.takeIf { accountDao.accountById(it) != null }
            ?: accountDao.insertAccount(
                FinancialAccount(
                    institutionCode = investment.bankCode,
                    institutionName = investment.bankName,
                    name = if (investment.notes.isBlank()) {
                        "${investment.bankName} · 投资"
                    } else {
                        "${investment.bankName} · ${investment.notes}"
                    },
                    accountType = FinancialAccount.TYPE_INVESTMENT,
                    baseCurrency = investment.currency,
                    createdAt = now,
                    updatedAt = now,
                )
            ).also { newId ->
                investmentDao.upsert(investment.copy(accountId = newId, updatedAt = now))
            }

        assetDao.save(
            AccountPosition(
                accountId = accountId,
                positionType = AccountPosition.TYPE_INVESTMENT_PRINCIPAL,
                currency = investment.currency,
                amountMinor = investment.costMinor,
                confirmed = true,
                updatedAt = now,
            )
        )
    }

    /** 投资行、它的账户与本金头寸一起墓碑（理由同 [LoanRepository.deleteById]）。 */
    suspend fun deleteById(id: Long) = database.withTransaction {
        val now = System.currentTimeMillis()
        val investment = investmentDao.getById(id)
        writer.tombstone("investments", mapOf("id" to id))
        investment?.accountId?.let { accountId ->
            for (position in assetDao.getPositionsOfAccount(accountId)) {
                assetDao.save(position.copy(deletedAt = now, updatedAt = now))
            }
            writer.tombstone("financial_accounts", mapOf("id" to accountId))
        }
        Unit
    }
}
