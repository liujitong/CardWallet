package xyz.mlxkj.cradwallet.util

object CardFormatter {

    /**
     * 卡号脱敏显示：保留前4后4，中间用 **** 替代
     * 例：6222020212341234 → 6222 **** **** 1234
     */
    fun maskCardNumber(cardNumber: String): String {
        val cleaned = cardNumber.replace("\\s".toRegex(), "")
        if (cleaned.length <= 8) return cleaned
        val prefix = cleaned.substring(0, 4)
        val suffix = cleaned.substring(cleaned.length - 4)
        val middleLen = cleaned.length - 8
        val masked = "*".repeat(middleLen)
        return formatWithSpaces("$prefix$masked$suffix")
    }

    /**
     * 每4位加空格
     * 例：6222020212341234 → 6222 0202 1234 1234
     */
    private fun formatWithSpaces(text: String): String {
        return text.chunked(4).joinToString(" ")
    }

    /**
     * 等级显示名
     */
    fun levelDisplayName(level: String?): String = when (level) {
        "STANDARD" -> "普卡"
        "GOLD" -> "金卡"
        "PLATINUM" -> "白金卡"
        "TITANIUM" -> "钛金卡"
        "DIAMOND" -> "钻石卡"
        "INFINITE" -> "无限卡"
        "SIGNATURE" -> "签名卡"
        "WORLD" -> "世界卡"
        "WORLD_ELITE" -> "世界精英卡"
        "CENTURION" -> "百夫长黑金卡"
        "BUSINESS_GOLD" -> "商务金卡"
        "BUSINESS_PLATINUM" -> "商务白金卡"
        else -> level ?: ""
    }
}
