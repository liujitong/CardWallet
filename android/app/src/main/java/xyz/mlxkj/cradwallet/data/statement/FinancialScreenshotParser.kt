package xyz.mlxkj.cradwallet.data.statement

import java.math.BigDecimal

enum class ScreenshotEntryKind { DEBIT_BALANCE, CREDIT_DEBT, INVESTMENT }

enum class ScreenshotSource(val displayName: String) {
    UNIONPAY("云闪付"), BOC("中国银行"), ICBC("中国工商银行"), CMB("招商银行"), UNKNOWN("银行截图")
}

/** OCR 之后的统一财务条目。金额保持十进制文本，直到仓库落库前都不经过 Double 运算。 */
data class FinancialScreenshotEntry(
    val kind: ScreenshotEntryKind,
    val source: ScreenshotSource,
    val bankLabel: String,
    val prefix: String = "",
    val suffix: String = "",
    val amount: BigDecimal,
    val currency: String = "CNY",
    val productName: String = ""
) {
    val masked: String get() = when {
        suffix.isEmpty() -> ""
        prefix.isEmpty() -> "****$suffix"
        else -> "$prefix****$suffix"
    }
}

/**
 * 云闪付及银行 App 账户页解析器。先判定页面，再按页面稳定语义解析，避免把总资产、广告数字、
 * 卡号或分类小计误当成一笔可写入金额。无法明确归属的数字一律丢弃。
 */
object FinancialScreenshotParser {
    private val card = Regex("""(\d{4,8})\D{2,10}(\d{4})""")
    private val digitsOnly = Regex("""^\d{4,8}$""")
    private val amount = Regex("""-?\d{1,3}(?:,\d{3})*\.\d{1,2}|-?\d+\.\d{1,2}""")

    fun parse(lines: List<String>): List<FinancialScreenshotEntry> {
        val clean = lines.map(::normalize).filter(String::isNotBlank)
        if (clean.isEmpty()) return emptyList()
        val joined = clean.joinToString("|")
        return when {
            joined.contains("云闪付") || joined.contains("可查询储蓄卡数") || joined.contains("可用余额总计") ->
                QuickPassParser.parse(lines).map {
                    FinancialScreenshotEntry(ScreenshotEntryKind.DEBIT_BALANCE, ScreenshotSource.UNIONPAY,
                        it.bankLabel, it.prefix, it.suffix, it.available)
                }
            joined.contains("我的账户") && joined.contains("人民币余额") -> parseCardBlocks(clean, ScreenshotSource.ICBC)
            joined.contains("中行卡") || (joined.contains("账户总览") && joined.contains("账面余额")) ->
                parseCardBlocks(clean, ScreenshotSource.BOC)
            joined.contains("朝朝宝") || (joined.contains("活钱") && joined.contains("理财")) -> parseCmbInvestments(clean)
            else -> parseCardBlocks(clean, ScreenshotSource.UNKNOWN)
        }.distinctBy { listOf(it.kind.name, it.prefix, it.suffix, it.productName, it.amount.toPlainString()).joinToString(":") }
    }

    private fun parseCardBlocks(lines: List<String>, source: ScreenshotSource): List<FinancialScreenshotEntry> {
        val anchors = cardAnchors(lines)
        return anchors.mapNotNull { anchor ->
            val index = anchor.index
            val end = anchors.firstOrNull { it.index > index }?.index ?: lines.size
            val block = lines.subList(index, minOf(end, index + 10))
            val prefix = anchor.prefix
            val suffix = anchor.suffix
            val cardContext = (lines.subList(maxOf(0, index - 2), index + 1) + block.take(3)).joinToString("|")
            val bank = when (source) {
                ScreenshotSource.BOC -> "中国银行"
                ScreenshotSource.ICBC -> "中国工商银行"
                else -> cleanBank(lines[index].substringBefore(prefix))
            }
            val debt = cardContext.contains("信用卡") || block.any { row ->
                listOf("欠款", "应还", "已用额度").any(row::contains)
            }
            val labeled = labeledAmount(block) ?: return@mapNotNull null
            val isDebt = debt || labeled.signum() < 0
            // 工行信用卡以负数展示欠款；库内约定欠款正存。明确的正余额信用卡可能是溢缴款，
            // 页面没有足够语义时不猜，留给用户手工处理。
            if (source == ScreenshotSource.ICBC && debt && labeled.signum() > 0) return@mapNotNull null
            FinancialScreenshotEntry(
                kind = if (isDebt) ScreenshotEntryKind.CREDIT_DEBT else ScreenshotEntryKind.DEBIT_BALANCE,
                source = source,
                bankLabel = bank,
                prefix = prefix,
                suffix = suffix,
                amount = labeled.abs()
            )
        }
    }

