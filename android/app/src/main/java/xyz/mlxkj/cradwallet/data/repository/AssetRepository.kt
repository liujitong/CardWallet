package xyz.mlxkj.cradwallet.data.repository

import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow
import xyz.mlxkj.cradwallet.data.amount.Amount
import xyz.mlxkj.cradwallet.data.currency.CurrencyCatalog
import xyz.mlxkj.cradwallet.data.database.AppDatabase
import xyz.mlxkj.cradwallet.data.database.EntityWriter
import xyz.mlxkj.cradwallet.data.entity.AccountPosition
import xyz.mlxkj.cradwallet.data.entity.ActiveCurrencyPair
import xyz.mlxkj.cradwallet.data.entity.FinancialAccount
import java.math.BigDecimal
import javax.inject.Inject

/** 金额的修改方式：直接设置，或按增减调整。 */
enum class BalanceChange { SET, INCREASE, DECREASE }

enum class BalanceChangeOutcome {
    SAVED,

    /** 外币头寸余额归零（含把欠款还清），该头寸已自动移除。 */
    REMOVED_ZERO_BALANCE
}

/** `account_positions` 的表名。写墓碑要用字面量，集中在常量里免得写错。 */
private const val POSITIONS = "account_positions"

private fun positionKey(position: AccountPosition) = mapOf<String, Any>(
    "accountId" to position.accountId,
    "positionType" to position.positionType,
    "currency" to position.currency,
)

/**
 * 已确认的**零外币欠款**：账户本位币之外、`DEBT`、已确认、金额正好是 0。
 *
 * 这是「外币还清之后不该在库里留一条 0」的唯一判据（用户 2026-10-05 裁定）。
 * 注意边界：
 * * 本位币（账户 `baseCurrency`）的 0 **保留**——它表达「本位币已结清」；
 * * `NULL`（未知）**不算 0**，未确认的行也不算；
 * * 负余额（溢缴款）与非零金额都不满足；
 * * 只认 `DEBT`，存款 / 贷款本金 / 投资头寸一概不受影响。
 *
 * 放在文件顶层是为了让 `CreditAccountRepository` 与 `CreditCardStatementRepository`
 * 复用同一份判据——每个调用点各写一遍，迟早会有一条漏掉币种或漏掉 `confirmed`。
 */
internal fun isSettledForeignDebt(position: AccountPosition, account: FinancialAccount?): Boolean =
    position.positionType == AccountPosition.TYPE_DEBT &&
        position.confirmed &&
        position.amountMinor == 0L &&
        account != null &&
        !CurrencyCatalog.normalize(position.currency)
            .equals(CurrencyCatalog.normalize(account.baseCurrency), ignoreCase = true)

/**
 * 按「设置 / 增减」算出新金额。
 *
 * **存款不能为负**（借记卡余额、活期），欠款则允许为负（多还了就是负数余额）——
 * 所以判断依据是 `positionType`，不再看卡片类型。
 */
fun changedBalance(position: AccountPosition, input: String, mode: BalanceChange): Long {
    val value = input.trim().toBigDecimalOrNull() ?: throw IllegalArgumentException("请输入有效金额")
    val result = if (mode == BalanceChange.SET) value else {
        require(position.confirmed && position.amountMinor != null) {
            "请先设置并确认当前金额，再使用增减方式"
        }
        require(value > BigDecimal.ZERO) { "增减金额必须大于 0" }
        val current = Amount.toMajor(position.amountMinor!!, position.currency)
        if (mode == BalanceChange.INCREASE) current + value else current - value
    }
    require(position.positionType != AccountPosition.TYPE_DEPOSIT || result >= BigDecimal.ZERO) {
        "支出不能超过当前余额，存款不能为负数"
    }
    return Amount.fromMajor(result, position.currency)
}

/**
 * 账户头寸的读写（DB 28 起）。
 *
 * 6.0.0 之前这一层**以卡为键**（`asset_accounts.cardId`）：卡上既存卡号又存余额，
 * 同一笔钱在「卡」与「统一账户」两处各有一份，资产页必须把它们合起来看。
 * 现在金额只挂在账户上，这里读写 `account_positions(accountId, positionType, currency)`。
 */
