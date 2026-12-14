package xyz.mlxkj.cradwallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.mlxkj.cradwallet.data.statement.QuickPassParser

/**
 * 云闪付截图解析。
 *
 * 样本取自一张真实的「余额查询」页面 OCR 结果（含顶部合计、卡数、页面底部的说明文字），
 * 这些噪声都必须被正确忽略——把「可用余额总计」当成某张卡的余额是最糟的错误。
 *
 * 金额上下文里的 [QuickPassEntry.available] 是 **BigDecimal**：识别出来的就是十进制文本，
 * 中间过一次二进制浮点再转回来是没必要的取整风险。断言一律走
 * `stripTrailingZeros().toPlainString()`——BigDecimal 的 `equals` 连**标度**一起比，
 * `100.00` 与 `100` 会被判成不同。
 */
class QuickPassParserTest {

    private fun plain(value: java.math.BigDecimal): String =
        value.stripTrailingZeros().toPlainString()

    private val realScreenshot = listOf(
        "余额查询",
        "可用余额总计(元) 6,093.68",
        "账面余额总计(元) 386.35",
        "最高850元福利待解锁，点击领取",
        "转账",
        "可查询储蓄卡数: 6",
        "工商银行 6212****0487",
        "可用余额 386.31",
        "中国银行 6216****8968",
        "可用余额 0.04",
        "招商银行 6214****8565",
        "可用余额 5,707.33",
        "账面余额 0.00",
        "农业银行 6228****4511",
        "可用余额 0.00",
        "平安银行 6230****9973",
        "可用余额 0.00",
        "建设银行 6217****0138",
        "可用余额 0.00",
        "余额信息是由您的发卡银行提供",
        "云闪付仅提供余额信息的展示服务"
    )

    @Test
    fun parsesAllSixCards() {
        val entries = QuickPassParser.parse(realScreenshot)
        assertEquals(6, entries.size)
        assertEquals(
            listOf("0487", "8968", "8565", "4511", "9973", "0138"),
            entries.map { it.suffix }
        )
        assertEquals(
            listOf("6212", "6216", "6214", "6228", "6230", "6217"),
            entries.map { it.prefix }
        )
    }

    @Test
    fun readsAvailableBalance() {
        val entries = QuickPassParser.parse(realScreenshot)
        assertEquals("386.31", plain(entries[0].available))
        assertEquals("0.04", plain(entries[1].available))
        assertEquals("0", plain(entries[3].available))
    }

    /** 千分位逗号必须被吃掉，否则 5707.33 会被读成 5 或直接失败。 */
    @Test
    fun stripsThousandsSeparator() {
        val entries = QuickPassParser.parse(realScreenshot)
        assertEquals("5707.33", plain(entries[2].available))
    }

    /** 招商银行同时给了可用余额与账面余额，只能取可用余额。 */
    @Test
    fun picksAvailableNotBookBalance() {
        val entries = QuickPassParser.parse(realScreenshot)
        val cmb = entries.single { it.suffix == "8565" }
        assertEquals("5707.33", plain(cmb.available))
    }

    /** 顶部那两个「总计」不是任何一张卡的余额，绝不能混进来。 */
    @Test
    fun ignoresTotalsAndCardCount() {
        val entries = QuickPassParser.parse(realScreenshot)
        assertTrue("不该出现 6093.68", entries.none { plain(it.available) == "6093.68" })
        assertTrue("不该出现 386.35", entries.none { plain(it.available) == "386.35" })
        assertTrue("不该把卡数 6 当成余额", entries.none { plain(it.available) == "6" })
    }

    @Test
    fun readsBankLabelFromTheSameLine() {
        val entries = QuickPassParser.parse(realScreenshot)
        assertEquals("工商银行", entries[0].bankLabel)
        assertEquals("建设银行", entries[5].bankLabel)
    }

