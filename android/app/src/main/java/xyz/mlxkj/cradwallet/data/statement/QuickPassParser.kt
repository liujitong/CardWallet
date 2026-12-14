package xyz.mlxkj.cradwallet.data.statement

import java.math.BigDecimal

/**
 * 从云闪付「余额查询」截图里解析出的一条记录。
 *
 * @param bankLabel 截图里写的银行名，如「工商银行」（**是截图的原文，不是应用里的银行名**）
 * @param prefix 卡号前几位，如 `6212`；截图没给够位数时可能为空
 * @param suffix 卡号后四位，如 `0487`——匹配卡片时最可靠的依据
 * @param available 可用余额。云闪付同时给「可用余额」和「账面余额」，这里**只取可用余额**
 *   （截图顶部的合计正好等于各行可用余额之和，说明它才是主口径）。
 *   **刻意用 [BigDecimal] 而不是 `Double`**：识别出来的就是十进制文本，
 *   中间过一次二进制浮点再转回来是没必要的取整风险（`0.1` 类金额尤其明显）。
 */
data class QuickPassEntry(
    val bankLabel: String,
    val prefix: String,
    val suffix: String,
    val available: BigDecimal
) {
    /** 展示用，如 `6212****0487`。 */
    val masked: String get() = if (prefix.isEmpty()) "****$suffix" else "$prefix****$suffix"
}

/**
 * 云闪付截图的文字解析。**纯函数，不依赖 Android**，可直接用 JVM 单测覆盖。
 *
 * 输入是 OCR 出来的文本行，输出是每条储蓄卡的可用余额。
 *
 * 为什么按「行」而不是按坐标解析：ML Kit 会把同一视觉行的内容放进同一个 `Text.Line`，
 * 而这个界面的版式正好是「银行 + 卡号」一行、「可用余额 + 金额」一行，
 * 按行处理既够用，又不用把识别框坐标一路传进来。
 *
 * 解析策略（**刻意宽松**，因为截图的版式会随云闪付版本变）：
 * 1. 先找形如 `6212****0487` 的卡号行——这是唯一的锚点；
 * 2. 从锚点往后最多看 [LOOKAHEAD] 行，找含「可用余额」的那一行取金额；
 * 3. 银行名取卡号左边那一段；如果识别把它单独放了一行，就往前回看一行补上；
 * 4. 找不到金额就**跳过这一条**，绝不猜一个数出来。
 */
object QuickPassParser {

    /** 卡号在截图里被掩码成 `6212****0487`：前若干位 + 掩码字符 + 后四位。 */
    // 中文模型偶尔把遮罩星号认成“米/中”等汉字，因此中段接受 2–8 个非数字字符；
    // 两端仍必须是至少四位前缀和恰好四位后缀，避免把普通文案当卡号。
    private val CARD = Regex("""(\d{4,8})\D{2,8}(\d{4})""")

    /**
     * 金额：允许千分位逗号，**必须带小数**。
     *
     * 这个限制很重要——不带小数点的数字会把「可查询储蓄卡数: 6」、
     * 卡号前缀这类噪声也当成金额吸进来。
     */
    private val AMOUNT = Regex("""\d{1,3}(?:,\d{3})*\.\d{1,2}|\d+\.\d{1,2}""")

    /** 卡号锚点往后最多看几行找余额。 */
    private const val LOOKAHEAD = 4

    /** 「可用余额」的几种可能写法。 */
    private val AVAILABLE_LABELS = listOf("可用余额", "可用金额", "可用额度")

    fun parse(lines: List<String>): List<QuickPassEntry> {
        val normalized = lines.map { normalize(it) }
        val result = mutableListOf<QuickPassEntry>()

        normalized.forEachIndexed { index, line ->
            val card = CARD.find(line) ?: return@forEachIndexed
            val prefix = card.groupValues[1]
            val suffix = card.groupValues[2].filter { it.isDigit() }

            val bank = bankLabelOf(normalized, index, card.range.first)
            val available = availableBalanceAfter(normalized, index) ?: return@forEachIndexed

            result += QuickPassEntry(bank, prefix, suffix, available)
        }
        return result
    }

