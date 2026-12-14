package xyz.mlxkj.cradwallet.data.planning

import xyz.mlxkj.cradwallet.data.entity.Card
import xyz.mlxkj.cradwallet.data.entity.CardType

/**
 * 提醒规则（2.7 卡片生命周期）。
 *
 * 抽成纯函数是为了让「哪种卡片在什么时候该收到什么提醒」这条规则能被 JVM 单元测试
 * 逐档钉死（见 `ReminderRulesTest`）。规则本身很短，但它决定的是**钱**：
 * 漏提醒一张已注销卡片的历史欠款，用户就要吃逾期利息。
 *
 * | 状态 | 新的账单日提醒 | 已有账单的还款提醒 | 新增账单 |
 * | --- | --- | --- | --- |
 * | ACTIVE | 有 | 有 | 允许 |
 * | PAUSED | 有（卡还在，账还会出） | 有 | 允许 |
 * | FROZEN | 有（同上） | 有 | 允许 |
 * | CLOSED | **没有**（不会再产生新账单） | **有**（历史欠款照还） | 不允许 |
 */
object ReminderRules {

    /**
     * 今天该给哪些信用卡发「账单日」提醒。
     *
     * 已注销（CLOSED）的卡片被排除：注销意味着这张卡不会再产生新的账期，
     * 继续提醒「今天是账单日，请记录本期账单」只会让用户去记一笔不存在的账单。
     *
     * 暂停 / 冻结的卡片**保留**：它们只是暂时不用，卡本身仍有效，账还是会出。
     */
    fun billingDayCards(cards: List<Card>, dayOfMonth: Int): List<Card> =
        cards.filter { card ->
            card.cardType == CardType.CREDIT &&
                card.lifecycleStatus != Card.LIFECYCLE_CLOSED &&
                card.billingDay == dayOfMonth
        }

    /**
     * 这张卡片是否还允许新增账单。
     *
     * 只有已注销的卡片被拒绝；暂停 / 冻结只是状态，账还是要还的。
     */
    fun canRecordNewStatement(card: Card): Boolean =
        card.lifecycleStatus != Card.LIFECYCLE_CLOSED
}
