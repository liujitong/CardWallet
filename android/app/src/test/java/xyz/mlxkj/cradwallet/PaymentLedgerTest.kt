package xyz.mlxkj.cradwallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.mlxkj.cradwallet.data.statement.PaymentLedger

/**
 * 信用卡部分还款与撤销的记账规则。
 *
 * 这是本版最容易出错、也最不能出错的一块：钱算错了用户是要吃利息的。
 * 因此把「部分还款 → 多次还款 → 全部还清 → 撤销 → 负债恢复」整条链路
 * 都做成了纯函数（[PaymentLedger]），可以在这里用固定数字逐个断言。
 *
 * CardWallet 起金额一律是**最小货币单位**的整数（人民币「分」），
 * 所以这里的断言不再需要浮点容差——`assertEquals(30000L, paid)` 就是精确的。
 * 账算得对不对，跟「展示成多少元」是两件事，展示由 `Amount` 负责。
 *
 * 特别锁住两件事：
 * 1. **账要平**：撤销不删记录，而是写一条金额为负的冲正流水，
 *    「累计已还 = 有效流水之和」，不会出现解释不通的差额；
 * 2. **金额不为负**：账单金额被手动改小过时，撤销只把多出来的部分清掉。
 */
class PaymentLedgerTest {

    // 单位：分。¥1000.00 = 100000 分
    private val bill = 100_000L

    // ─── 部分还款与多次还款 ───

    @Test
    fun `部分还款只累加不结清`() {
        val paid = PaymentLedger.paidAfterPayment(billAmount = bill, paidAmount = 0L, payment = 30_000L)
        assertEquals(30_000L, paid)
        assertTrue(!PaymentLedger.isSettled(bill, paid))
    }

    @Test
    fun `多次还款累计到账单金额`() {
        var paid = 0L
        listOf(30_000L, 20_000L, 50_000L).forEach { paid = PaymentLedger.paidAfterPayment(bill, paid, it) }
        assertEquals(bill, paid)
        assertTrue(PaymentLedger.isSettled(bill, paid))
    }

    @Test
    fun `还多了也不会超过账单金额`() {
        val paid = PaymentLedger.paidAfterPayment(bill, 90_000L, 50_000L)
        assertEquals(bill, paid)
    }

    @Test
    fun `还款金额校验拦住三种非法输入`() {
        assertEquals("还款金额应大于 0", PaymentLedger.validatePayment(bill, 0L, 0L))
        assertEquals("还款金额应大于 0", PaymentLedger.validatePayment(bill, 0L, -500L))
        assertEquals("该账单已经还清", PaymentLedger.validatePayment(bill, bill, 1_000L))
        assertEquals("还款金额应大于 0 且不超过剩余待还金额", PaymentLedger.validatePayment(bill, 80_000L, 30_000L))
        assertNull(PaymentLedger.validatePayment(bill, 80_000L, 20_000L))
    }

    // ─── 撤销（冲正） ───

    @Test
    fun `撤销后累计已还退回本次金额`() {
        assertEquals(70_000L, PaymentLedger.paidAfterReversal(paidAmount = bill, payment = 30_000L))
    }

    @Test
    fun `撤销不会算出负的累计已还`() {
        // 账单金额被改小过：累计已还 100000、账单只有 50000，此时撤销一笔 80000
        assertEquals(20_000L, PaymentLedger.paidAfterReversal(paidAmount = 100_000L, payment = 80_000L))
        assertEquals(0L, PaymentLedger.paidAfterReversal(paidAmount = 30_000L, payment = 80_000L))
    }

    @Test
    fun `冲正流水的备注能被解析回原流水`() {
        val notes = PaymentLedger.reversalNotes(12L, "记错了金额")
        assertEquals(12L, PaymentLedger.reversalOf(notes))
        assertEquals("记错了金额", PaymentLedger.reversalReason(notes))
    }

    @Test
    fun `没有原因的冲正备注也能解析`() {
        val notes = PaymentLedger.reversalNotes(7L)
        assertEquals(7L, PaymentLedger.reversalOf(notes))
        assertEquals("", PaymentLedger.reversalReason(notes))
    }

