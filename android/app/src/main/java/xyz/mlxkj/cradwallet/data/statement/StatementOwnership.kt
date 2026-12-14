package xyz.mlxkj.cradwallet.data.statement

/**
 * 账单归属的最终裁定。
 *
 * 规则只有一条：**编辑既有账单绝不改写它的账户归属**。账单的 `accountId` 是
 * 写入时的快照——卡片后来搬去哪个账户（账户管理页的关联/移出），都与历史账单
 * 无关；否则用户把卡挪个账户，去年的账单就「漂」到新账户名下，账单主体从此
 * 对不上实际消费的那张卡。
 *
 * 只有**新建**账单才落到卡片当前的账户上（主体显式指定的优先）。
 *
 * @param hasExisting     这次保存是否会覆盖一条既有账单（表单里带出来了它）。
 * @param recordedAccountId 既有账单当前的归属。
 * @param subjectAccountId 账单主体（统一账户主体）显式带的账户。
 * @param cardAccountId    主体卡片**现在**所属的账户。
 * @return 账单最终应写入的 `accountId`。
 * @throws IllegalStateException 新建账单时选不出任何账户——交给界面提示用户。
 */
fun statementOwnerId(
    hasExisting: Boolean,
    recordedAccountId: Long?,
    subjectAccountId: Long?,
    cardAccountId: Long?,
): Long {
    // 编辑：账单归属是写入时的快照，原样带过。卡片后来换了账户，
    // 与这笔历史账单无关——「账单主体通过任意成员卡打开」时尤其要钉住这一点。
    if (hasExisting) {
        return recordedAccountId
            ?: cardAccountId
            ?: subjectAccountId
            ?: error("这条账单缺少账户归属，无法保存")
    }
    // 新建：落到卡片当前的账户上，主体显式指定的优先。
    return subjectAccountId
        ?: cardAccountId
        ?: recordedAccountId
        ?: error("这个账单主体还没有账户，请先给它建账户")
}
