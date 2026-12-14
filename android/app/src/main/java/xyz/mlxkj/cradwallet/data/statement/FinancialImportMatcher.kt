package xyz.mlxkj.cradwallet.data.statement

import xyz.mlxkj.cradwallet.data.amount.Amount
import xyz.mlxkj.cradwallet.data.currency.CurrencyCatalog
import xyz.mlxkj.cradwallet.data.entity.AccountPosition
import xyz.mlxkj.cradwallet.data.entity.Bank
import xyz.mlxkj.cradwallet.data.entity.Card
import xyz.mlxkj.cradwallet.data.entity.CardFace
import xyz.mlxkj.cradwallet.data.entity.CardType
import xyz.mlxkj.cradwallet.data.entity.Investment

enum class FinancialImportStatus {
    READY,
    UNCHANGED,

    /** 卡号在库里找不到对应卡片（截图里的卡本地没有）。 */
    NO_TARGET,

    /** 卡号对上了不止一个候选，**不猜**。 */
    AMBIGUOUS,

    /** 卡号对上了，但卡种与截图的含义相反（借记卡余额 vs 信用卡欠款）。 */
    WRONG_CARD_TYPE,

    /** 多条记录指向同一个账户同一币种，但金额互相矛盾。 */
    CONFLICT
}

data class FinancialImportRow(
    val entry: FinancialScreenshotEntry,
    val card: Card? = null,
    val account: AccountPosition? = null,
    val investment: Investment? = null,
    /** 匹配到的卡面卡名（来自 [CardFace]）；无匹配或匹配失败时为空白字符串。 */
    val cardName: String = "",
    /**
     * 展示用的银行名。
     *
     * 匹配成功时优先用**库里的标准机构名**（[Card.institution]），截图原文只做兜底；
     * 未匹配的记录保留（有限归一化后的）原文，并明确标出「未匹配」。
     */
    val bankDisplay: String = "",
    val status: FinancialImportStatus,
    val selected: Boolean
) {
    val willUpdate get() = status == FinancialImportStatus.READY && selected
    val targetName get() = when (entry.kind) {
        ScreenshotEntryKind.INVESTMENT -> investment?.notes.orEmpty().ifBlank { entry.productName }
        else -> (card?.institution?.let { "$it · " } ?: "") + cardName
    }
    val currentAmount get() = investment?.principal ?: account?.amount
}

/**
 * 统一匹配卡余额、信用卡欠款和银行理财。银行名只辅助展示与理财匹配，
 * 卡片始终以**卡号**为准。
 *
 * [faces] **必须传实际卡面**：卡号在 `card_faces` 上（`Card` 没有卡号字段），
 * 漏传就是「识别到了记录却一张卡也匹配不上」——所以它是必需参数，不给默认值。
 */
fun matchFinancialEntries(
    entries: List<FinancialScreenshotEntry>,
    cards: List<Card>,
    accounts: List<AccountPosition>,
    investments: List<Investment>,
    banks: List<Bank>,
    faces: List<CardFace>,
): List<FinancialImportRow> {
    val cardsById = cards.associateBy { it.id }
    val rows = entries.map { entry ->
        if (entry.kind == ScreenshotEntryKind.INVESTMENT) {
            matchInvestment(entry, investments, banks)
        } else {
            matchCard(entry, cardsById, accounts, faces, banks)
        }
    }
    return dedupeSameTarget(rows)
}

/**
 * 同一**真实目标**（账户 + 头寸类型 + 币种）出现多条记录时**只留一条**。
 *
 * 两张卡面指向同一个共享账户、或同一张卡有两个卡面时，截图里就是两条记录；
 * 逐条写入会把同一笔钱写进同一个头寸两遍。金额相同的留第一条，
 * 金额不同的**不猜**——整组标成 [FinancialImportStatus.CONFLICT] 交给用户。
 */
private fun dedupeSameTarget(rows: List<FinancialImportRow>): List<FinancialImportRow> {
    val grouped = rows.mapIndexedNotNull { index, row -> targetKey(row)?.let { it to index } }
        .groupBy({ it.first }, { it.second })
    val dropped = mutableSetOf<Int>()
    val conflicted = mutableSetOf<Int>()
    for (indexes in grouped.values) {
        if (indexes.size < 2) continue
        val amounts = indexes.map { rows[it].entry.amount.stripTrailingZeros() }.distinct()
        if (amounts.size == 1) dropped += indexes.drop(1) else conflicted += indexes
    }
    return rows.mapIndexedNotNull { index, row ->
        when {
            index in dropped -> null
            index in conflicted -> row.copy(status = FinancialImportStatus.CONFLICT, selected = false)
            else -> row
        }
    }
}