    @Test
    fun `普通还款备注不会被误判成冲正`() {
        assertNull(PaymentLedger.reversalOf(""))
        assertNull(PaymentLedger.reversalOf("本月还了一部分"))
        assertNull(PaymentLedger.reversalOf("REVERSAL_OF=abc"))
        assertEquals("", PaymentLedger.reversalReason("本月还了一部分"))
    }

    @Test
    fun `已被冲正过的流水不能再撤销一次`() {
        val rows = listOf(
            1L to "",
            2L to PaymentLedger.reversalNotes(1L, "记错"),
        )
        assertEquals(setOf(1L), PaymentLedger.reversedIds(rows))
        assertEquals("该还款记录已经撤销", PaymentLedger.validateReversal(rows, 1L, 30_000L))
    }

    @Test
    fun `冲正记录本身不能被再次撤销`() {
        val rows = listOf(1L to "", 2L to PaymentLedger.reversalNotes(1L))
        assertEquals("冲正记录不能再次撤销", PaymentLedger.validateReversal(rows, 2L, 30_000L))
    }

    @Test
    fun `撤销不存在的记录与异常金额都被拦住`() {
        val rows = listOf(1L to "")
        assertEquals("还款记录不存在", PaymentLedger.validateReversal(rows, 99L, 30_000L))
        assertEquals("该还款记录金额异常，无法撤销", PaymentLedger.validateReversal(rows, 1L, 0L))
        assertNull(PaymentLedger.validateReversal(rows, 1L, 30_000L))
    }

    // ─── 负债恢复 ───

    @Test
    fun `撤销同步减少过负债的还款会原样加回扣减额`() {
        // 当初扣了 30000 分，就加回 30000 分——不按当前余额重算，避免引入新差额
        assertEquals(30_000L, PaymentLedger.debtRestoreAmount(adjustedDebt = true, adjustedAmount = 30_000L))
    }

    @Test
    fun `只记录还款不调整负债时撤销不恢复负债`() {
        assertEquals(0L, PaymentLedger.debtRestoreAmount(adjustedDebt = false, adjustedAmount = 30_000L))
        assertEquals(0L, PaymentLedger.debtRestoreAmount(adjustedDebt = true, adjustedAmount = 0L))
        // 异常数据（负的扣减额）不参与恢复，避免把负债越撤越大
        assertEquals(0L, PaymentLedger.debtRestoreAmount(adjustedDebt = true, adjustedAmount = -5_000L))
    }

    @Test
    fun `冲正流水与原记录等额反向`() {
        assertEquals(-30_000L, PaymentLedger.reversalAmount(30_000L))
    }

    // ─── 账要平：一条还款 + 一条冲正 = 0 ───

    @Test
    fun `还款与被冲正的金额相加正好抵消`() {
        val payment = 30_000L
        val reversal = -payment
        val paid = PaymentLedger.paidAfterPayment(bill, 0L, payment)
        val afterReversal = PaymentLedger.paidAfterReversal(paid, -reversal)
        assertEquals(paid + reversal, afterReversal)
    }

    // ─── 结清判定与脏数据 ───

    @Test
    fun `结清判定只看金额不看状态字符串`() {
        // 状态还是 UNPAID，但金额已经还完 —— 仍应视为结清（否则日历会一直喊逾期）
        assertTrue(PaymentLedger.isSettled(bill, bill))
        assertTrue(!PaymentLedger.isSettled(bill, 99_999L))
        // 整数没有浮点尾差：差 1 分就是没还完
        assertTrue(!PaymentLedger.isSettled(bill, bill - 1L))
        assertTrue(PaymentLedger.isSettled(bill, bill + 1L))
    }

    @Test
    fun `金额展示去掉多余小数尾巴`() {
        assertEquals("1200", PaymentLedger.plain(120_000L, "CNY"))
        assertEquals("300.5", PaymentLedger.plain(30_050L, "CNY"))
        assertNotNull(PaymentLedger.plain(0L, "CNY"))
        // 日元没有小数位：最小单位就是「元」
        assertEquals("1200", PaymentLedger.plain(1200L, "JPY"))
    }
}
