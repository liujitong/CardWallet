package xyz.mlxkj.cradwallet.data.repository

import xyz.mlxkj.cradwallet.data.amount.Amount
import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import xyz.mlxkj.cradwallet.data.creditaccount.MigrationConflict
import xyz.mlxkj.cradwallet.data.creditaccount.UnifiedAccountPlanner
import xyz.mlxkj.cradwallet.data.creditaccount.UnifiedAccountPlanner.planBillingDates
import xyz.mlxkj.cradwallet.data.creditaccount.UnifiedAccountPlanner.planCurrentDebts
import xyz.mlxkj.cradwallet.data.creditaccount.UnifiedAccountPlanner.planPaymentMoves
import xyz.mlxkj.cradwallet.data.creditaccount.UnifiedAccountPlanner.planStatementMerge
import xyz.mlxkj.cradwallet.data.currency.CurrencyCatalog
import xyz.mlxkj.cradwallet.data.database.AppDatabase
import xyz.mlxkj.cradwallet.data.database.EntityWriter
import xyz.mlxkj.cradwallet.data.entity.Bank
import xyz.mlxkj.cradwallet.data.entity.BankCreditLimit
import xyz.mlxkj.cradwallet.data.entity.BankRewardPoint
import xyz.mlxkj.cradwallet.data.entity.Card
import xyz.mlxkj.cradwallet.data.entity.CardType
import xyz.mlxkj.cradwallet.data.entity.FinancialAccount
import xyz.mlxkj.cradwallet.data.entity.CreditCardStatement
import xyz.mlxkj.cradwallet.data.entity.AccountPosition
import xyz.mlxkj.cradwallet.data.entity.CardFace
import javax.inject.Inject
import javax.inject.Singleton

/** 成员卡所属的统一账户（卡包页显示归属用）。 */
data class UnifiedCardInfo(
    val accountId: Long,
    val accountName: String,
    val bankName: String,
)

/** 统一账户在提醒侧的摘要：账户名与统一的账单日/还款日。 */
data class UnifiedBillingBank(
    val accountId: Long,
    val accountName: String,
    val billingDay: Int?,
    val repaymentDay: Int?,
)

/** 开启统一模式前给用户的预览：算好的金额 + 需要用户拍板的冲突。 */
data class EnablePreview(
    val bank: Bank,
    /** 会加入的信用卡（当前有效 + 已注销）。 */
    val joiningCards: List<Card>,
    /** 会一并纳入的套卡组（只用于展示：统一模式下套卡不参与账务计算）。 */
    val sharedGroups: List<String>,
    val debts: List<UnifiedAccountPlanner.CurrencyDebt>,
    val statements: List<UnifiedAccountPlanner.MergedStatementDraft>,
    val billingDay: Int?,
    val repaymentDay: Int?,
    val conflicts: List<MigrationConflict>,
    /** 该行现有银行级共享额度（原值搬运，不按卡数累加）。 */
    val creditLimits: List<BankCreditLimit>,
    /** 会复用的历史账户 id；null 表示新建。 */
    val reuseAccountId: Long?,
)

/**
 * [CreditAccountRepository.shareAccountWith] 的结果。
 *
 * @param movedPositions 从本卡账户**搬过去**的头寸条数
 * @param archivedPositions 因目标账户已有同位置金额而**归档**（墓碑）的条数——
 *   这些值界面上不再显示，但仍留在库里可追溯
 * @param alreadyShared 两张卡本来就在同一个账户上，本次什么都没做
 */
data class ShareAccountResult(
    val targetAccountId: Long,
    val targetAccountName: String,
    val movedPositions: Int,
    val archivedPositions: Int,
    val alreadyShared: Boolean,
)

/**
 * 可共享账户的候选卡。
 *
 * 卡名与卡组织都在**卡面**上（`card_faces`），界面层自己是查不到的，
 * 所以由仓储一次查齐、组装好直接可用的展示字段。
 */
data class ShareCandidate(
    val cardId: Long,
    /** 卡名（卡面上的），为空时退回机构名。 */
    val title: String,
    /** 「尾号 1234 · MASTERCARD」这类副标题。 */
    val subtitle: String,
)

/** 用户确认后的最终决定（预览允许改金额、补日期、改账户名）。 */
data class EnableDecisions(
    /** 币种 → 最终当前欠款（null = 待配置）。 */
    val debts: Map<String, Double?> = emptyMap(),
    val billingDay: Int? = null,
    val repaymentDay: Int? = null,
    val accountName: String? = null,
)

/** Closing is deliberately two-step: the user chooses where every balance goes. */
data class DisablePreview(
    val account: FinancialAccount,
    val members: List<Card>,
    val debts: List<AccountPosition>,
)

data class DisableDecision(val cardId: Long, val amount: Double?)
data class DisableDecisions(val debts: Map<String, DisableDecision>)

/**
 * 「账户管理」页上的一个账户：**银行级统一账户**、**多张卡共用的账户**，
 * 以及**还没放卡的信用卡账户**（那是「把卡放回去」的落点）。
 *
 * 2026-10-05 改：此前这里刻意排除了银行级统一账户（理由是「那边由银行管理页的
 * 开关负责」）。结果招商银行明明是统一账户行，账户管理里却**根本找不到它**——
 * 用户要的「看得见、进得去、成员与欠款一眼看全」直接落空。现在统一账户也进来，
 * 只是它的**成员不在这里逐张移出**（那会与统一结算规则打架），改由模式开关管理。
 *
 * 反过来，**不再是统一模式的银行不该留着银行级统一账户**：那种空壳由
 * [legacyUnifiedAccountIds] 识别并从列表里排除（库里也由转换工具清掉）。
 */
data class SharedAccountSummary(
    val accountId: Long,
    val accountName: String,
    /** 机构展示名（账户上没存就退回机构代码）。 */
    val institution: String,
    val billingDay: Int?,
    val repaymentDay: Int?,
    /**
     * 当前挂在账户上的**在用**卡。
     *
     * 可能是**空列表**——账户管理页现在也会列出「还没放卡的信用卡账户」，
     * 它们正是「把卡放回去」的落点，见 [sharedAccounts]。
     *
     * 已注销（`lifecycleStatus = CLOSED`）的卡**不在**这里：它们不再属于任何
     * 账务关系，也不该在这里被移出 / 加入。数量见 [closedCardCount]。
     */
    val cards: List<ManagedCard>,
    /** 账户上的当前欠款（按币种，可能不止一条）。 */
    val debts: List<AccountPosition>,
    /** 该行启用了银行级统一结算。成员不在这里逐张移出，走银行管理的模式开关。 */
    val bankUnified: Boolean = false,
    /**
     * 挂在账户上、但**已注销**的卡数。
     *
     * 只用于把「还没有卡」和「卡都注销了」区分开——两种情况下 [cards] 都是空，
     * 但前者是「把卡放回去」的落点，后者是历史遗留。它们都不出现在成员列表里。
     */
    val closedCardCount: Int = 0,
)

/**
 * **遗留的银行级统一账户**：银行已经不是统一模式，但这个账户仍是「以银行命名的
 * 统一结算主体」（`XX个人消费账户`）且**一张卡都没有**。
 *
 * 判据刻意建立在**账户类别 + 来源**上，而不是「零卡数」：
 * * 只认 `CREDIT`——存款 / 贷款 / 投资账户另有用途；
 * * 必须是 [FinancialAccount.defaultName] 那种「银行级统一账户」命名——
 *   单卡自有账户（`XX信用卡账户`、`XX · 卡名`）即使被搬空，也仍是合法的
 *   「把卡放回去」的落点，不能当遗留；
 * * 必须**确实没有成员卡**——合法的卡片共享账户有名下多张卡，不动；
 * * 银行必须**不是**统一模式——统一模式下它就是正常的统一账户主体。
 *
 * 用户 2026-10-05 裁定：未开启银行级统一结算的银行不保留这类账户。
 */
