package xyz.mlxkj.cradwallet.data.statement

import java.util.Calendar

object StatementDates {
    /** 按用户选择的年月与卡片固定账单日生成本期出账日期；无该日时取月末。month 为 1..12。 */
    fun statementDate(year: Int, month: Int, billingDay: Int?): Long {
        if (year !in 1970..9999 || month !in 1..12 || billingDay !in 1..31) return 0
        return Calendar.getInstance().apply {
            clear()
            set(Calendar.YEAR, year)
            set(Calendar.MONTH, month - 1)
            set(Calendar.DAY_OF_MONTH, minOf(billingDay!!, getActualMaximum(Calendar.DAY_OF_MONTH)))
            set(Calendar.HOUR_OF_DAY, 12)
        }.timeInMillis
    }

    /** 还款日小于等于账单日时归入次月；不存在的 29/30/31 日取月末。 */
    fun dueDate(statementDate: Long, billingDay: Int?, repaymentDay: Int?): Long {
        if (billingDay !in 1..31 || repaymentDay !in 1..31) return 0
        return Calendar.getInstance().apply {
            timeInMillis = statementDate
            set(Calendar.HOUR_OF_DAY, 12); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            if (repaymentDay!! <= billingDay!!) add(Calendar.MONTH, 1)
            set(Calendar.DAY_OF_MONTH, minOf(repaymentDay, getActualMaximum(Calendar.DAY_OF_MONTH)))
        }.timeInMillis
    }
}
