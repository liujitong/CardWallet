package xyz.mlxkj.cradwallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.mlxkj.cradwallet.data.entity.FinancialAccount

import xyz.mlxkj.cradwallet.data.entity.Card
import xyz.mlxkj.cradwallet.data.entity.CardOrganization
import xyz.mlxkj.cradwallet.data.entity.CardType
import xyz.mlxkj.cradwallet.data.planning.ReminderRules

/**
 * 卡片生命周期对应的提醒规则（2.7）。
 *
 * 规则表见 [ReminderRules]，这里把它逐档钉死。之所以值得单独写一组测试，
 * 是因为它决定的是**钱**：漏提醒一张已注销卡片的历史欠款，用户要吃逾期利息；
 * 反过来，给已注销卡片催「本期账单」则会让用户去记一笔根本不存在的账。
 */
class ReminderRulesTest {

    private fun card(
        id: Long = 1L,
        type: CardType = CardType.CREDIT,
        lifecycle: String = Card.LIFECYCLE_ACTIVE,
        billingDay: Int? = 12,
    ) = Card(
        id = id,
        institution = "招商银行",
        cardType = type,
        lifecycleStatus = lifecycle,
    ).also {
        // 账单日 / 还款日从 DB 28 起属于**结算账户**，卡上的读数是投影出来的。
        it.account = FinancialAccount(billingDay = billingDay, repaymentDay = 25, name = "测试账户")
    }

    private val allStatuses = listOf(
        Card.LIFECYCLE_ACTIVE, Card.LIFECYCLE_PAUSED, Card.LIFECYCLE_FROZEN, Card.LIFECYCLE_CLOSED
    )

    @Test
    fun `账单日提醒排除已注销卡片`() {
        allStatuses.forEach { status ->
            val targets = ReminderRules.billingDayCards(listOf(card(lifecycle = status)), dayOfMonth = 12)
            if (status == Card.LIFECYCLE_CLOSED) {
                assertTrue("已注销卡片不应再收到账单日提醒", targets.isEmpty())
            } else {
                assertEquals("$status 应当保留账单日提醒", 1, targets.size)
            }
        }
    }

    @Test
    fun `暂停与冻结的卡片仍然提醒`() {
        val targets = ReminderRules.billingDayCards(
            listOf(card(id = 1, lifecycle = Card.LIFECYCLE_PAUSED), card(id = 2, lifecycle = Card.LIFECYCLE_FROZEN)),
            dayOfMonth = 12
        )
        assertEquals(listOf(1L, 2L), targets.map { it.id })
    }

    @Test
    fun `账单日不是今天的卡片不提醒`() {
        assertTrue(ReminderRules.billingDayCards(listOf(card(billingDay = 11)), 12).isEmpty())
        assertTrue(ReminderRules.billingDayCards(listOf(card(billingDay = null)), 12).isEmpty())
    }

    @Test
    fun `借记卡不参与账单日提醒`() {
        assertTrue(ReminderRules.billingDayCards(listOf(card(type = CardType.DEBIT)), 12).isEmpty())
    }

    @Test
    fun `只有已注销卡片不允许新增账单`() {
        allStatuses.forEach { status ->
            val allowed = ReminderRules.canRecordNewStatement(card(lifecycle = status))
            if (status == Card.LIFECYCLE_CLOSED) assertTrue("已注销卡片不应允许新增账单", !allowed)
            else assertTrue("$status 仍然可以记账（历史账单要还）", allowed)
        }
    }
}