internal fun legacyUnifiedAccountIds(
    accounts: List<FinancialAccount>,
    cards: List<Card>,
    unifiedBankCodes: Set<String>,
): Set<Long> {
    val memberAccountIds = cards.mapNotNull { it.accountId }.toSet()
    return accounts.asSequence()
        .filter { it.isActive }
        .filter { it.accountType == FinancialAccount.TYPE_CREDIT }
        .filter { it.institutionName.isNotBlank() }
        .filter { it.institutionCode !in unifiedBankCodes }
        .filter { it.id !in memberAccountIds }
        .filter { it.name == FinancialAccount.defaultName(it.institutionName) }
        .map { it.id }
        .toSet()
}

/**
 * 账户管理页里的一张卡。
 *
 * 卡名与卡组织都在**卡面**（`card_faces`）上，界面层自己查不到，所以由仓储
 * 一次查齐、组装成直接可用的展示字段。
 */
data class ManagedCard(
    val cardId: Long,
    val title: String,
    /** 「尾号 1234 · MASTERCARD」这类副标题。 */
    val subtitle: String,
)

/**
 * [CreditAccountRepository.detachFromShared] 的结果。
 *
 * @param takenCurrencies 本次**带走**金额的币种；欠款全部留在原账户时为空
 * @param remainingCards 原账户还剩几张卡：为 1 时它就不再是「共用账户」，
 *   会从账户管理列表里自然消失（不是被删，账户本身仍作为历史主体保留）
 */
data class DetachResult(
    val cardId: Long,
    val newAccountId: Long,
    val newAccountName: String,
    val takenCurrencies: List<String>,
    val remainingCards: Int,
)

/**
 * 信用卡个人消费账户（统一账户）的业务入口。
 *
 * 三条底线：
 * 1. **事务**：开启/关闭整体放进一个 `withTransaction`，失败完整回滚，不会出现
 *    「卡已加入、钱没搬」的中间态；
 * 2. **墓碑**：欠款 / 账单 / 成员一律写 `deletedAt`，绝不物理删除；
 * 3. **不猜**：日期不一致、金额未确认都进 [MigrationConflict] 交给用户，
 *    代码绝不替用户挑一个默认值。
 *
 * 「套卡」与「统一账户」在这里是正交的：套卡只用于实体卡归组与卡包展示，
 * 统一模式下**不参与**欠款、账单与还款计算；未启用统一账户的银行，
 * 套卡继续沿用现有的「同币种取最高」规则（那套逻辑在 [SharedAssetStore] 里，未改动）。
 */
