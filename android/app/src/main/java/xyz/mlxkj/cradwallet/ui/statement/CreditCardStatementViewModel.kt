package xyz.mlxkj.cradwallet.ui.statement

import xyz.mlxkj.cradwallet.data.amount.Amount
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import xyz.mlxkj.cradwallet.data.currency.CurrencyCatalog
import xyz.mlxkj.cradwallet.data.entity.Card
import xyz.mlxkj.cradwallet.data.entity.CardFace
import xyz.mlxkj.cradwallet.data.entity.CardType
import xyz.mlxkj.cradwallet.data.entity.CreditCardStatement
import xyz.mlxkj.cradwallet.data.repository.CardRepository
import xyz.mlxkj.cradwallet.data.repository.BankRepository
import xyz.mlxkj.cradwallet.data.entity.Bank
import xyz.mlxkj.cradwallet.data.repository.CreditAccountRepository
import xyz.mlxkj.cradwallet.data.repository.UnifiedBillingBank
import xyz.mlxkj.cradwallet.data.repository.CreditCardStatementRepository
import javax.inject.Inject
import xyz.mlxkj.cradwallet.data.statement.StatementDates
import xyz.mlxkj.cradwallet.data.statement.statementOwnerId
import xyz.mlxkj.cradwallet.data.repository.PaymentResult
import xyz.mlxkj.cradwallet.notification.StatementReminderScheduler

/**
 * 新建 / 编辑账单时可选的「账单主体」。
 *
 * 一家银行开启了统一账户之后，**账单主体就是那个账户**，成员卡不再单独出现在选择器里：
 * 再按卡记一笔，同一个月会出现两张互相矛盾的账单，
 * 而还款提醒也会各推一次——这正是「统一」要消灭的东西。
 *
 * [cardId] 可以为空：账户级账单的主体是账户，**一张未注销的成员卡都没有时也必须能记账**
 * （卡全注销了，账户仍在出账）。此时账单行的出账卡留痕就是空。
 */
data class BillingSubject(
    val key: String,
    val accountId: Long?,
    val cardId: Long?,
    val institution: String,
    val cardName: String,
    val cardTail: String,
    val title: String,
    val subtitle: String,
    val billingDay: Int?,
    val repaymentDay: Int?,
    val currency: String,
    val isAccount: Boolean
)