/** 真实目标键：同一个账户上的同一条头寸。没有落到真实账户上的行不参与去重。 */
private fun targetKey(row: FinancialImportRow): String? {
    if (row.entry.kind == ScreenshotEntryKind.INVESTMENT) return null
    val account = row.account ?: return null
    if (row.card == null || account.accountId <= 0L) return null
    return "${account.accountId}|${account.positionType}|${CurrencyCatalog.normalize(account.currency)}"
}

private fun matchCard(
    entry: FinancialScreenshotEntry,
    cardsById: Map<Long, Card>,
    accounts: List<AccountPosition>,
    faces: List<CardFace>,
    banks: List<Bank>,
): FinancialImportRow {
    val bankDisplay = resolveBankLabel(entry.bankLabel, banks)
    // 卡号证据分两级：前几位 + 后四位都吻合才算 `exact`。
    // **给了前缀就必须吻合**——只看后四位会把「尾号一样、前缀不同」的另一张卡
    // 静默认成同一张。只有截图没给足前缀（`entry.prefix` 为空）时才退化成尾号匹配，
    // 而那时 [CardFace.numberMatches] 本身就不会再要求前缀。
    val candidates = faces.filter { it.numberMatches(entry, requirePrefix = true) }
    val expectedType = if (entry.kind == ScreenshotEntryKind.CREDIT_DEBT) CardType.CREDIT else CardType.DEBIT
    val typed = candidates.filter { cardsById[it.cardId]?.cardType == expectedType }
    if (typed.size > 1) {
        return FinancialImportRow(entry, bankDisplay = bankDisplay,
            status = FinancialImportStatus.AMBIGUOUS, selected = false)
    }
    val targetFace = typed.singleOrNull()
        ?: return FinancialImportRow(
            entry,
            card = candidates.singleOrNull()?.let { cardsById[it.cardId] },
            cardName = candidates.singleOrNull()?.cardName ?: "",
            bankDisplay = bankDisplay,
            status = if (candidates.isEmpty()) FinancialImportStatus.NO_TARGET
            else FinancialImportStatus.WRONG_CARD_TYPE,
            selected = false
        )
    val card = cardsById[targetFace.cardId]
    // 截图导入的是什么决定写哪一类头寸：信用卡欠款 → DEBT，借记卡余额 → DEPOSIT。
    val positionType = if (expectedType == CardType.CREDIT) {
        AccountPosition.TYPE_DEBT
    } else {
        AccountPosition.TYPE_DEPOSIT
    }
    val ownAccount = card?.accountId
    val account = if (ownAccount != null) {
        accounts.firstOrNull {
            it.accountId == ownAccount &&
                it.positionType == positionType &&
                CurrencyCatalog.normalize(it.currency) == CurrencyCatalog.normalize(entry.currency)
        }
    } else {
        null
    } ?: AccountPosition(
        accountId = card?.accountId ?: -1L,
        positionType = positionType,
        label = "${card?.institution ?: entry.bankLabel} · ${targetFace.cardName} 尾号${targetFace.tailNumber}",
        currency = entry.currency,
        amountMinor = null,
        confirmed = false,
        updatedAt = card?.updatedAt ?: 0L
    )
    val entryMinor = Amount.fromMajor(entry.amount, entry.currency)
    val unchanged = account.confirmed && account.amountMinor == entryMinor
    return FinancialImportRow(
        entry,
        card,
        account,
        cardName = targetFace.cardName,
        bankDisplay = card?.institution?.takeIf { it.isNotBlank() } ?: bankDisplay,
        status = if (unchanged) FinancialImportStatus.UNCHANGED else FinancialImportStatus.READY,
        selected = !unchanged
    )
}