    /**
     * 从 [from] 往后找这一条卡的可用余额。
     *
     * 遇到下一个卡号锚点就停下——说明这张卡根本没给余额，继续往后找会把下一张卡的
     * 余额安到这张头上，那是最糟糕的一类错误。
     */
    private fun availableBalanceAfter(lines: List<String>, from: Int): BigDecimal? {
        val end = minOf(from + LOOKAHEAD, lines.lastIndex)
        var waitingForAmount = false
        for (i in from + 1..end) {
            val line = lines[i]
            if (CARD.containsMatchIn(line)) return null
            if (line.contains("总计")) continue
            if (line.contains("账面余额")) {
                // 已经见过“可用余额”却还没读到数值时，不能把后面的账面余额错配过去。
                if (waitingForAmount) return null
                continue
            }
            val label = AVAILABLE_LABELS.firstOrNull { line.contains(it) }
            if (label != null) {
                amountAfter(line, label)?.let { return it }
                waitingForAmount = true
                continue
            }
            // ML Kit 经常把同一视觉行拆成“可用余额”与“386.31”两个 Text.Line。
            if (waitingForAmount) {
                amountIn(line)?.let { return it }
            }
            // 中文标签偶尔会识别错，但云闪付卡片区域的稳定结构是：掩码卡号后，
            // 下一张卡号之前出现的第一个小数金额就是可用余额。总计与账面余额已在上面排除。
            amountIn(line)?.let { return it }
        }
        return null
    }

    /**
     * 取 [label] 之后出现的第一个金额。
     *
     * 之所以按位置取而不是「取整行第一个数字」，是为了兼容
     * `可用余额 5,707.33 账面余额 0.00` 被识别成同一行的情况。
     */
    private fun amountAfter(line: String, label: String): BigDecimal? {
        val at = line.indexOf(label)
        if (at < 0) return null
        return amountIn(line.substring(at + label.length))
    }

    /** 行内第一个金额；**十进制文本直接转 [BigDecimal]**，不经过 Double。 */
    private fun amountIn(line: String): BigDecimal? =
        AMOUNT.find(line)?.value?.replace(",", "")?.toBigDecimalOrNull()

    /**
     * 卡号左边那一段就是银行名。识别如果把它单独放了一行（版式松时常见），
     * 就往前回看一行补上——但那一行必须不像金额行、也不像另一张卡的卡号行。
     */
    private fun bankLabelOf(lines: List<String>, index: Int, cardStart: Int): String {
        val same = lines[index].substring(0, cardStart).let(::cleanBankLabel)
        if (same.isNotEmpty()) return same
        for (i in index - 1 downTo maxOf(0, index - 2)) {
            val candidate = lines[i]
            if (CARD.containsMatchIn(candidate)) break
            if (AVAILABLE_LABELS.any { candidate.contains(it) }) break
            if (AMOUNT.containsMatchIn(candidate)) break
            cleanBankLabel(candidate).takeIf { it.isNotEmpty() }?.let { return it }
        }
        return ""
    }

    /**
     * 去掉图标占位、项目符号、序号与空白；只保留看起来像机构名的部分。
     *
     * 云闪付每行的银行图标常被识别成一两个孤立汉字或圈号（「⑤中国銀行」的 `⑤`、
     * 「工商銀行」前面多出来的字形噪声），这些都不属于机构名。这里只做**确定的**
     * 字符剔除，不做模糊纠错——真正把三种写法收敛成标准机构名的地方是
     * [resolveBankLabel]，它以应用里已知的银行名为准。
     */
    private fun cleanBankLabel(raw: String): String =
        raw.trim()
            .trim('|', '-', '·', '•', '>', '›', '[', ']', '(', ')', '（', '）')
            .filterNot { it in CIRCLE_NUMERALS }
            .replace(Regex("""\s+"""), "")
            .take(12)

    /**
     * 归一化：全角数字/星号转半角，全角空格转普通空格。
     *
     * 中文 OCR 经常把数字或符号识别成全角，不做这一步正则就匹配不上。
     */
    private fun normalize(line: String): String = buildString(line.length) {
        line.forEach { ch ->
            val mapped = when (ch) {
                in '０'..'９' -> '0' + (ch - '０')
                '＊' -> '*'
                '　' -> ' '
                else -> ch
            }
            append(mapped)
        }
    }.replace(Regex("""\s+"""), "")
}

/**
 * 圈号 / 序号（①②⑤…）：截图里的行序号与图标占位，**不属于机构名**。
 *
 * 放在文件顶层是因为解析器与展示层都要剔除它们，两处各写一份迟早会走偏。
 */
internal val CIRCLE_NUMERALS: Set<Char> =
    (('①'..'⑳') + ('❶'..'❿') + ('⓫'..'⓴')).toSet()