@HiltViewModel
class CreditCardStatementViewModel @Inject constructor(
    private val repository: CreditCardStatementRepository,
    cardRepository: CardRepository,
    bankRepository: BankRepository,
    val reminderScheduler: StatementReminderScheduler,
    private val creditAccountRepository: CreditAccountRepository,
) : ViewModel() {

    /**
     * 统一账户：`accountId → 名称`，以及 `银行显示名 → 账户`。
     *
     * 账单的主体是账户，不是某张卡——列表与详情要显示账户名，
     * 新建账单时也要把账单挂到账户上，并沿用账户的统一账单日/还款日。
     */
    val unifiedAccountNames: StateFlow<Map<Long, String>> =
        creditAccountRepository.observeAccountNames()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    private val unifiedBanks: StateFlow<Map<String, UnifiedBillingBank>> =
        creditAccountRepository.observeBillingBanks()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())
    val statements: StateFlow<List<CreditCardStatement>> = repository.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    /**
     * 可记账的信用卡：未注销的都在（含暂停使用 / 已冻结）。
     *
     * 已注销卡片不允许再新增账单，所以不列出来；但暂停 / 冻结的卡账还要还，
     * 必须留在选择器里——否则编辑已有账单时找不到原卡，会被静默改成另一张卡。
     */
    val creditCards: StateFlow<List<Card>> = cardRepository.getOpenCardsByType(CardType.CREDIT)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    /**
     * 账单主体列表：统一账户排在最前，其余是仍按卡管理的信用卡。
     *
     * 已经并入统一账户的成员卡**不再单独列出**——它的账单就是账户的账单。
     */
    /**
     * 每张信用卡的主卡面（卡号、卡种名称、卡组织都在 [CardFace] 上，[Card] 不再有这些字段）。
     * 一次性用 [CardRepository.observeFacesOfMany] 把全部卡面查齐，列表里**不要**逐卡查库。
     */
    private val cardFaces: StateFlow<Map<Long, List<CardFace>>> =
        creditCards.flatMapLatest { cards ->
            if (cards.isEmpty()) flowOf(emptyMap())
            else cardRepository.observeFacesOfMany(cards.map { it.id })
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    /**
     * 卡 id → 展示名（卡种名称，拿不到卡面时退回发卡机构）。
     * 账单卡顶部的归属条「账户/卡种名称」用，从卡面取，不把字段塞回 [Card]。
     */
    val cardNames: StateFlow<Map<Long, String>> = combine(creditCards, cardFaces) { cards, faces ->
        cards.associate { card ->
            val name = faces[card.id]?.firstOrNull()?.cardName?.takeIf { it.isNotBlank() }
            card.id to (name ?: card.institution)
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    val billingSubjects: StateFlow<List<BillingSubject>> = combine(
        creditCards,
        creditAccountRepository.observeCardsInUnifiedAccounts(),
        creditAccountRepository.observeBillingBanks(),
        cardFaces
    ) { cards, unified, banks, faces ->
        val displayName: (Card) -> String = { c ->
            faces[c.id]?.firstOrNull()?.cardName?.takeIf { it.isNotBlank() } ?: c.institution
        }
        val tailOf: (Card) -> String = { c ->
            faces[c.id]?.firstOrNull()?.tailNumber?.takeIf { it.isNotBlank() } ?: ""
        }
        val subjects = mutableListOf<BillingSubject>()
        // 账户 → 仍在用的成员卡。成员卡只用来提供「出账卡留痕」，**不决定账户主体是否存在**。
        val grouped = linkedMapOf<Long, MutableList<Card>>()
        unified.forEach { (cardId, info) ->
            val card = cards.firstOrNull { it.id == cardId } ?: return@forEach
            grouped.getOrPut(info.accountId) { mutableListOf() }.add(card)
        }
        // 遍历**账户**而不是成员卡：某张卡注销、全部卡都被移出时，账户仍然是一个可记账的
        // 账单主体。以前这里是遍历 grouped，卡一注销账户主体就跟着消失——
        // 用户看到的就是「账单还在，却再也记不了新的一期」。
        banks.entries.sortedBy { it.value.accountName }.forEach { (bankName, info) ->
            val memberCards = grouped[info.accountId].orEmpty()
            val representative = memberCards.minByOrNull { it.id }
            subjects += BillingSubject(
                key = "account-${info.accountId}",
                accountId = info.accountId,
                cardId = representative?.id,
                institution = bankName,
                cardName = representative?.let(displayName).orEmpty(),
                cardTail = representative?.let(tailOf).orEmpty(),
                title = info.accountName,
                subtitle = if (memberCards.isEmpty()) {
                    "$bankName · 统一结算（暂无在用卡片）"
                } else {
                    "${memberCards.size} 张卡统一结算 · $bankName"
                },
                billingDay = info.billingDay,
                repaymentDay = info.repaymentDay,
                currency = representative?.baseCurrency ?: "CNY",
                isAccount = true
            )
        }
        cards.filter { it.id !in unified }.forEach { card ->
            val name = displayName(card)
            val tail = tailOf(card)
            subjects += BillingSubject(
                key = "card-${card.id}",
                accountId = null,
                cardId = card.id,
                institution = card.institution,
                cardName = name,
                cardTail = tail,
                title = "${card.institution} $name",
                subtitle = if (tail.isNotBlank()) "尾号$tail" else card.institution,
                billingDay = card.billingDay,
                repaymentDay = card.repaymentDay,
                currency = card.baseCurrency,
                isAccount = false
            )
        }
        subjects.sortedWith(compareBy({ !it.isAccount }, { it.title }))
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val banks: StateFlow<List<Bank>> = bankRepository.getAllBanks()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val remindersEnabled = reminderScheduler.enabled
    val payments = repository.observePayments().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun setRemindersEnabled(enabled: Boolean) = reminderScheduler.setEnabled(enabled)

    fun save(
        subject: BillingSubject,
        existing: CreditCardStatement?,
        date: Long,
        month: String,
        currency: String,
        amountMinor: Long,
        notes: String,
        minimumPayment: Long? = null,
        onResult: (String?) -> Unit
    ) {
        viewModelScope.launch {
            runCatching {
                // 统一账户同一个月同一种币种只允许有一条账单——
                // 历史账单可能挂在任意一个成员卡上（旧数据迁移的痕迹），
                // 命中就直接转成交给用户在编辑那一条，而不是再插一条互相矛盾的账单。
                val normalizedCurrency = CurrencyCatalog.normalize(currency)
                val recorded = existing ?: subject.accountId?.let { accountId ->
                    // 只认同**账户级**的那一条：按卡管理的账单即便挂在同一个账户上，
                    // 也不能被「账户主体」这次保存静默改写。
                    repository.statementsOfAccount(accountId).firstOrNull {
                        it.billingMonth == month && it.currency == normalizedCurrency
                    }
                }
                // 清掉同 (卡, 月, 币种) 上遗留的墓碑账单行，**必须在写入之前**。
                //
                // 必要性：唯一索引 `(cardId, billingMonth, currency)` 不认识墓碑，
                // 「删掉 → 想重新记一条」会撞 `UNIQUE constraint failed`（用户看到的是
                // 「删了之后再也建不回来」）。账单早已改为真删除，但**改动之前**被墓碑化的行
                // 还躺在表里占位，老库必须有这一道清理才能恢复正常。
                //
                // 清理范围要盖住「这次可能写到的所有卡片」：
                // - 编辑既有账单 → 只可能是它自己的 cardId；
                // - 统一账户 → 代表卡只是「成员里 id 最小的一张」，历史账单却可能挂在
                //   任意成员卡上（招商银行个人消费账户代表卡是 12，墓碑却可能落在 13），
                //   所以要按账户成员逐张清，只清代表卡会漏掉真正占位的那一行；
                // - 其余情况 → subject.cardId 就是落点。
                val purgeCardIds = buildSet {
                    recorded?.cardId?.let { add(it) }
                    subject.cardId?.let { add(it) }
                    val accountId = recorded?.accountId ?: subject.accountId
                    if (accountId != null) {
                        // 在用成员卡 + **已注销的历史成员**：墓碑行不认识「卡是否注销」，
                        // 只清在用的会让真正占位的那一行漏网（招商银行那组就是）。
                        creditAccountRepository.activeMembers(accountId).forEach { add(it.id) }
                        creditAccountRepository.historicMembers(accountId).forEach { add(it.id) }
                    }
                }
                repository.purgeTombstoned(purgeCardIds, month, normalizedCurrency)
                // 账户级账单：`cardId` 可能是空，唯一索引对空值不生效，
                // 同月同币种只能靠这里先清墓碑、再靠下面的「已有账单」检查去重。
                val subjectType = if (subject.isAccount) {
                    CreditCardStatement.SUBJECT_ACCOUNT
                } else {
                    CreditCardStatement.SUBJECT_CARD
                }
                val ownerForPurge = recorded?.accountId ?: subject.accountId
                if ((recorded?.isAccountLevel ?: subject.isAccount) && ownerForPurge != null) {
                    repository.purgeTombstonedInAccount(ownerForPurge, month, normalizedCurrency)
                }
                // 这张卡所属的统一账户：没有在主体里显式选择时（例如旧数据兜底）也认它。
                // CardWallet：账单必须有账户归属。选不到就直接报错交给界面，
                // 不静默挂到「某张卡」上——那正是历史账单归属会漂的原因。
                //
                // 归属由 StatementOwnership 裁定：**编辑既有账单绝不改写它的账户**。
                // 账单主体是账户，而账户下的成员卡随时可能被搬走/接入；
                // 若每次保存都取「卡片现在的账户」，从另一个账户打开同一张卡的账单
                // （账单列表按卡筛选时很常见）保存一下，这笔账单就改姓了——
                // 长城万事达金卡数字版的账单被记到「中国银行个人消费账户」名下
                // 就是这么来的。
                val owner = statementOwnerId(
                    hasExisting = recorded != null,
                    recordedAccountId = recorded?.accountId,
                    subjectAccountId = subject.accountId,
                    cardAccountId = subject.cardId?.let { creditAccountRepository.accountOfCard(it)?.id }
                )
                // 已还进度原样带过（否则一次改名就把部分还款的进度清零），
                // 但结清状态必须按新的金额重新推导：直接沿用旧 status 会让状态和金额互相矛盾——
                // 金额调小后待还已经是 0 却仍标着未还清，日历就会一直提示「已逾期」。
                val carriedPaid = recorded?.paidAmountMinor ?: 0L
                val settled = carriedPaid >= amountMinor
                repository.upsert(CreditCardStatement(
                    id = recorded?.id ?: 0,
                    // 编辑既有账单时不改写主体类型与出账卡留痕；
                    // 新建则按用户选的主体写（账户主体 = ACCOUNT）。
                    cardId = recorded?.cardId ?: subject.cardId,
                    accountId = owner,
                    subjectType = recorded?.subjectType ?: subjectType,
                    cardNameSnapshot = recorded?.cardNameSnapshot ?: subject.cardName,
                    institutionSnapshot = recorded?.institutionSnapshot ?: subject.institution,
                    cardTailSnapshot = recorded?.cardTailSnapshot ?: subject.cardTail,
                    billingMonth = month,
                    statementDate = date,
                    currency = normalizedCurrency,
                    amountMinor = amountMinor,
                    notes = notes.trim(),
                    status = if (settled) CreditCardStatement.STATUS_PAID else CreditCardStatement.STATUS_UNPAID,
                    dueDate = StatementDates.dueDate(
                        date,
                        subject.billingDay ?: recorded?.let { null },
                        subject.repaymentDay
                    ),
                    paidAt = if (settled) recorded?.paidAt else null,
                    debtAdjustmentStatus = recorded?.debtAdjustmentStatus ?: "NONE",
                    debtAdjustedAmountMinor = recorded?.debtAdjustedAmountMinor ?: 0L,
                    // 编辑既有账单时必须原样带过已还进度与最低还款额，
                    // 否则一次改名就会把「部分还款」的进度清零。
                    paidAmountMinor = carriedPaid,
                    minimumPaymentMinor = minimumPayment,
                    createdAt = recorded?.createdAt ?: System.currentTimeMillis()
                ))
            }.onSuccess { onResult(null) }
                .onFailure { onResult(if (it.message?.contains("UNIQUE") == true) "该卡本月已有相同币种账单" else "保存失败：${it.message ?: "未知错误"}") }
        }
    }

    fun delete(id: Long) = viewModelScope.launch { repository.deleteById(id) }

    fun markPaid(id: Long, adjustDebt: Boolean, onResult: (String?) -> Unit) = viewModelScope.launch {
        when (val result = repository.markPaid(id, adjustDebt)) {
            is PaymentResult.Success -> onResult(null)
            is PaymentResult.Error -> onResult(result.message)
        }
    }

    fun recordPayment(id: Long, amountMinor: Long, adjustDebt: Boolean, onResult: (String?) -> Unit) = viewModelScope.launch {
        when (val result = repository.recordPayment(id, amountMinor, adjustDebt)) {
            is PaymentResult.Success -> onResult(null)
            is PaymentResult.Error -> onResult(result.message)
        }
    }

    /** 撤销（冲正）单笔还款：账、负债、审计信息在同一个事务里一起回退。 */
    fun reversePayment(paymentId: Long, reason: String, onResult: (String?) -> Unit) = viewModelScope.launch {
        when (val result = repository.reversePayment(paymentId, reason)) {
            is PaymentResult.Success -> onResult(null)
            is PaymentResult.Error -> onResult(result.message)
        }
    }
}