    /** 版式松的时候，识别会把银行名单独放一行；这时要往前回看补上。 */
    @Test
    fun fallsBackToPreviousLineForBankLabel() {
        val entries = QuickPassParser.parse(
            listOf(
                "中国银行",
                "6216****8968",
                "可用余额 12.34"
            )
        )
        assertEquals(1, entries.size)
        assertEquals("中国银行", entries[0].bankLabel)
        assertEquals("12.34", plain(entries[0].available))
    }

    /**
     * 一张卡后面直接跟了另一张卡，说明它没给余额。
     *
     * 这时**必须跳过**——继续往后找会把下一张卡的余额安到这一张头上。
     */
    @Test
    fun skipsCardThatHasNoBalance() {
        val entries = QuickPassParser.parse(
            listOf(
                "工商银行 6212****0487",
                "中国银行 6216****8968",
                "可用余额 100.00"
            )
        )
        assertEquals(1, entries.size)
        assertEquals("8968", entries[0].suffix)
        assertEquals("100", plain(entries[0].available))
    }

    /** 中文 OCR 常把数字识别成全角；不做归一化就一个都匹配不上。 */
    @Test
    fun handlesFullWidthDigitsAndAsterisks() {
        val entries = QuickPassParser.parse(
            listOf(
                "工商银行 ６２１２＊＊＊＊０４８７",
                "可用余额 ３８６.３１"
            )
        )
        assertEquals(1, entries.size)
        assertEquals("6212", entries[0].prefix)
        assertEquals("0487", entries[0].suffix)
        assertEquals("386.31", plain(entries[0].available))
    }

    /** 一张图里没有储蓄卡余额时返回空，而不是猜一条出来。 */
    @Test
    fun returnsEmptyForUnrelatedText() {
        assertTrue(QuickPassParser.parse(listOf("今天天气不错", "随手拍的一张照片")).isEmpty())
        assertTrue(QuickPassParser.parse(emptyList()).isEmpty())
    }

    /** 金额必须带小数：没有小数点的数字（卡数、卡号前缀）一律不算金额。 */
    @Test
    fun requiresDecimalPointForAmount() {
        assertTrue(
            QuickPassParser.parse(listOf("工商银行 6212****0487", "可用余额 386")).isEmpty()
        )
    }

    /** ML Kit 可能把视觉上的同一行拆成多个文字行。 */
    @Test
    fun handlesMlKitSplitLabelAndAmountLines() {
        val entries = QuickPassParser.parse(
            listOf("工商银行", "6212 * * * * 0 4 8 7", "可用余额", "386.31")
        )
        assertEquals(1, entries.size)
        assertEquals("0487", entries.single().suffix)
        assertEquals("386.31", plain(entries.single().available))
    }

    @Test
    fun handlesMaskCharactersMisrecognizedAsChinese() {
        val entries = QuickPassParser.parse(
            listOf("工商银行 6212**米*0487", "可用余额", "386.31")
        )
        assertEquals("0487", entries.single().suffix)
    }

    @Test
    fun fallsBackToFirstAmountWhenAvailableLabelIsMisrecognized() {
        val entries = QuickPassParser.parse(
            listOf("农业银行 6228米***4511", "可月余额", "12.34", "中国银行 6216****8968")
        )
        assertEquals(1, entries.size)
        assertEquals("12.34", plain(entries.single().available))
    }

    /** 标签后没读到金额时，不得误把下一行账面余额当成可用余额。 */
    @Test
    fun splitAvailableLabelDoesNotConsumeBookBalance() {
        assertTrue(
            QuickPassParser.parse(
                listOf("招商银行 6214****8565", "可用余额", "账面余额 5707.33")
            ).isEmpty()
        )
    }

    /**
     * 银行图标被识别成圈号时必须剔除。
     *
     * 真实截图里出现过「⑤中国銀行」——那个 `⑤` 是列表序号/图标占位，不是机构名的一部分。
     */
    @Test
    fun stripsCircleNumeralsFromBankLabel() {
        val entries = QuickPassParser.parse(
            listOf("⑤中国銀行 6216****8968", "可用余额 12.64")
        )
        assertEquals("中国銀行", entries.single().bankLabel)
        assertEquals("12.64", plain(entries.single().available))
    }
}