class AssetRepository @Inject constructor(
    private val database: AppDatabase,
    private val writer: EntityWriter
) {
    private val dao get() = database.assetDao()

    fun observeAll() = dao.observeAll()

    /** 需要维护汇率的外币头寸（已确认且不为 0）。 */
    fun observeActivePairs(): Flow<List<ActiveCurrencyPair>> =
        database.assetDao().observeActivePairs()

    suspend fun activePairs(): List<ActiveCurrencyPair> = database.assetDao().activePairs()

    /**
     * 修改某个头寸的金额。
     *
     * 用**乐观并发**校验：过期页面与重复重试都不能覆盖或重复应用一笔增减。
     * 校验刻意**不接受「库里没有这一行」当成放行**：已确认的零外币欠款会被
     * [writePosition] 物理删除，如果这里把 `current == null` 一律当成
     * 「还没建、可以写」，一个握着旧快照的页面（那一行是「已确认 ¥0」）
     * 就能凭空把它写回来。只有**占位行**（未确认且金额未知，说明这条本来就还没建）
     * 才允许在库里没有对应行时写入。
     */
    suspend fun changeBalance(
        expected: AccountPosition,
        input: String,
        mode: BalanceChange
    ): BalanceChangeOutcome = database.withTransaction {
        val current = dao.getOnce(expected.accountId, expected.positionType, expected.currency)
        check(current == expected || (current == null && expected.isPlaceholder())) {
            "金额已在其他页面更新，请关闭弹窗后重新打开"
        }
        val source = current ?: expected
        val number = changedBalance(source, input, mode)
        val account = database.creditAccountDao().accountById(expected.accountId)
        if (current == null) {
            check(account != null) { "账户已删除，请刷新后重试" }
            // 外币头寸允许与账户本位币不同，但币种代码必须是合法的 ISO 4217 形态
            check(CurrencyCatalog.isCodeShaped(expected.currency)) {
                "请选择有效的 ISO 4217 币种代码"
            }
        }
        val foreign = account != null &&
            !CurrencyCatalog.normalize(expected.currency)
                .equals(CurrencyCatalog.normalize(account.baseCurrency), ignoreCase = true)
        if (number == 0L && foreign && source.positionType != AccountPosition.TYPE_DEBT) {
            // 归零的**外币存款**头寸走墓碑：读路径一律过滤 `deletedAt IS NULL`，
            // 语义与删除一致，但保留了「这里曾经有一个头寸」。
            // 外币**欠款**归零不走这条路，交给 writePosition 按用户裁定物理移除。
            writer.tombstone(POSITIONS, positionKey(expected))
            return@withTransaction BalanceChangeOutcome.REMOVED_ZERO_BALANCE
        }
        val removed = writePosition(
            accountId = source.accountId,
            positionType = source.positionType,
            currency = source.currency,
            amountMinor = number,
            confirmed = true,
            label = source.label,
            updatedAt = maxOf(System.currentTimeMillis(), source.updatedAt + 1),
        ) == null
        if (removed) BalanceChangeOutcome.REMOVED_ZERO_BALANCE else BalanceChangeOutcome.SAVED
    }

    /** 「还没建出来的那一条」：未确认 + 金额未知。见 [changeBalance] 的并发说明。 */
    private fun AccountPosition.isPlaceholder(): Boolean = !confirmed && amountMinor == null

    /**
     * **当前头寸的唯一落库规则**（金额唯一来源 `account_positions`）。
     *
     * 手工设置欠款、增减、还款结清、撤销还款、截图更新与共享迁移全部走这里，
     * 规则只写一份；UI 不再各自实现。唯一带条件的一步是
     * [isSettledForeignDebt]：满足就把**当前行物理删除**（返回 `null`），
     * 其余情况原样写入/更新并返回写入的那一行。
     *
     * @return 写入的头寸；被按「已结清零外币欠款」移除时返回 `null`
     */
    suspend fun writePosition(
        accountId: Long,
        positionType: String,
        currency: String,
        amountMinor: Long?,
        confirmed: Boolean,
        label: String = "",
        updatedAt: Long = System.currentTimeMillis(),
    ): AccountPosition? = database.withTransaction {
        val code = CurrencyCatalog.normalize(currency)
        val account = database.creditAccountDao().accountById(accountId)
            ?: throw IllegalStateException("账户已删除，请刷新后重试")
        val existing = dao.getOnce(accountId, positionType, code)
        val next = AccountPosition(
            accountId = accountId,
            positionType = positionType,
            currency = code,
            amountMinor = amountMinor,
            confirmed = confirmed,
            label = label.ifBlank { existing?.label ?: "" },
            // 时间戳单调递增：并发/重试不能被旧值覆盖（与 changeBalance 一致）。
            updatedAt = maxOf(updatedAt, (existing?.updatedAt ?: 0L) + 1),
        )
        if (isSettledForeignDebt(next, account)) {
            dao.deletePosition(accountId, positionType, code)
            null
        } else {
            dao.save(next)
            // 主键上可能躺着一条墓碑（用户删掉这个币种后又被写回）：复活它，
            // `@Upsert` 不保证把 `deletedAt` 置回 NULL。
            dao.revivePosition(accountId, positionType, code, next.updatedAt)
            next
        }
    }

    /**
     * 给某个**账户**加一个币种头寸。
     *
     * 入口键是账户而不是卡片：卡只是访问账户的工具，不持有金额。
     * 头寸类型按账户性质定——有欠款性质的账户加 `DEBT`，其余加 `DEPOSIT`。
     */
    suspend fun addCurrencyPosition(accountId: Long, currency: String): AccountPosition {
        val code = CurrencyCatalog.normalize(currency)
        require(CurrencyCatalog.isCodeShaped(code)) {
            "请输入三位字母的 ISO 4217 币种代码，如 USD、JPY、HKD"
        }
        return database.withTransaction {
            val account = database.creditAccountDao().accountById(accountId)
                ?: throw IllegalStateException("账户已删除，无法新增币种头寸")
            val type = if (account.carriesDebt) AccountPosition.TYPE_DEBT
            else AccountPosition.TYPE_DEPOSIT
            val existing = dao.getPositionsOfAccount(accountId)
            check(existing.none { it.currency == code && it.positionType == type }) {
                "这个账户已经有 ${CurrencyCatalog.label(code)} 了"
            }
            // 主键 (accountId, positionType, currency) 上可能躺着一条**已删除的墓碑**：
            // 用户删掉这个币种后又要加回来，语义是「复活它」而不是「插一条新的」——
            // 主键不允许两行，硬插会报 UNIQUE constraint failed。
            // 墓碑上可能躺着同一主键的旧行，`@Upsert` 不会把 deletedAt 置回 NULL，
            // 所以写完立刻显式复活它。
            val created = pendingPosition(account, type, code, System.currentTimeMillis())
            dao.save(created)
            dao.revivePosition(accountId, type, code, System.currentTimeMillis())
            created
        }
    }

    /** 移除一个外币头寸（账户本位币那条不允许，仓库层拒绝）。 */
    suspend fun removeCurrencyPosition(position: AccountPosition, baseCurrency: String) {
        database.withTransaction {
            check(
                CurrencyCatalog.normalize(position.currency) !=
                    CurrencyCatalog.normalize(baseCurrency)
            ) { "本位币头寸不能移除，如需清空请使用「修改金额」" }
            val current = dao.getOnce(position.accountId, position.positionType, position.currency)
                ?: return@withTransaction
            check(current == position) { "账户已在其他页面变更，请刷新后重试" }
            writer.tombstone(POSITIONS, positionKey(position))
        }
    }
}

/**
 * 一条「金额未知」的头寸：`amount = null` 表示未知，**绝不等于 0**；
 * `confirmed = false` 让它不进入确定汇总。
 */
private fun pendingPosition(
    account: FinancialAccount,
    positionType: String,
    currency: String,
    now: Long,
) = AccountPosition(
    accountId = account.id,
    positionType = positionType,
    currency = currency,
    amountMinor = null,
    confirmed = false,
    label = "",
    updatedAt = now,
)
