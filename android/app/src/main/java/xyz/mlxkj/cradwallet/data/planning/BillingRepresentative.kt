package xyz.mlxkj.cradwallet.data.planning

import xyz.mlxkj.cradwallet.data.entity.Card
import xyz.mlxkj.cradwallet.data.entity.CardType
import xyz.mlxkj.cradwallet.data.repository.UnifiedBillingBank

/**
 * 提醒 / 待办 / 日历的**账单主体折叠**。
 *
 * 银行启用信用卡统一账户后，该行的所有信用卡是同一个账单主体：账单日、还款日、
 * 账单与欠款都在账户上。若还按实体卡逐张遍历，一家银行三张卡就会弹三次
 * 「明天是还款日」，日历上也会出现三条重复条目——需求明确要求「一个账户只生成
 * 一次事件或通知，不按成员卡重复」。
 *
 * 实现方式刻意选得最省：**不新增一套 subject 类型**，而是把同一家银行的多张卡
 * 折叠成一张「代表卡」，并把它的名称与日期换成账户的。这样下游的待办、日历、
 * 通知代码一行都不用改——它们看到的仍然是一张普通的卡，只是：
 *
 * * `cardName` 变成账户名（于是提醒标题自然显示「招商银行 个人消费账户」）；
 * * `billingDay` / `repaymentDay` 用账户的统一日期（卡片上的旧日期不再权威）；
 * * 同一家银行只剩一张，天然去重。
 *
 * 注意两件事：
 * 1. **年费提醒不适用**：年费与免年费条件仍属于实体卡，所以年费相关逻辑继续
 *    用原始卡列表，不要传这个函数的输出进去；
 * 2. **已注销卡不参与**：注销卡不生成未来提醒（账户的历史账单仍可产生到期提醒，
 *    那条走账单本身，不走卡）。
 */
fun billingRepresentativeCards(
    cards: List<Card>,
    unifiedBanks: Map<String, UnifiedBillingBank>,
): List<Card> {
    // 只输出**信用卡**，而且只输出未注销的：
    // * 借记卡没有账单日/还款日，把它混进来会让「缺日期」待办天天催用户配置
    //   （4.0.1 首次构建的回归就是从这来的）；
    // * 已注销卡不再产生未来提醒，账户的历史账单另由账单本身负责。
    val active = cards.filter {
        it.cardType == CardType.CREDIT && it.lifecycleStatus != Card.LIFECYCLE_CLOSED
    }

    return active.groupBy { it.institution }.flatMap { (institution, group) ->
        if (institution !in unifiedBanks) {
            group
        } else {
            // 这组卡共用同一个结算账户，**账单日/还款日也就同一个**，提醒只需要一个代表
            // （不然同一账户会连着响几次）。以前这里要把账户日期 `copy` 回填到代表卡上——
            // `Card.billingDay` 现在是从账户投影出来的，回填既多余又是第二份真相。
            val anchor = group.minByOrNull { it.id } ?: return@flatMap emptyList()
            listOf(anchor)
        }
    }
}
