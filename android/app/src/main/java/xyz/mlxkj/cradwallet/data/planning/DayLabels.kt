package xyz.mlxkj.cradwallet.data.planning

/**
 * 日历里日期分组标题的文案（2.7）。
 *
 * 关键口径：**过去的日期只有在当天还有未完成事项时才说「已逾期」**。
 * 账单还清、事项勾完之后，那个日期就不再欠任何东西；如果标题仍按「日期比今天早几天」
 * 直接吐出「已逾期 6 天」，就会出现「招商银行 已还清」上面顶着「已逾期 6 天」这种
 * 自相矛盾的展示。
 *
 * 纯函数：日期与「今天」都由调用方传入，不读系统时钟，因此每个分支都能用固定日期钉死在测试里。
 */
fun dayGroupLabel(dateMillis: Long, todayMillis: Long, allCompleted: Boolean): String {
    val diff = ((dateMillis - todayMillis) / DAY_MILLIS).toInt()
    return when {
        diff == 0 -> "今天"
        diff == 1 -> "明天"
        diff == 2 -> "后天"
        diff == -1 -> "昨天"
        diff == -2 -> "前天"
        diff < 0 -> if (allCompleted) "已完成" else "已逾期 ${-diff} 天"
        else -> "${diff} 天后"
    }
}

private const val DAY_MILLIS = 24L * 60 * 60 * 1000
