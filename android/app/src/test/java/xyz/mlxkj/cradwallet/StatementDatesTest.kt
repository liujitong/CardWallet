package xyz.mlxkj.cradwallet

import org.junit.Assert.assertEquals
import org.junit.Test
import xyz.mlxkj.cradwallet.data.statement.StatementDates
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class StatementDatesTest {
    private val format = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { isLenient = false }
    private fun millis(value: String) = format.parse(value)!!.time
    private fun text(value: Long) = format.format(Date(value))

    @Test fun repaymentAfterBillingStaysInMonth() = assertEquals("2026-09-25", text(StatementDates.dueDate(millis("2026-09-05"), 5, 25)))
    @Test fun repaymentBeforeBillingMovesToNextMonth() = assertEquals("2026-10-05", text(StatementDates.dueDate(millis("2026-09-15"), 15, 5)))
    @Test fun missingDayUsesMonthEnd() = assertEquals("2026-02-28", text(StatementDates.dueDate(millis("2026-01-31"), 31, 31)))
    @Test fun incompleteConfigurationHasNoDueDate() = assertEquals(0L, StatementDates.dueDate(millis("2026-09-15"), 15, null))
    @Test fun selectedMonthUsesFixedBillingDay() = assertEquals("2026-09-15", text(StatementDates.statementDate(2026, 9, 15)))
    @Test fun fixedBillingDayUsesMonthEndWhenNeeded() = assertEquals("2026-02-28", text(StatementDates.statementDate(2026, 2, 31)))
    @Test fun missingFixedBillingDayCannotCreateStatementDate() = assertEquals(0L, StatementDates.statementDate(2026, 9, null))
}