private fun matchInvestment(
    entry: FinancialScreenshotEntry,
    investments: List<Investment>,
    banks: List<Bank>
): FinancialImportRow {
    val display = resolveBankLabel(entry.bankLabel, banks)
    val normalizedName = normalizeName(entry.productName)
    val bankNeedle = normalizeName(entry.bankLabel).removePrefix("中国")
    val matches = investments.filter {
        !it.settled && normalizeName(it.notes) == normalizedName &&
            (bankNeedle.isBlank() || normalizeName(it.bankName).contains(bankNeedle))
    }
    if (matches.size > 1) {
        return FinancialImportRow(entry, bankDisplay = display,
            status = FinancialImportStatus.AMBIGUOUS, selected = false)
    }
    val existing = matches.singleOrNull()
    if (existing != null) {
        val unchanged = existing.costMinor == Amount.fromMajor(entry.amount, entry.currency)
        return FinancialImportRow(entry, investment = existing, bankDisplay = display,
            status = if (unchanged) FinancialImportStatus.UNCHANGED else FinancialImportStatus.READY,
            selected = !unchanged)
    }
    val bank = banks.firstOrNull {
        normalizeName(it.displayName).contains(normalizeName(entry.bankLabel)) ||
            normalizeName(entry.bankLabel).contains(normalizeName(it.displayName).removePrefix("中国"))
    }
    val placeholder = Investment(
        bankCode = bank?.code.orEmpty(),
        bankName = bank?.displayName ?: display,
        costMinor = Amount.fromMajor(entry.amount, entry.currency),
        currency = entry.currency,
        notes = entry.productName
    )
    return FinancialImportRow(entry, investment = placeholder, bankDisplay = display,
        status = FinancialImportStatus.READY, selected = true)
}

private fun CardFace.numberMatches(entry: FinancialScreenshotEntry, requirePrefix: Boolean): Boolean {
    val digits = cardNumber.filter(Char::isDigit)
    if (digits.length < 4 || !digits.endsWith(entry.suffix)) return false
    return !requirePrefix || entry.prefix.isEmpty() || digits.startsWith(entry.prefix)
}

/** OCR 常把简体理财名称识别成繁体；这里只做确定的一对一字形归一化，不做模糊猜词。 */
internal fun normalizeFinancialName(value: String): String = buildString(value.length) {
    value.forEach { ch ->
        append(when (ch) {
            '財' -> '财'; '銀' -> '银'; '額' -> '额'; '寶' -> '宝'; '興' -> '兴'
            '號' -> '号'; '萬' -> '万'; '長' -> '长'; '國' -> '国'; '業' -> '业'
            '產' -> '产'; '資' -> '资'; '險' -> '险'; '證' -> '证'; '穩' -> '稳'
            else -> ch
        })
    }
}.replace(Regex("""[\s·•()（）]"""), "").lowercase()

private fun normalizeName(value: String) = normalizeFinancialName(value)

/**
 * 截图里的银行名 → **展示**用名称。
 *
 * 只做两步**有限且确定**的处理，既不新增模糊词库，也**不参与卡片匹配**
 * （卡号才是证据，OCR 出来的银行名不能替代它）：
 *
 * 1. 剔除圈号/序号与排版符号，繁体字形归一（复用 [normalizeFinancialName] 的字形表）；
 * 2. 归一化结果如果包含应用里**已知的机构名**（先挑最长的），就用库里的标准名；
 *    包含不上再退一步做**顺序包含**（子序列）判定，同样只认最长的那个。
 *    两者都不成立就原样返回归一化结果——未匹配的记录保留原文更诚实。
 */
internal fun resolveBankLabel(raw: String, banks: List<Bank>): String {
    val cleaned = raw.filterNot { it in CIRCLE_NUMERALS }.trim()
    if (cleaned.isBlank()) return ""
    val key = normalizeFinancialName(cleaned)
    if (key.isEmpty()) return cleaned
    val known = banks.map { it.displayName }
        .filter { it.isNotBlank() }
        .distinct()
        .sortedByDescending { it.length }
    known.firstOrNull { key.contains(normalizeFinancialName(it)) }?.let { return it }
    return known.firstOrNull { isSubsequence(normalizeFinancialName(it), key) } ?: cleaned
}

/** `needle` 的字符是否按顺序出现在 [haystack] 里（不要求连续）。 */
private fun isSubsequence(needle: String, haystack: String): Boolean {
    if (needle.length < 3) return false
    var at = 0
    for (ch in haystack) {
        if (at < needle.length && ch == needle[at]) at++
        if (at == needle.length) return true
    }
    return false
}