    private data class CardAnchor(val index: Int, val prefix: String, val suffix: String)

    /** 银行 App 常把“前四位 / 星号 / 后四位”拆成多个 Text.Line，按相邻行安全重组。 */
    private fun cardAnchors(lines: List<String>): List<CardAnchor> {
        val found = mutableListOf<CardAnchor>()
        lines.forEachIndexed { index, line ->
            card.find(line)?.let { found += CardAnchor(index, it.groupValues[1], it.groupValues[2]) }
            if (line.any { it == '*' || it == '米' } && line.takeLast(4).all(Char::isDigit)) {
                val prefixAt = ((index - 2)..(index + 2)).filter { it in lines.indices && it != index }
                    .firstOrNull { digitsOnly.matches(lines[it]) }
                if (prefixAt != null) found += CardAnchor(maxOf(index, prefixAt), lines[prefixAt], line.takeLast(4))
            }
            if (digitsOnly.matches(line)) {
                val suffixAt = (index + 1..minOf(lines.lastIndex, index + 2))
                    .firstOrNull { digitsOnly.matches(lines[it]) }
                if (suffixAt != null && lines.subList(suffixAt, minOf(lines.size, suffixAt + 8))
                        .any { it.contains("余额") || it.contains("余額") || it.contains("余颜") }) {
                    val maskFollows = lines.subList(suffixAt + 1, minOf(lines.size, suffixAt + 3))
                        .any { candidate -> candidate.any { it == '*' || it == '米' } }
                    found += if (maskFollows) CardAnchor(suffixAt, lines[suffixAt], line.takeLast(4))
                    else CardAnchor(suffixAt, line, lines[suffixAt].takeLast(4))
                }
            }
        }
        return found.distinctBy { "${it.prefix}:${it.suffix}" }.sortedBy(CardAnchor::index)
    }

    private fun labeledAmount(block: List<String>): BigDecimal? {
        val labels = listOf(
            "可用余额", "账面余额", "账面余額", "账面东额",
            "实时余额", "实时余額", "实时余颜",
            "人民币余额", "人民币余額", "人民币余颜",
            // 通用银行账户页兜底：仍然要求金额与卡号处于同一块并带明确标签。
            "账户余额", "当前余额", "活期余额", "可用金额",
            "本期欠款", "当前欠款", "应还金额", "剩余应还"
        )
        block.forEachIndexed { index, line ->
            val label = labels.firstOrNull(line::contains) ?: return@forEachIndexed
            valueAfter(line, label)?.let { return it }
            for (previous in maxOf(0, index - 2) until index) {
                amount.find(block[previous])?.value?.toDecimal()?.let { return it }
            }
            for (next in index + 1..minOf(block.lastIndex, index + 2)) {
                amount.find(block[next])?.value?.toDecimal()?.let { return it }
            }
        }
        return null
    }

    private fun parseCmbInvestments(lines: List<String>): List<FinancialScreenshotEntry> {
        val names = lines.mapIndexedNotNull { index, line ->
            when {
                line == "朝朝宝" -> index to line
                line.length >= 6 && line.contains("理财") && !line.startsWith("理财") && !line.contains("投资") -> index to line
                else -> null
            }
        }
        return names.mapNotNull { (index, name) ->
            val nearby = lines.subList(index + 1, minOf(lines.size, index + 5))
            val value = nearby.firstNotNullOfOrNull { line ->
                if (line.contains("收益") || line.contains("年化")) null else amount.find(line)?.value?.toDecimal()
            } ?: return@mapNotNull null
            FinancialScreenshotEntry(
                kind = ScreenshotEntryKind.INVESTMENT,
                source = ScreenshotSource.CMB,
                bankLabel = "招商银行",
                amount = value.abs(),
                productName = name
            )
        }
    }

    private fun valueAfter(line: String, label: String): BigDecimal? {
        val at = line.indexOf(label)
        return if (at < 0) null else amount.find(line.substring(at + label.length))?.value?.toDecimal()
    }

    private fun String.toDecimal(): BigDecimal? = replace(",", "").toBigDecimalOrNull()
    private fun cleanBank(value: String) = value.replace(Regex("""[^\p{L}]"""), "").take(16)

    private fun normalize(line: String): String = buildString(line.length) {
        line.forEach { ch -> append(when (ch) {
            in '０'..'９' -> '0' + (ch - '０')
            '＊' -> '*'
            '，' -> ','
            '。' -> '.'
            '−', '—' -> '-'
            else -> ch
        }) }
    }.replace(Regex("""\s+"""), "")
}