@Singleton
class CreditAccountRepository @Inject constructor(
    private val database: AppDatabase,
    private val writer: EntityWriter,
    /**
     * 当前头寸的写入规则只有一份（见 [AssetRepository.writePosition]）：
     * 已确认的零外币欠款在这里落库时就会被物理移除，`setDebt` 不再自己 upsert。
     */
    private val assets: AssetRepository,
) {
    private val dao get() = database.creditAccountDao()
    private val assetDao get() = database.assetDao()
    private val cardDao get() = database.cardDao()
    private val statementDao get() = database.creditCardStatementDao()
    private val paymentDao get() = database.statementPaymentDao()
    private val limitDao get() = database.bankCreditLimitDao()
    private val bankDao get() = database.bankDao()

    /** 该行在用的账户（含单卡自有账户）；没有则 null。 */
    suspend fun activeAccountOf(bankCode: String): FinancialAccount? =
        dao.accountsOfBank(bankCode).firstOrNull { it.isActive }

    /**
     * 该行**统一模式下**的在用账户；按卡管理返回 null。
     *
     * 界面显示「当前账户」必须走这里：24 迁移给每张卡都补了自有账户，用
     * [activeAccountOf] 会把按卡管理的银行也显示成一个「统一账户」（而且挑到
     * 的是任意一张卡的自有账户，`firstOrNull` 的顺序没有任何业务含义）。
     */
    suspend fun unifiedAccountOfBank(bankCode: String): FinancialAccount? {
        val candidates = dao.accountsOfBank(bankCode).filter { it.isActive }
        if (candidates.isEmpty()) return null
        val unified = unifiedAccountsOf(dao.accountsOnce(), cardDao.getAllCardsOnce(), bankDao.getAllOnce())
        val counts = cardDao.getAllCardsOnce().filter { it.cardType == CardType.CREDIT }.groupBy { it.accountId }
        return candidates.filter { unified.containsKey(it.id) }
            .maxByOrNull { counts[it.id]?.size ?: 0 }
    }

    /**
     * 某张卡所属的在用账户（成员卡只读展示、截图导入定位都走它）。
     *
     * 归属一律以 `cards.accountId` 为准——24 版之后这是所有权唯一的家；
     * `accountId` 还是空（缺银行档案、没补录上的历史卡）才退回旧的成员表兜底。
     */
    suspend fun accountOfCard(cardId: Long): FinancialAccount? {
        val ownerId = ownerAccountIdOf(cardId) ?: return null
        return dao.accountById(ownerId)?.takeIf { it.isActive }
    }

    /**
     * 这张卡所属**且算得上统一结算**的账户；按卡管理时返回 null。
     *
     * 与 [accountOfCard] 的差别：后者连 24 迁移给每张卡补的那个「只有它自己的
     * 账户」也会返回，这里不会。卡片详情页判断「要不要显示归属、日期该听谁的」
     * 必须用它——单卡自有账户说到底还是按卡管理，显示成「统一账户」是错的。
     */
    suspend fun unifiedAccountOfCard(cardId: Long): FinancialAccount? {
        val ownerId = ownerAccountIdOf(cardId) ?: return null
        return unifiedAccountsOf(dao.accountsOnce(), cardDao.getAllCardsOnce(), bankDao.getAllOnce())[ownerId]
    }

    /**
     * 卡片的归属账户 id。CardWallet 里 `cards.accountId` 是**唯一**来源，
     * 没有第二张表可以兜底——历史缺失归属走审计清单单独处理，不靠猜。
     */
    private suspend fun ownerAccountIdOf(cardId: Long): Long? =
        cardDao.getCardByIdOnce(cardId)?.accountId

    /**
     * 「哪些账户算统一账户」的唯一判断口径。
     *
     * * 两张及以上卡共用同一个账户（多卡合一）；或
     * * 该行启用了统一模式，且这个账户名下确实还有卡；
     *
     * 都算统一账户。反过来，**一张卡独占一个账户就是按卡管理，不算**——
     * 24 迁移给每张卡都补了自己的账户，如果按「有账户」来判，界面会把所有卡
     * 都显示成「有归属」，那就等于什么都没说。
     *
     * 银行模式那条特意加了「名下至少一张卡」：开启统一模式时旧的单卡账户会被摘空，
     * 空账户不能再冒充结算主体，否则「查看该行账户」会挑到一个空壳。
     */
    private fun unifiedAccountsOf(
        accounts: List<FinancialAccount>,
        cards: List<Card>,
        banks: List<Bank>,
    ): Map<Long, FinancialAccount> {
        val counts = cards.filter { it.cardType == CardType.CREDIT }.groupBy { it.accountId }
        val unifiedBanks = banks.asSequence()
            .filter { it.creditAccountMode == Bank.CARD_MODE_UNIFIED }
            .map { it.code }
            .toSet()
        return accounts.filter { it.isActive }
            .filter {
                val own = counts[it.id]?.size ?: 0
                // 「≥2 张卡共用」或「银行是统一模式**且名下确实还有卡**」。
                // 后半句的「还有卡」不能省：卡片并入统一账户 / 套卡共享之后，
                // 被腾空的原账户仍是 ACTIVE 且机构是这家统一模式银行，
                // 少了这个条件它们会全部冒充「统一账户」，出现在账单主体、
                // 待办提醒与资产页里（6.0.0-5 用真实库复现：招商名下 5 个空壳
                // 账户全被当成统一账户）。
                own >= 2 || (it.institutionCode in unifiedBanks && own >= 1)
            }
            .associateBy { it.id }
    }

    /** 账户的多币种当前欠款。 */
    suspend fun balancesOf(accountId: Long): List<AccountPosition> = dao.balancesOf(accountId)

    /**
     * 直接登记 / 更新账户某个币种的当前欠款。
     *
     * `amount == null` 表示「金额未知」，这是有意与 0 区分开的两种事实：
     * 未知**不参与任何求和**，也不能因为「没有记录」就显示成不欠钱。
     * 开启统一账户时若源数据本来就是未确认，迁移后这里依然要保持未知。
     *
     * 落库走 [AssetRepository.writePosition]：**已确认的零外币欠款**在那里
     * 直接被移除，不会留下一条 0（2026-10-05 用户裁定）。
     */
    suspend fun setDebt(accountId: Long, currency: String, amountMinor: Long?) {
        assets.writePosition(
            accountId = accountId,
            positionType = AccountPosition.TYPE_DEBT,
            currency = currency,
            amountMinor = amountMinor,
            confirmed = amountMinor != null,
        )
    }

    suspend fun accountById(accountId: Long): FinancialAccount? = dao.accountById(accountId)

    /**
     * 全部（未删除的）账户的流。
     *
     * 资产页由账户驱动：遍历账户取其头寸，不再按卡汇总后补统一账户欠款。
     */
    fun observeAccounts(): Flow<List<FinancialAccount>> = dao.observeAccounts()

    /**
     * 批量取账户并按 id 索引——`CardRepository` 挂账户时用。
     *
     * **一次查完**：卡片列表动辄几十张，逐卡查库会让滚动卡顿，也会把
     * 「账户挂载」这件事拖慢到用户能感觉到的程度。
     */
    suspend fun accountsByIds(ids: List<Long>): Map<Long, FinancialAccount> =
        if (ids.isEmpty()) emptyMap() else dao.accountsByIds(ids.distinct()).associateBy { it.id }

    /**
     * 改账户名与统一账单日/还款日。
     *
     * 改名**只影响显示**：银行归属与「该行信用卡自动加入」的规则都不动
     * （它们认的是 `bankCode` / 机构名，不是账户名）。
     * 日期改完立即作用于提醒与日历——它们读的就是这里。
     */
    suspend fun updateAccountDetails(
        accountId: Long,
        name: String,
        billingDay: Int?,
        repaymentDay: Int?,
    ) {
        val account = dao.accountById(accountId) ?: return
        dao.updateAccount(
            account.copy(
                name = name.ifBlank { account.name },
                billingDay = billingDay ?: account.billingDay,
                repaymentDay = repaymentDay ?: account.repaymentDay,
                updatedAt = System.currentTimeMillis(),
            )
        )
    }

    /**
     * 成员卡 → 所属统一账户。卡包页据此在卡上显示「归属：XX个人消费账户」，
     * 而不是继续给每张成员卡各显示一份欠款。
     */
    suspend fun unifiedCardsByCardId(): Map<Long, UnifiedCardInfo> {
        val cards = cardDao.getAllCardsOnce()
        val unified = unifiedAccountsOf(dao.accountsOnce(), cards, bankDao.getAllOnce())
        val out = linkedMapOf<Long, UnifiedCardInfo>()
        for (card in cards) {
            val account = card.accountId?.let { unified[it] } ?: continue
            out[card.id] = UnifiedCardInfo(
                accountId = account.id,
                accountName = account.name,
                bankName = account.institutionName,
            )
        }
        return out
    }

    /** 在用账户的 `id → 名称`，账单列表据此显示账户名（而不是某张卡的名字）。 */
    fun observeAccountNames(): Flow<Map<Long, String>> =
        dao.observeAccounts().map { accounts ->
            accounts.filter { it.isActive }.associate { it.id to it.name }
        }

    /** 同上，但可观察：开启/关闭统一账户后，卡包上的归属立即跟着变。 */
    fun observeCardsInUnifiedAccounts(): Flow<Map<Long, UnifiedCardInfo>> = combine(
        cardDao.observeEveryCard(),
        dao.observeAccounts(),
        bankDao.getAllBanks()
    ) { cards, accounts, banks ->
        val unified = unifiedAccountsOf(accounts, cards, banks)
        val out = linkedMapOf<Long, UnifiedCardInfo>()
        for (card in cards) {
            val account = card.accountId?.let { unified[it] } ?: continue
            out[card.id] = UnifiedCardInfo(
                accountId = account.id,
                accountName = account.name,
                bankName = account.institutionName,
            )
        }
        out
    }

    /**
     * 账户名下的**全部**账单（含按卡管理的）。
     *
     * 账户详情页的「本期账单待还」用它：单卡账户的账单主体是卡，但账仍归这个账户。
     * 「本月是否已录入」这类**账户级**判断请走
     * [CreditCardStatementRepository.statementsOfAccount]，那边只取 `ACCOUNT`。
     */
    suspend fun statementsOf(accountId: Long): List<CreditCardStatement> =
        database.creditCardStatementDao().allOfAccount(accountId)

    /**
     * 在用统一账户的 id 集合。
     *
     * 判据只有一个来源（[unifiedAccountsOf]），与 [observeCardsInUnifiedAccounts]
     * 用的是同一个函数——**不要**在这里另写一遍「几张卡共用算统一」。
     *
     * 存在的理由：账单归属条要说「统一账户：某某」，而 24 版迁移给**每张**信用卡
     * 都补了一个自己的账户，于是 `statement.accountId != null` 几乎恒成立。
     * 少了这个集合，按卡管理的账单也会被挂上「统一账户：」前缀——用户看到的就是
     * 「说好按卡记的，怎么冒出个统一账户」。
     */
    fun observeUnifiedAccountIds(): Flow<Set<Long>> = combine(
        cardDao.observeEveryCard(),
        dao.observeAccounts(),
        bankDao.getAllBanks()
    ) { cards, accounts, banks ->
        unifiedAccountsOf(accounts, cards, banks).keys
    }

    /** 该行现有的银行级共享额度（统一账户直接沿用，不按卡数累加）。 */
    suspend fun creditLimitsOf(bankCode: String): List<BankCreditLimit> =
        limitDao.rowsForBank(bankCode)

    /**
     * 在用统一账户的银行信息：银行显示名 → 账户名与统一账单日/还款日。
     *
     * 待办、日历与通知用它把「同一家银行的多张卡」折叠成一个账单主体——
     * 否则启用了统一账户的银行有几张卡就会弹几次同样内容的还款提醒。
     * 直接按「ACTIVE 账户」兜一圈等于把每一行都折叠了。
     */
    suspend fun unifiedBillingBanks(): Map<String, UnifiedBillingBank> {
        val unified = unifiedAccountsOf(dao.accountsOnce(), cardDao.getAllCardsOnce(), bankDao.getAllOnce())
        return unified.values.associate { it.toBillingBank() }
    }

    /** 同上，但可观察：用户开关统一账户后，提醒与日历立即跟着变。 */
    fun observeBillingBanks(): Flow<Map<String, UnifiedBillingBank>> = combine(
        cardDao.observeEveryCard(),
        dao.observeAccounts(),
        bankDao.getAllBanks()
    ) { cards, accounts, banks ->
        unifiedAccountsOf(accounts, cards, banks).values.associate { it.toBillingBank() }
    }

    private fun FinancialAccount.toBillingBank() = institutionName to UnifiedBillingBank(
        accountId = id,
        accountName = name,
        billingDay = billingDay,
        repaymentDay = repaymentDay,
    )

    /**
     * 各在用统一账户的当前欠款，按银行显示名归集。
     *
     * 资产页要用它把统一账户的欠款**加回**统计：开启统一模式时卡级欠款行已被
     * 墓碑化，只读 `asset_accounts` 会让这些银行显示成「没欠钱」。
     */
    suspend fun debtsByBankName(): Map<String, List<AccountPosition>> {
        val accounts = dao.accountsOnce().filter { it.isActive }
        val out = linkedMapOf<String, MutableList<AccountPosition>>()
        for (account in accounts) {
            val balances = dao.balancesOf(account.id).filter { it.deletedAt == null }
            if (balances.isEmpty()) continue
            out.getOrPut(account.institutionName) { mutableListOf() } += balances
        }
        return out
    }

    /**
     * 账户的当前成员（排除已注销）：一律按 `cards.accountId` 找，
     * 账户Id 为空的旧数据才退回成员表。
     */
    suspend fun activeMembers(accountId: Long): List<Card> =
        membersOf(accountId).filter { it.lifecycleStatus != Card.LIFECYCLE_CLOSED }

    /** 历史成员（已注销的卡），只作历史展示，不参与未来提醒。 */
    suspend fun historicMembers(accountId: Long): List<Card> =
        membersOf(accountId).filter { it.lifecycleStatus == Card.LIFECYCLE_CLOSED }

    /** 账户成员：只有 `cards.accountId` 一个口径。 */
    private suspend fun membersOf(accountId: Long): List<Card> = cardDao.cardsOfAccount(accountId)

    // ---------------------------------------------------------------- 预览

    /**
     * 计算「开启之后会变成什么样」，**不写库**。
     *
     * 与真正执行共用 [UnifiedAccountPlanner]，所以预览里显示的数字就是落库的数字——
     * 各写一份迟早会出现「预览 6,200、落库 5,000」。
     */
    suspend fun previewEnable(bank: Bank): EnablePreview {
        val cards = creditCardsOf(bank)
        val accounts = assetDao.getAllOnce()
        val facesByCard = database.cardFaceDao().facesOfMany(cards.map { it.id })
            .groupBy { it.cardId }
        val debts = planCurrentDebts(cards, accounts, facesByCard)
        val cardIds = cards.map { it.id }.toSet()
        // 只取**按卡管理**的账单来合并：账户级账单已经属于某个账户，
        // 不能再被另一家银行的统一账户吞并（那也是别人的账）。
        val statements = planStatementMerge(
            statementDao.getAllOnce().filter { it.subjectType == CreditCardStatement.SUBJECT_CARD && it.cardId in cardIds }
        )
        val dates = planBillingDates(cards)
        val existing = dao.accountsOfBank(bank.code)

        // 「组」在新模型里只有一种含义：**已经共用同一个结算账户**的几张卡。
        // 套卡组在 DB 26 就合并成一张逻辑卡了，没有第二种组。
        val groups = cards.groupBy { it.accountId }
            .filterKeys { it != null }
            .values
            .filter { it.size > 1 }
            .map { members ->
                members.joinToString(" / ") { c ->
                    facesByCard[c.id]?.firstOrNull()?.cardName?.takeIf { it.isNotBlank() }
                        ?: c.institution
                }
            }

        return EnablePreview(
            bank = bank,
            joiningCards = cards,
            sharedGroups = groups,
            debts = debts.debts,
            statements = statements.drafts,
            billingDay = dates.billingDay,
            repaymentDay = dates.repaymentDay,
            conflicts = debts.conflicts + statements.conflicts + dates.conflicts,
            creditLimits = limitDao.rowsForBank(bank.code),
            reuseAccountId = existing.firstOrNull { !it.isActive }?.id,
        )
    }

    /**
     * 该行名下的信用卡。
     *
     * 卡片上的 `institution` 是用户在开卡时填/选的机构名，可能与银行资料里的
     * 显示名只有细微差别（「招商银行」vs「招商银行信用卡」）。只做精确相等会让
     * 「开启统一账户」**一张卡都匹配不到却静默成功**——界面看起来毫无作用。
     * 所以这里放宽为互相包含，与 [observeBillingBanks] 的匹配口径保持一致。
     */
    private suspend fun creditCardsOf(bank: Bank): List<Card> =
        cardDao.getAllCardsOnce().filter { card ->
            card.cardType == CardType.CREDIT && card.belongsTo(bank)
        }

    private fun Card.belongsTo(bank: Bank): Boolean {
        if (institution.isBlank()) return false
        return institution == bank.displayName ||
            institution.contains(bank.displayName) ||
            bank.displayName.contains(institution)
    }

    // ---------------------------------------------------------------- 开启

    /**
     * 开启统一模式。**整包在一个事务里**。
     *
     * 步骤：复用/建账户 → 登记成员 → 迁当前欠款（旧卡级欠款墓碑化，避免重复统计）→
     * 合并历史账单（同月同币种求和、保留一条、其余墓碑）→ 还款流水改挂 → 银行模式置位。
     */
    suspend fun enable(bank: Bank, decisions: EnableDecisions): Long {
        return database.withTransaction {
            val now = System.currentTimeMillis()
            val cards = creditCardsOf(bank)
            // 一张卡都没匹配到就明确失败：静默成功会让人以为「功能没作用」，
            // 而真正的原因是这个银行下确实没有（或机构名对不上）信用卡。
            check(cards.isNotEmpty()) {
                "「${bank.displayName}」名下没有找到信用卡，无法开启统一账户"
            }
                val accounts = assetDao.getAllOnce()
            val facesByCard = database.cardFaceDao().facesOfMany(cards.map { it.id })
                .groupBy { it.cardId }

            // 1) 账户：优先复用该行历史账户，绝不建重复账户
            val accountId = acquireAccount(bank, decisions, now)

            // 2) 成员：当前全部信用卡加入（注销卡也保留归属）
            //    两边都要写：成员表是历史台账，`cards.accountId` 是当下所有权的唯一真相。
            //    只写成员表的话，新建账单、卡包归属、还款提醒都会漏掉这张卡。
            // 归属只有一个真相：改 `cards.accountId`。CardWallet 不再维护
            // `credit_card_account_members`，也就不会出现「台账说是 A、外键说是 B」。
            for (card in cards) {
                cardDao.setAccountId(card.id, accountId, now)
            }

            // 3) 当前欠款：两阶段算法；预览里被用户改过就用用户的值
            for (debt in planCurrentDebts(cards, accounts, facesByCard).debts) {
                val finalMinor = decisions.debts[debt.currency]
                    ?.let { minor(it, debt.currency) } ?: debt.amount
                val confirmed = debt.confirmed && finalMinor != null
                // 统一入口：已确认的零外币欠款不会在这里留下一行 0。
                assets.writePosition(
                    accountId = accountId,
                    positionType = AccountPosition.TYPE_DEBT,
                    currency = debt.currency,
                    amountMinor = if (confirmed) finalMinor else null,
                    confirmed = confirmed,
                )
            }
            // 成员卡**自有账户**上的欠款头寸墓碑化：钱已经并进统一账户，
            // 留着会让资产页把同一笔钱数两遍。
            // `cards` 是 Step 2 改外键之前的快照，所以 `card.accountId` 仍是各自的老账户。
            for (card in cards) {
                val own = card.accountId ?: continue
                if (own == accountId) continue
                for (position in assetDao.getPositionsOfAccount(own)
                    .filter { it.positionType == AccountPosition.TYPE_DEBT }) {
                    writer.tombstone(
                        "account_positions",
                        mapOf(
                            "accountId" to own,
                            "positionType" to position.positionType,
                            "currency" to position.currency,
                        )
                    )
                }
            }

            // 4) 历史账单：合并，求和而非取最高
            val cardIds = cards.map { it.id }.toSet()
            val oldStatements = statementDao.getAllOnce()
                .filter { it.subjectType == CreditCardStatement.SUBJECT_CARD && it.cardId in cardIds }
            val keyToId = linkedMapOf<String, Long>()
            for (draft in planStatementMerge(oldStatements).drafts) {
                val rows = oldStatements.filter { it.id in draft.sourceStatementIds }
                val keeper = rows.minByOrNull { it.id }!!
                statementDao.upsert(
                    keeper.copy(
                        // 合并后的账单主体是**账户**：出账卡留痕保留，但它从此不再决定归属。
                        subjectType = CreditCardStatement.SUBJECT_ACCOUNT,
                        accountId = accountId,
                        amountMinor = draft.amount,
                        paidAmountMinor = draft.paidAmount,
                        minimumPaymentMinor = draft.minimumPayment,
                        statementDate = draft.statementDate,
                        dueDate = draft.dueDate,
                        status = draft.status,
                        paidAt = draft.paidAt,
                        notes = draft.notes,
                        updatedAt = now
                    )
                )
                keyToId["${draft.billingMonth}|${draft.currency}"] = keeper.id
                for (row in rows) {
                    if (row.id != keeper.id) {
                        writer.tombstone("credit_card_statements", mapOf("id" to row.id))
                    }
                }
            }

            // 5) 还款流水：一条不丢，保序、保冲正（负额流水就是撤销，不能合并同类项）
            val paymentsByStatement = oldStatements.associate { s -> s.id to paymentDao.allRowsFor(s.id) }
            for (move in planPaymentMoves(oldStatements, paymentsByStatement)) {
                val targetId = keyToId[move.targetKey] ?: continue
                if (move.payment.statementId != targetId) paymentDao.retarget(move.payment.id, targetId)
            }

            // 6) 银行模式置为统一
            bankDao.upsert(bank.copy(creditAccountMode = Bank.CARD_MODE_UNIFIED, updatedAt = now))

            // 7) 该行其余在用账户降级为历史：统一模式下一家银行只能有一个在用账户。
            //    迁移给每张卡补的自有账户此时已被摘空，留着 ACTIVE 会让
            //    「查看该行账户」随机挑到一个空壳（activeAccountOf 取 firstOrNull）。
            //    降级不是删除：账户行、它的账单与还款一条不少。
            for (other in dao.accountsOfBank(bank.code)) {
                if (!other.isActive || other.id == accountId) continue
                if (cardDao.cardsOfAccount(other.id).isNotEmpty()) continue
                dao.updateAccount(
                    other.copy(
                        status = FinancialAccount.STATUS_DISABLED,
                        disabledAt = now,
                        updatedAt = now
                    )
                )
            }
            accountId
        }
    }

    /** 复用历史账户（不建重复账户），没有才新建。 */
    private suspend fun acquireAccount(bank: Bank, decisions: EnableDecisions, now: Long): Long {
        val reusable = dao.accountsOfBank(bank.code).firstOrNull { !it.isActive }
        if (reusable != null) {
            dao.updateAccount(
                reusable.copy(
                    name = decisions.accountName ?: reusable.name,
                    status = FinancialAccount.STATUS_ACTIVE,
                    billingDay = decisions.billingDay ?: reusable.billingDay,
                    repaymentDay = decisions.repaymentDay ?: reusable.repaymentDay,
                    disabledAt = null,
                    updatedAt = now
                )
            )
            return reusable.id
        }
        return dao.insertAccount(
            FinancialAccount(
                institutionCode = bank.code,
                institutionName = bank.displayName,
                name = decisions.accountName ?: FinancialAccount.defaultName(bank.displayName),
                billingDay = decisions.billingDay,
                repaymentDay = decisions.repaymentDay,
                status = FinancialAccount.STATUS_ACTIVE,
                createdAt = now,
                updatedAt = now
            )
        )
    }

    // ---------------------------------------------------------------- 关闭

    /** Compute the choices without changing any financial record. */
    suspend fun previewDisable(bank: Bank): DisablePreview? {
        val account = unifiedAccountOfBank(bank.code) ?: return null
        return DisablePreview(account, activeMembers(account.id), dao.balancesOf(account.id))
    }

    /**
     * 关闭统一账户。调用方必须已经为每个已确认欠款选好承接卡与金额；
     * 历史账单与还款继续挂在那个历史账户上，不动。
     *
     * **顺序**（DB 28 之后不能改）：先给每张成员卡恢复自有账户，再把欠款按用户
     * 的选择写进承接卡**自己的**账户——金额现在挂在账户上，转移目标必须先存在。
     * 旧代码把转移写在前面，那时金额还挂在卡上，现在会是「写入目标不存在」。
     * 最后才墓碑统一账户的欠款头寸（留着会被资产页数两遍）。
     */
    suspend fun disable(bank: Bank, decisions: DisableDecisions) {
        database.withTransaction {
            val now = System.currentTimeMillis()
            val account = unifiedAccountOfBank(bank.code) ?: return@withTransaction
            val members = activeMembers(account.id)
            val balances = dao.balancesOf(account.id)
            balances.forEach { balance ->
                val decision = decisions.debts[balance.currency]
                if (balance.confirmed && balance.amountMinor != null) {
                    require(decision != null && decision.cardId in members.map { it.id }) {
                        "请为 ${balance.currency} 欠款选择承接卡"
                    }
                    require(
                        decision.amount != null && decision.amount >= 0.0 &&
                            decision.amount.isFinite()
                    ) { "请确认 ${balance.currency} 的转移金额" }
                }
            }

            // ① 每张成员卡恢复自有账户（成员台账墓碑、外键改指自己）
            //    账单日/还款日从**统一账户**取：这些卡在加入时就把日期让给了账户，
            //    这里读 `card.billingDay` 会拿到 null（DAO 层取出的卡没挂账户）。
            val ownAccountOf = linkedMapOf<Long, Long>()
            for (card in members) {
                val ownId = dao.insertAccount(
                    FinancialAccount(
                        institutionCode = bank.code,
                        institutionName = bank.displayName,
                        name = FinancialAccount.defaultName(card.institution),
                        accountType = FinancialAccount.TYPE_CREDIT,
                        baseCurrency = card.baseCurrency,
                        billingDay = account.billingDay,
                        repaymentDay = account.repaymentDay,
                        status = FinancialAccount.STATUS_ACTIVE,
                        createdAt = now,
                        updatedAt = now
                    )
                )
                ownAccountOf[card.id] = ownId
                cardDao.setAccountId(card.id, ownId, now)
            }

            // ② 欠款按用户确认的金额落到承接卡**自己的**账户上
            for (balance in balances) {
                val decision = decisions.debts[balance.currency] ?: continue
                val targetOwn = ownAccountOf[decision.cardId]
                    ?: error("承接卡不属于该统一账户")
                val existing = assetDao.getOnce(
                    targetOwn, AccountPosition.TYPE_DEBT, balance.currency
                )
                // 统一入口：外币承接金额为 0 时按规则不留行（本位币仍保留 0）。
                assets.writePosition(
                    accountId = targetOwn,
                    positionType = AccountPosition.TYPE_DEBT,
                    currency = balance.currency,
                    amountMinor = minor(decision.amount ?: 0.0, balance.currency),
                    confirmed = true,
                    label = existing?.label ?: "信用卡欠款",
                )
            }

            // ③ 统一账户上的欠款头寸墓碑化
            for (balance in balances) {
                writer.tombstone(
                    "account_positions",
                    mapOf(
                        "accountId" to account.id,
                        "positionType" to AccountPosition.TYPE_DEBT,
                        "currency" to balance.currency,
                    )
                )
            }

            dao.updateAccount(
                account.copy(
                    status = FinancialAccount.STATUS_DISABLED,
                    disabledAt = now,
                    updatedAt = now
                )
            )
            bankDao.upsert(bank.copy(creditAccountMode = Bank.CARD_MODE_PER_CARD, updatedAt = now))
        }
    }

    // ---------------------------------------------------------------- 成员

    /** 新增信用卡时调用：该行已启用统一模式就自动加入，不逐张询问。 */
    suspend fun joinIfUnified(card: Card) {
        if (card.cardType != CardType.CREDIT) return
        val bank = bankDao.getAllOnce().firstOrNull { it.displayName == card.institution } ?: return
        if (bank.creditAccountMode != Bank.CARD_MODE_UNIFIED) return
        val account = unifiedAccountOfBank(bank.code) ?: return
        val now = System.currentTimeMillis()
        // 归属只有 `cards.accountId` 一处：卡包归属、账单主体、还款折叠都读它。
        cardDao.setAccountId(card.id, account.id, now)
    }

    /**
     * 永久删除实体卡：只摘掉关系。
     *
     * 账户、共享额度、历史账单、还款记录、积分**一概不动**——
     * 即使删掉最后一张卡，账户历史也必须留着。
     *
     * 但卡上的归属外键要摘掉：成员表 tombstone 之后若 `cards.accountId` 还指着
     * 那个账户，账户成员列表、账单备选主体里会冒出一张已经不复存在的卡。
     */
    suspend fun detachCard(cardId: Long) {
        cardDao.setAccountId(cardId, null, System.currentTimeMillis())
    }

    /**
     * 让这张卡与另一张卡**共享同一个账户**——用户说的「两张卡关联为套卡」。
     *
     * 适用场景：手里有两张独立的实体卡（各自卡号、卡组织、年费），但账务是一份
     * （同一张信用卡的两个卡组织版本，共用额度与账单）。与「统一账户」的区别：
     * 统一账户是**银行级**开关，该行所有卡一起并；这里是**卡级**的两两关联。
     *
     * ## 头寸怎么搬
     *
     * 每一步都遵守既有约定——**墓碑、不物理删除、不猜**：
     *
     * | 本卡账户上的头寸 | 目标账户同位置 | 处理 |
     * | --- | --- | --- |
     * | 待配置（amount 为 null）或 0 | —— | 墓碑（目标那份说了算） |
     * | 有已确认金额 | 没有 | **搬过去**（改 `accountId`） |
     * | 有已确认金额 | 也有 | 保留**目标**的值，本卡的墓碑归档 |
     *
     * 最后一档刻意**不相加**：两张卡说的是同一笔账，相加就等于把它算成两笔
     * （25→26 套卡合并当年踩过同一个坑，那里写死了「金额求和绝不取最高」是
     * 另一回事——那一步合并的是**不同月份各自的账单**，不是同一笔）。
     * 归档条数会回报给界面，让用户知道去哪看。
     */
    suspend fun shareAccountWith(cardId: Long, otherCardId: Long): ShareAccountResult {
        require(cardId != otherCardId) { "不能与同一张卡共享账户" }
        return database.withTransaction {
            val now = System.currentTimeMillis()
            val card = cardDao.getCardByIdOnce(cardId) ?: error("卡片不存在")
            val other = cardDao.getCardByIdOnce(otherCardId) ?: error("目标卡片不存在")
            val targetAccountId = other.accountId ?: error("目标卡片还没有结算账户")
            val targetAccount = dao.accountById(targetAccountId) ?: error("目标账户不存在")
            val sourceAccountId = card.accountId
            if (sourceAccountId == targetAccountId) {
                return@withTransaction ShareAccountResult(
                    targetAccountId = targetAccountId,
                    targetAccountName = targetAccount.name,
                    movedPositions = 0,
                    archivedPositions = 0,
                    alreadyShared = true,
                )
            }

            // 头寸搬移与「加入账户」共用同一份规则（见 movePositionsInto）。
            val (moved, archived) = movePositionsInto(card, targetAccountId, now)

            // 归属：外键是唯一真相。
            cardDao.setAccountId(cardId, targetAccountId, now)

            ShareAccountResult(
                targetAccountId = targetAccountId,
                targetAccountName = targetAccount.name,
                movedPositions = moved,
                archivedPositions = archived,
                alreadyShared = false,
            )
        }
    }

    /**
     * 可以与本卡共享账户的候选卡：同机构的其它信用卡。
     *
     * 带上展示用名称——卡名与卡组织在卡面上，界面层拿不到，必须在这里一次查齐。
     *
     * 已注销的卡不在候选里，理由同 [joinCandidatesFor]：共享会把两边的头寸和账单
     * 合到一起，对一张已经死掉的卡只是把历史金额翻出来重算。
     */
    suspend fun shareCandidatesFor(cardId: Long): List<ShareCandidate> {
        val card = cardDao.getCardByIdOnce(cardId) ?: return emptyList()
        val others = cardDao.getAllCardsOnce()
            .filter { it.id != cardId }
            .filter { it.cardType == CardType.CREDIT && card.cardType == CardType.CREDIT }
            .filter { it.lifecycleStatus != Card.LIFECYCLE_CLOSED }
            .filter { it.institution == card.institution }
            .filter { it.accountId != null && it.accountId != card.accountId }
        if (others.isEmpty()) return emptyList()
        val faces = database.cardFaceDao().facesOfMany(others.map { it.id })
            .groupBy { it.cardId }
        return others.map { other ->
            val face = faces[other.id]?.firstOrNull()
            val tail = face?.cardNumber?.takeLast(4).orEmpty()
            ShareCandidate(
                cardId = other.id,
                title = face?.cardName?.takeIf { it.isNotBlank() } ?: other.institution,
                subtitle = buildList {
                    if (tail.isNotBlank()) add("尾号 $tail")
                    face?.cardOrganization?.name?.let { add(it) }
                }.joinToString(" · "),
            )
        }
    }

    // ---------------------------------------------------------------- 归属

    /**
     * 保证这张卡有自己的结算账户，并把账单日 / 还款日落到**账户**上。
     *
     * 新增或编辑卡片之后必须调用：DB 28 起 `cards` 上不再有这两列，卡上读到的日期
     * 是从账户投影出来的（[Card.billingDay]）。不建账户的话，新卡会永远没有账单日，
     * 而且它没有地方存钱——所有金额都在 `account_positions` 上。
     *
     * 已经有账户时只更新日期、**不新建**：新建会把卡从共用账户里摘出来，
     * 等于悄悄解除了统一账户 / 套卡的成员关系。
     */
    suspend fun ensureOwnAccount(card: Card, billingDay: Int?, repaymentDay: Int?): Long {
        val now = System.currentTimeMillis()
        val existing = card.accountId?.let { dao.accountById(it) }
        if (existing != null) {
            if (existing.billingDay == billingDay && existing.repaymentDay == repaymentDay) {
                return existing.id
            }
            dao.updateAccount(
                existing.copy(billingDay = billingDay, repaymentDay = repaymentDay, updatedAt = now)
            )
            return existing.id
        }
        val bank = bankDao.getAllOnce().firstOrNull { it.displayName == card.institution }
        val credit = card.cardType == CardType.CREDIT
        // 借记卡账户名与**卡片名**一致，不再叫「xx银行存款账户」：用户在资产页、
        // 账单归属条上看到的就是卡上那个名字，两个名字指的是同一个东西时没有理由不同。
        // 信用卡仍旧按银行命名——统一账户本来就是银行级的事实。
        // 只在**新建**时命名：改卡名不顺手改账户名，账户可能是多张卡共用的，
        // 改名会影响所有成员（用户 2026-10-14 的要求只针对新建与既有数据的整理）。
        val cardName = database.cardFaceDao().facesOf(card.id)
            .mapNotNull { it.cardName.takeIf { name -> name.isNotBlank() } }
            .minByOrNull { it.length }
            ?: card.institution
        val accountId = dao.insertAccount(
            FinancialAccount(
                institutionCode = bank?.code.orEmpty(),
                institutionName = card.institution,
                name = if (credit) "${card.institution}信用卡账户" else cardName,
                accountType = if (credit) FinancialAccount.TYPE_CREDIT else FinancialAccount.TYPE_DEPOSIT,
                baseCurrency = card.baseCurrency,
                billingDay = billingDay,
                repaymentDay = repaymentDay,
                createdAt = now,
                updatedAt = now
            )
        )
        cardDao.setAccountId(card.id, accountId, now)
        return accountId
    }

    // ------------------------------------------------- 账户管理（卡级共用账户）

    /**
     * 账户管理页要列出的账户，三类，各有明确理由：
     * - **银行级统一账户**：该行启用了统一结算，成员卡共用一个账户。用户要看得到
     *   成员、欠款、币种与账单日/还款日（2026-10-05 补，此前招商银行整行缺席）；
     * - **≥2 张卡 / 0 张卡**：多卡共用一个账户，或卡还没放进来（放错了地方），
     *   需要它作为「放回去」的落点；
     * - 排除**遗留的银行级统一账户**（见 [legacyUnifiedAccountIds]）——
     *   银行已经不是统一模式了，这种空壳既没有成员也不再被引用。
     *
     * 独卡账户（恰好 1 张卡）**不列**：那是按卡管理的正常形态，列出来只是把
     * 整个卡包重复一遍。
     *
     * ## 已注销的卡不做成员（2026-11-21，用户第 4 点）
     *
     * 这张列表原来把 `cards.accountId` 上的卡**全**列出来，注销的也照列，于是
     * 「账户管理」里能看到已经注销的卡，还能对它点「移出」——移出会给它新建一个
     * 自有账户并改 `accountId`，等于给一张死卡分了新账，历史账单和头寸都会被翻出来。
     *
     * 现在成员只取**在用**的卡；注销的只数一个 [SharedAccountSummary.closedCardCount]，
     * 用来把「还没放卡」和「卡都注销了」两句文案分开。判据仍是「这个账户上有几张卡」
     * （含已注销）——注销不等于卡没存在过，账户该不该在这页出现不该由它决定。
     */
    suspend fun sharedAccounts(): List<SharedAccountSummary> {
        val accounts = dao.accountsOnce()
        val cards = cardDao.getAllCardsOnce().filter { it.cardType == CardType.CREDIT }
        val unifiedBanks = bankDao.getAllOnce()
            .filter { it.creditAccountMode == Bank.CARD_MODE_UNIFIED }
            .map { it.code }
            .toSet()
        val byAccount = cards.groupBy { it.accountId }
        val faces = database.cardFaceDao().facesOfMany(cards.map { it.id }).groupBy { it.cardId }
        val legacy = legacyUnifiedAccountIds(accounts, cards, unifiedBanks)
        return accounts.filter { it.isActive }
            .filter { it.accountType == FinancialAccount.TYPE_CREDIT }
            .filter { it.id !in legacy }
            .filter {
                it.institutionCode in unifiedBanks || (byAccount[it.id]?.size ?: 0) != 1
            }
            .map { account ->
                val members = byAccount[account.id].orEmpty()
                val live = members.filter { it.lifecycleStatus != Card.LIFECYCLE_CLOSED }
                SharedAccountSummary(
                    accountId = account.id,
                    accountName = account.name,
                    institution = account.institutionName.ifBlank { account.institutionCode },
                    billingDay = account.billingDay,
                    repaymentDay = account.repaymentDay,
                    cards = live.map { card -> describeCard(card, faces) },
                    debts = dao.balancesOf(account.id),
                    bankUnified = account.institutionCode in unifiedBanks,
                    closedCardCount = members.size - live.size,
                )
            }
    }

    /**
     * 可以加入 [accountId] 的卡：同机构、当前不在这个账户上的**在用**信用卡。
     *
     * 已注销的卡不在候选里：加入会把它的头寸和账单搬到目标账户上，对一张死卡来说
     * 是把历史金额重新搬一遍，没有用户会想通过这个入口做到那件事。
     */
    suspend fun joinCandidatesFor(accountId: Long): List<ShareCandidate> {
        val account = dao.accountById(accountId) ?: return emptyList()
        val others = cardDao.getAllCardsOnce().filter {
            it.cardType == CardType.CREDIT &&
                it.lifecycleStatus != Card.LIFECYCLE_CLOSED &&
                it.accountId != accountId &&
                (it.institution == account.institutionName || it.institution == account.institutionCode)
        }
        if (others.isEmpty()) return emptyList()
        val faces = database.cardFaceDao().facesOfMany(others.map { it.id }).groupBy { it.cardId }
        return others.map { card ->
            val face = faces[card.id]?.firstOrNull()
            val tail = face?.cardNumber?.takeLast(4).orEmpty()
            ShareCandidate(
                cardId = card.id,
                title = face?.cardName?.takeIf { it.isNotBlank() } ?: card.institution,
                subtitle = buildList {
                    if (tail.isNotBlank()) add("尾号 $tail")
                    face?.cardOrganization?.name?.let { add(it) }
                }.joinToString(" · "),
            )
        }
    }

    /**
     * 让这张卡加入（或搬到）[accountId]（账户管理页的「加入」）。
     *
     * 头寸搬移规则与 [shareAccountWith] 完全一致（同一份代码），界面上只是把
     * 「选一张卡」换成了「选一个账户」。
     *
     * ## 归属只有一个可写的地方：`cards.accountId`
     *
     * ## 账单跟卡走（2026-09-26 明确）
     *
     * 卡搬了，它名下**未删除**的账单也要跟着改 `accountId`，否则账单页会把它们
     * 继续算在旧账户名下 —— 用户看到的就是「卡移走了，账单还赖在老账户里」。
     *
     * 只搬**这张卡自己的**账单（`cardId = cardId`）。同一账户里别人的账单不动：
     * 共享账户下多张卡各有各的账单，搬一张不该连坐。
     */
    suspend fun joinAccount(cardId: Long, accountId: Long): ShareAccountResult {
        val card = cardDao.getCardByIdOnce(cardId) ?: error("卡片不存在")
        require(card.cardType == CardType.CREDIT) { "只有信用卡能共用账单账户" }
        val account = dao.accountById(accountId) ?: error("账户不存在")
        if (card.accountId == accountId) {
            return ShareAccountResult(accountId, account.name, 0, 0, alreadyShared = true)
        }
        return database.withTransaction {
            val now = System.currentTimeMillis()
            val (moved, archived) = movePositionsInto(card, accountId, now)
            // 归属只有一个可写的地方：`cards.accountId`。
            cardDao.setAccountId(cardId, accountId, now)
            moveStatementsTo(cardId, accountId, now)
            ShareAccountResult(accountId, account.name, moved, archived, alreadyShared = false)
        }
    }

    /** 把这张卡**自己**的未删除账单改挂到 [accountId]；返回改动行数。 */
    suspend fun moveStatementsTo(cardId: Long, accountId: Long, now: Long): Int =
        database.creditCardStatementDao().moveCardStatementsToAccount(cardId, accountId, now)

    /**
     * 把一张卡**移出**它所在的共享账户，让它回到「自己一个账户」。
     *
     * ## 欠款怎么分
     *
     * 欠款是**账户级**的（`account_positions`），系统并不知道该按什么比例拆，
     * 所以必须由用户填「这张卡带走多少」——与关闭银行级统一账户（`disable`）同一
     * 个口径。填多少就带走多少，剩下的仍挂在原共享账户上：
     *
     * | 账户上的欠款 | 用户填带走 | 结果 |
     * | --- | --- | --- |
     * | 2287.71 | 0 | 不动：卡独立了，欠款仍记在共享账户 |
     * | 2287.71 | 1000 | 新账户 1000、共享账户剩 1287.71 |
     * | 2287.71 | 2287.71 | 新账户 2287.71、共享账户剩 0（**不是待配置**） |
     *
     * 带走的金额**不能超过**账户上的欠款（否则两个账户加起来比原来多，资产页会
     * 虚增），也不能在欠款尚未登记（amount 为 null）时填写——那时没有可拆的数。
     *
     * ## 归属
     *
     * 先给卡建自己的账户（账单日/还款日**沿用共享账户**：这些卡加入时就把日期让
     * 给了账户，读 `card.billingDay` 会拿到 null），再墓碑成员关系并把外键改指
     * 新账户。顺序不能反——外键先指过去的话，中间态里卡会指向一个还不存在的账户。
     */
    suspend fun detachFromShared(cardId: Long, takeOver: Map<String, Double>): DetachResult {
        return database.withTransaction {
            val now = System.currentTimeMillis()
            val card = cardDao.getCardByIdOnce(cardId) ?: error("卡片不存在")
            // 已注销的卡不再有「归哪个账户记账」这回事：移出会替它新建一个自有账户
            // 并把头寸搬过去，等于凭空复活一张死卡。界面已经不列它了，这里再挡一层。
            require(card.lifecycleStatus != Card.LIFECYCLE_CLOSED) {
                "「${card.institution}」的这张卡已经注销，不参与账户归属调整"
            }
            val sharedId = card.accountId ?: error("这张卡还没有结算账户")
            val shared = dao.accountById(sharedId) ?: error("账户不存在")
            // 银行级统一账户的成员**不逐张移出**：移出去等于把统一结算拆成
            // 一卡一账户，欠款与授信都会跟模式开关的口径打架。要拆先关统一结算。
            val bank = bankDao.getAllOnce().firstOrNull { it.code == shared.institutionCode }
            require(bank?.creditAccountMode != Bank.CARD_MODE_UNIFIED) {
                "「${shared.institutionName}」是银行级统一账户，成员不能单张移出；" +
                    "请到「银行管理」里关闭统一结算后再调整"
            }
            val balances = dao.balancesOf(sharedId)
            for ((currency, amount) in takeOver) {
                val currentMinor = balances.firstOrNull { it.currency == currency }?.amountMinor
                    ?: error("这个账户上没有 $currency 的欠款")
                require(amount >= 0.0 && amount.isFinite()) { "请输入 $currency 的转移金额" }
                require(minor(amount, currency) <= currentMinor) {
                    "带走金额不能超过账户上的 $currency 欠款 " +
                        Amount.toPlainString(currentMinor, currency)
                }
            }

            // ① 自有账户先建好（日期沿用共享账户）
            val ownName = FinancialAccount.defaultName(card.institution)
            val ownId = dao.insertAccount(
                FinancialAccount(
                    institutionCode = shared.institutionCode,
                    institutionName = shared.institutionName.ifBlank { card.institution },
                    name = ownName,
                    accountType = FinancialAccount.TYPE_CREDIT,
                    baseCurrency = card.baseCurrency,
                    billingDay = shared.billingDay,
                    repaymentDay = shared.repaymentDay,
                    status = FinancialAccount.STATUS_ACTIVE,
                    createdAt = now,
                    updatedAt = now,
                )
            )

            // ② 归属：外键改指新账户
            cardDao.setAccountId(cardId, ownId, now)

            // ③ 欠款：带走的写进新账户，原账户扣减
            val taken = mutableListOf<String>()
            for ((currency, amount) in takeOver) {
                val takeMinor = minor(amount, currency)
                if (takeMinor <= 0L) continue
                val balance = balances.first { it.currency == currency }
                val currentMinor = balance.amountMinor ?: 0L
                // 守恒：新账户 + 共享账户 = 原来的值，一「分」不多也不少。
                val remaining = currentMinor - takeMinor
                if (remaining == 0L) {
                    val settled = balance.copy(amountMinor = 0L, confirmed = true)
                    if (isSettledForeignDebt(settled, shared)) {
                        // 外币：按统一规则物理移除，不留 0（用户 2026-10-05 裁定）。
                        assets.writePosition(
                            accountId = sharedId,
                            positionType = AccountPosition.TYPE_DEBT,
                            currency = currency,
                            amountMinor = 0L,
                            confirmed = true,
                        )
                    } else {
                        // 本位币搬到 0：维持既有「留一条墓碑」的口径，
                        // 不在这里顺手改掉「本位币 0 该不该留」这件事。
                        assetDao.save(settled.copy(updatedAt = now, deletedAt = now))
                    }
                } else {
                    assetDao.save(balance.copy(amountMinor = remaining, updatedAt = now))
                }
                assetDao.save(
                    AccountPosition(
                        accountId = ownId,
                        positionType = AccountPosition.TYPE_DEBT,
                        currency = currency,
                        amountMinor = takeMinor,
                        confirmed = true,
                        label = balance.label,
                        updatedAt = now,
                        deletedAt = null,
                    )
                )
                taken += currency
            }

            DetachResult(
                cardId = cardId,
                newAccountId = ownId,
                newAccountName = ownName,
                takenCurrencies = taken,
                remainingCards = dao.cardIdsOfAccount(sharedId).size,
            )
        }
    }

    /**
     * 把卡名下账户上的头寸搬进 [targetAccountId]，返回 `(搬走条数, 归档条数)`。
     *
     * 最后一档刻意**不相加**：两张卡说的是同一笔账，相加等于把它算成两笔。
     * 两种去向都要把原行墓碑——搬走的那条已经在新账户上，被归档的那条按约定
     * 只留墓碑（不物理删除）。
     */
    private suspend fun movePositionsInto(
        card: Card,
        targetAccountId: Long,
        now: Long,
    ): Pair<Int, Int> {
        val sourceAccountId = card.accountId ?: return 0 to 0
        val sourceAccount = dao.accountById(sourceAccountId)
        var moved = 0
        var archived = 0
        for (position in assetDao.getPositionsOfAccount(sourceAccountId)) {
            val existing = assetDao.getOnce(
                targetAccountId, position.positionType, position.currency
            )
            val hasRealMoney = position.amountMinor != null && position.amountMinor != 0L
            if (existing == null && hasRealMoney) {
                assetDao.save(position.copy(accountId = targetAccountId, updatedAt = now))
                moved++
            } else if (existing != null && hasRealMoney) {
                archived++
            }
            if (isSettledForeignDebt(position, sourceAccount)) {
                // 已经还清的零外币欠款本来就该消失，搬走时顺手清掉而不是再留一条墓碑。
                assetDao.deletePosition(sourceAccountId, position.positionType, position.currency)
            } else {
                assetDao.save(position.copy(updatedAt = now, deletedAt = now))
            }
        }
        return moved to archived
    }

    /** 卡片的展示字段（卡名与卡组织在卡面上，界面层查不到）。 */
    private fun describeCard(
        card: Card,
        faces: Map<Long, List<CardFace>>,
    ): ManagedCard {
        val face = faces[card.id]?.firstOrNull()
        val tail = face?.cardNumber?.takeLast(4).orEmpty()
        return ManagedCard(
            cardId = card.id,
            title = face?.cardName?.takeIf { it.isNotBlank() } ?: card.institution,
            subtitle = buildList {
                if (tail.isNotBlank()) add("尾号 $tail")
                face?.cardOrganization?.name?.let { add(it) }
            }.joinToString(" · "),
        )
    }

    /**
     * 界面填的「元」→ 库里存的最小单位。HALF_UP，按币种精度。
     * 这里是**唯一**允许把 Double 金额收进库的地方。
     */
    private fun minor(value: Double, currency: String): Long =
        Amount.fromMajor(java.math.BigDecimal.valueOf(value), currency)

    // ---------------------------------------------------------------- 积分

    suspend fun pointsOf(bankCode: String): List<BankRewardPoint> = dao.pointsOfBank(bankCode)

    suspend fun savePoint(point: BankRewardPoint) {
        if (point.id == 0L) dao.insertPoint(point) else dao.updatePoint(point)
    }

    suspend fun deletePoint(point: BankRewardPoint) = dao.tombstonePoint(point.id, System.currentTimeMillis())
}
