package xyz.mlxkj.cradwallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.mlxkj.cradwallet.data.statement.FinancialScreenshotParser
import xyz.mlxkj.cradwallet.data.statement.ScreenshotEntryKind
import xyz.mlxkj.cradwallet.data.statement.ScreenshotSource

class FinancialScreenshotParserTest {
    @Test fun parsesBocDebitAndCreditSemantics() {
        val rows = FinancialScreenshotParser.parse(listOf(
            "账户总览", "6216 ****** 8968 哈尔滨第九届亚冬会联名卡（I类账户）",
            "账面余额 人民币元 0.04", "5183 ****** 7851 长城万事达金卡数字版",
            "实时余额（欠款） 人民币元 1,678.83", "6227 ****** 6047 长城BOCAI信用卡",
            "实时余额（欠款） 人民币元 149.12"
        ))
        assertEquals(3, rows.size)
        assertEquals(ScreenshotEntryKind.DEBIT_BALANCE, rows[0].kind)
        assertEquals("0.04", rows[0].amount.toPlainString())
        assertEquals(ScreenshotEntryKind.CREDIT_DEBT, rows[1].kind)
        assertEquals("1678.83", rows[1].amount.toPlainString())
        assertEquals(ScreenshotSource.BOC, rows[2].source)
    }

    @Test fun parsesIcbcNegativeCreditBalanceAsPositiveDebt() {
        val rows = FinancialScreenshotParser.parse(listOf(
            "我的账户", "伊春 借记卡（I类）聚财卡 6212****0487", "人民币余额 319.36",
            "伊春 信用卡（贷记卡）奋斗万事达 5381****2807", "人民币余额 -1,172.40",
            "伊春 信用卡（贷记卡） 3795****0336", "人民币余额 -148.82"
        ))
        assertEquals(listOf(ScreenshotEntryKind.DEBIT_BALANCE, ScreenshotEntryKind.CREDIT_DEBT,
            ScreenshotEntryKind.CREDIT_DEBT), rows.map { it.kind })
        assertEquals("1172.40", rows[1].amount.toPlainString())
        assertEquals("0336", rows[2].suffix)
    }

    @Test fun parsesCmbLeafInvestmentsAndIgnoresTotals() {
        val rows = FinancialScreenshotParser.parse(listOf(
            "账户总览", "总资产 10,666.39", "活钱 2,963.18", "直接可用 2,963.18",
            "活期存款 0.00", "朝朝宝", "2,963.18", "昨日收益 0.09",
            "投资 7,703.21", "理财 7,703.21", "兴银理财兴银添利天天利56号B",
            "持仓收益 1.50", "7,703.21", "持仓金额"
        ))
        assertEquals(2, rows.size)
        assertEquals(listOf("朝朝宝", "兴银理财兴银添利天天利56号B"), rows.map { it.productName })
        assertEquals(listOf("2963.18", "7703.21"), rows.map { it.amount.toPlainString() })
        assertTrue(rows.none { it.amount.toPlainString() == "10666.39" })
    }

    @Test fun unrelatedNumbersAreNotImported() {
        assertTrue(FinancialScreenshotParser.parse(listOf("优惠850元", "今日收益1.50")).isEmpty())
    }

    @Test fun parsesActualIcbcOcrLineSplits() {
        val one = FinancialScreenshotParser.parse(listOf("我的账户", "人民币余额", "6212****0487", "人民币余额C", "319.36"))
        assertEquals("single=$one", 1, one.size)
        val rows = FinancialScreenshotParser.parse(listOf(
            "我的账户", "伊春惜记卡(1类)聚财卡", "6212** **0487", "人民币余额C", "319.36",
            "伊春信用卡(贷记卡)奋斗万事达", "5381** **2807", "回升级|", "-1,172.40", "人民币余額 C"
        ))
        assertEquals("$rows", 2, rows.size)
    }
}
